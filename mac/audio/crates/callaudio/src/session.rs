//! Call audio on the Mac. A session connects to the phone helper ahead of
//! time (while the phone rings, say) and waits; when the phone reports that a
//! call's audio is live, it opens the Mac's speaker and microphone, plays the
//! caller and sends the microphone into the call, and closes them again when
//! the call ends. The session thread owns the audio streams.

use std::collections::VecDeque;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError, SyncSender};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use serde::Serialize;

use crate::adb::Adb;
use crate::helper::{DirectAudio, HelperProcess};
use crate::network::{self, ConnectionPrefs, Via};
use crate::playout::PlayoutBuffer;
use crate::protocol::{self, Frame};
use crate::resample::Resampler;
use crate::sound::{self, OpenStream};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const HELLO_TIMEOUT: Duration = Duration::from_secs(5);
/// A stalled link this long ends the session instead of freezing it.
const WRITE_TIMEOUT: Duration = Duration::from_secs(5);
const POLL: Duration = Duration::from_millis(100);
/// Microphone chunks and phone notices waiting for the session thread.
const INPUT_QUEUE: usize = 64;

pub struct SessionConfig {
    pub adb: Adb,
    pub prefs: ConnectionPrefs,
    /// Saved device ids; `None` means the system default.
    pub microphone: Option<String>,
    pub speaker: Option<String>,
    pub mute_phone_mic: bool,
    pub mute_mac_mic: bool,
    pub initial_route: String,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SessionEvent {
    Connecting {
        step: String,
    },
    /// Connected to the phone and waiting for a call's audio to go live.
    Ready {
        via: Via,
    },
    /// A call is live and its audio runs through the Mac.
    Live {
        via: Via,
    },
    /// Live, low-rate voice levels for the call indicator; these never include audio samples.
    Level {
        microphone: f32,
        caller: f32,
    },
    /// Audio flows, but something is missing or degraded.
    Warning {
        message: String,
    },
    Stopped {
        error: Option<String>,
    },
    Recording {
        active: bool,
        error: Option<String>,
    },
}

type Events = Arc<dyn Fn(SessionEvent) + Send + Sync>;

enum Input {
    Microphone(Vec<f32>),
    MicrophoneFailure(String),
    SpeakerFailure(String),
    CallerLevel(f32),
    CallLive(bool),
    PhoneGone(Result<(), String>),
    Route(String),
    Caller(Vec<u8>),
    RecordStart(PathBuf),
    RecordStop,
}

pub struct Session {
    stop: Arc<AtomicBool>,
    control: SyncSender<Input>,
    thread: Option<JoinHandle<()>>,
}

impl Session {
    pub fn start(
        config: SessionConfig,
        on_event: impl Fn(SessionEvent) + Send + Sync + 'static,
    ) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let (control, commands) = mpsc::sync_channel(8);
        let events: Events = Arc::new(on_event);
        let spawned = {
            let stop = Arc::clone(&stop);
            let events = Arc::clone(&events);
            thread::Builder::new()
                .name("call-audio".into())
                .spawn(move || {
                    let error = run(&config, &stop, &events, commands).err();
                    events(SessionEvent::Stopped { error });
                })
        };
        match spawned {
            Ok(thread) => Self {
                stop,
                control,
                thread: Some(thread),
            },
            Err(error) => {
                events(SessionEvent::Stopped {
                    error: Some(format!("Couldn't start call audio: {error}")),
                });
                Self {
                    stop,
                    control,
                    thread: None,
                }
            }
        }
    }

    /// Stops and waits; the phone helper can take a second or two to exit.
    pub fn stop(mut self) {
        self.halt();
    }

    pub fn set_route(&self, route: &str) {
        if matches!(route, "mac" | "speaker" | "earpiece") {
            let _ = self.control.try_send(Input::Route(route.to_owned()));
        }
    }

    pub fn record_start(&self, path: PathBuf) {
        let _ = self.control.try_send(Input::RecordStart(path));
    }
    pub fn record_stop(&self) {
        let _ = self.control.try_send(Input::RecordStop);
    }

    fn halt(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(thread) = self.thread.take() {
            if thread.join().is_err() {
                log::error!("logName=callAudioThreadPanicked");
            }
        }
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        self.halt();
    }
}

/// Shared between the session thread, the network reader and the speaker.
struct Playback {
    buffer: Arc<Mutex<PlayoutBuffer>>,
    /// The open speaker's sample rate; 0 while no call is live.
    rate: Arc<AtomicU32>,
}

fn run(
    config: &SessionConfig,
    stop: &Arc<AtomicBool>,
    events: &Events,
    commands: mpsc::Receiver<Input>,
) -> Result<(), String> {
    events(SessionEvent::Connecting {
        step: "Finding the phone…".to_owned(),
    });
    let target = network::find_phone(&config.adb, &config.prefs)?;
    if stop.load(Ordering::SeqCst) {
        return Ok(());
    }
    let via = target.via;
    events(SessionEvent::Connecting {
        step: format!("Connecting over {}…", via.label()),
    });
    let direct = direct_audio_listener();
    let helper = HelperProcess::start(
        &config.adb,
        &target.serial,
        via.buffer_ms(),
        config.mute_phone_mic,
        &config.initial_route,
        direct.as_ref().map(|(config, _, _)| config),
    )?;
    events(SessionEvent::Connecting {
        step: if helper.direct {
            "Starting encrypted direct Wi-Fi audio…".to_owned()
        } else {
            "Starting the paired ADB audio fallback…".to_owned()
        },
    });
    let (mut link, secure_key) = if helper.direct {
        let (_, listener, key) = direct
            .as_ref()
            .ok_or("The phone selected Wi-Fi audio but no direct listener was available.")?;
        (accept_direct(listener, key, stop)?, Some(*key))
    } else {
        (connect(helper.port)?, None)
    };

    let playback = Playback {
        buffer: Arc::new(Mutex::new(PlayoutBuffer::new(0, 0))),
        rate: Arc::new(AtomicU32::new(0)),
    };
    let (inputs, received) = mpsc::sync_channel::<Input>(INPUT_QUEUE);
    let reader_link = link
        .try_clone()
        .map_err(|error| format!("Couldn't share the audio link: {error}"))?;
    let reader = spawn_reader(
        reader_link,
        &playback,
        inputs.clone(),
        Arc::clone(events),
        Arc::clone(stop),
        secure_key,
    )?;
    events(SessionEvent::Ready { via });

    let mut live: Option<LiveAudio> = None;
    let mut recorder: Option<WavRecorder> = None;
    let mut microphone_level = 0.0f32;
    let mut caller_level = 0.0f32;
    let mut last_level_event = std::time::Instant::now();
    let outcome = loop {
        if stop.load(Ordering::SeqCst) {
            break Ok(());
        }
        while let Ok(command) = commands.try_recv() {
            match command {
                Input::Route(route) => {
                    write_link(
                        &mut link,
                        secure_key.as_ref(),
                        protocol::ROUTE,
                        route.as_bytes(),
                    )
                    .map_err(|error| format!("Couldn't switch call audio: {error}"))?;
                    if route != "mac" {
                        if live.take().is_some() {
                            events(SessionEvent::Ready { via });
                        }
                        stop_recording(&mut recorder, events);
                    }
                }
                Input::RecordStart(path) => {
                    stop_recording(&mut recorder, events);
                    match WavRecorder::create(path) {
                        Ok(writer) => {
                            recorder = Some(writer);
                            events(SessionEvent::Recording {
                                active: true,
                                error: None,
                            });
                        }
                        Err(error) => events(SessionEvent::Recording {
                            active: false,
                            error: Some(format!("Couldn't start call recording: {error}")),
                        }),
                    }
                }
                Input::RecordStop => stop_recording(&mut recorder, events),
                _ => {}
            }
        }
        match received.recv_timeout(POLL) {
            Ok(Input::SpeakerFailure(error)) => {
                log::warn!("logName=speakerStreamLost, error={error}");
                if let Some(audio) = live.as_mut() {
                    match audio.reopen_speaker(config, via.buffer_ms(), inputs.clone(), events) {
                        Ok(()) => events(SessionEvent::Live { via }),
                        Err(reopen_error) => events(SessionEvent::Warning {
                            message: format!("Mac speaker couldn't reconnect: {reopen_error}"),
                        }),
                    }
                }
            }
            Ok(Input::MicrophoneFailure(error)) => {
                log::warn!("logName=microphoneStreamLost, error={error}");
                if let Some(audio) = live.as_mut() {
                    match audio.reopen_microphone(config, inputs.clone(), events) {
                        Ok(()) => events(SessionEvent::Live { via }),
                        Err(reopen_error) => events(SessionEvent::Warning {
                            message: format!("Mac microphone couldn't reconnect: {reopen_error}"),
                        }),
                    }
                }
            }
            Ok(Input::Microphone(chunk)) => {
                microphone_level = if config.mute_mac_mic {
                    0.0
                } else {
                    rms(&chunk)
                };
                if let Some(audio) = &mut live {
                    if let Err(error) = audio.send(
                        &mut link,
                        secure_key.as_ref(),
                        &chunk,
                        config.mute_mac_mic,
                        recorder.as_mut(),
                    ) {
                        break Err(error);
                    }
                }
                if last_level_event.elapsed() >= Duration::from_millis(20) {
                    events(SessionEvent::Level {
                        microphone: microphone_level,
                        caller: caller_level,
                    });
                    last_level_event = std::time::Instant::now();
                }
            }
            Ok(Input::CallerLevel(level)) => {
                caller_level = level;
                if last_level_event.elapsed() >= Duration::from_millis(20) {
                    events(SessionEvent::Level {
                        microphone: microphone_level,
                        caller: caller_level,
                    });
                    last_level_event = std::time::Instant::now();
                }
            }
            Ok(Input::Caller(pcm)) => {
                if let Some(writer) = recorder.as_mut() {
                    if let Err(error) = writer.push_caller(&pcm) {
                        stop_recording(&mut recorder, events);
                        events(SessionEvent::Recording {
                            active: false,
                            error: Some(format!("Call recording stopped: {error}")),
                        });
                    }
                }
            }
            Ok(Input::CallLive(true)) if live.is_none() => {
                match LiveAudio::open(config, &playback, via.buffer_ms(), inputs.clone(), events) {
                    Ok(audio) => {
                        live = Some(audio);
                        events(SessionEvent::Live { via });
                    }
                    Err(error) => events(SessionEvent::Warning { message: error }),
                }
            }
            Ok(Input::CallLive(false)) => {
                if live.take().is_some() {
                    events(SessionEvent::Ready { via });
                }
                stop_recording(&mut recorder, events);
            }
            Ok(Input::CallLive(true)) => {}
            Ok(Input::PhoneGone(result)) => break result,
            Ok(Input::RecordStart(_)) | Ok(Input::RecordStop) => {}
            Ok(Input::Route(route)) => {
                write_link(
                    &mut link,
                    secure_key.as_ref(),
                    protocol::ROUTE,
                    route.as_bytes(),
                )
                .map_err(|error| format!("Couldn't switch call audio: {error}"))?;
                if route != "mac" {
                    if live.take().is_some() {
                        events(SessionEvent::Ready { via });
                    }
                    stop_recording(&mut recorder, events);
                }
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => {
                break Err("The audio reader stopped.".to_owned())
            }
        }
    };

    stop_recording(&mut recorder, events);
    drop(live);
    if let Err(error) = write_link(&mut link, secure_key.as_ref(), protocol::QUIT, &[]) {
        log::debug!("logName=quitNotSent, error={error}");
    }
    if let Err(error) = link.shutdown(Shutdown::Both) {
        log::debug!("logName=linkShutdownFailed, error={error}");
    }
    // Unblocks a reader stuck handing over a notice.
    drop(received);
    if reader.join().is_err() {
        log::error!("logName=audioReaderPanicked");
    }
    drop(helper);
    outcome
}

fn direct_audio_listener() -> Option<(DirectAudio, TcpListener, [u8; 32])> {
    let address = std::env::var("KITBRIDGE_PHONE_ADDRESS").ok()?;
    let host = if address.starts_with('[') {
        address
            .split_once(']')?
            .0
            .trim_start_matches('[')
            .to_owned()
    } else {
        address.rsplit_once(':')?.0.to_owned()
    };
    let peer_ip = host.parse::<std::net::IpAddr>().ok()?;
    if peer_ip.is_loopback() {
        return None;
    }
    let peer = SocketAddr::new(peer_ip, 47811);
    // Ask the routing table which Mac address the phone can reach. This also
    // selects a VPN interface when the encrypted Kitbridge link uses one.
    let route = UdpSocket::bind(("0.0.0.0", 0)).ok()?;
    route.connect(peer).ok()?;
    let local_ip = route.local_addr().ok()?.ip();
    let listener = TcpListener::bind(SocketAddr::new(local_ip, 0)).ok()?;
    listener.set_nonblocking(true).ok()?;
    let port = listener.local_addr().ok()?.port();
    let mut key = [0u8; 32];
    File::open("/dev/urandom").ok()?.read_exact(&mut key).ok()?;
    let key_hex = key
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>();
    Some((
        DirectAudio {
            host: local_ip.to_string(),
            port,
            key_hex,
        },
        listener,
        key,
    ))
}

fn accept_direct(
    listener: &TcpListener,
    key: &[u8; 32],
    stop: &AtomicBool,
) -> Result<TcpStream, String> {
    let deadline = Instant::now() + Duration::from_secs(8);
    let mut link = loop {
        if stop.load(Ordering::SeqCst) {
            return Err("Call audio was cancelled.".to_owned());
        }
        match listener.accept() {
            Ok((link, _)) => break link,
            Err(error)
                if error.kind() == std::io::ErrorKind::WouldBlock && Instant::now() < deadline =>
            {
                thread::sleep(Duration::from_millis(25))
            }
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                return Err("The phone couldn't open the direct Wi-Fi audio stream.".to_owned())
            }
            Err(error) => {
                return Err(format!(
                    "Couldn't accept the phone's Wi-Fi audio stream: {error}"
                ))
            }
        }
    };
    link.set_nonblocking(false)
        .map_err(|error| format!("Couldn't configure the Wi-Fi audio socket: {error}"))?;
    link.set_nodelay(true).map_err(|error| error.to_string())?;
    link.set_read_timeout(Some(HELLO_TIMEOUT))
        .map_err(|error| error.to_string())?;
    match protocol::read_secure_frame(&mut link, key)
        .map_err(|error| format!("Encrypted Wi-Fi audio handshake failed: {error}"))?
    {
        Some(Frame::Hello(hello)) => protocol::check_hello(&hello)?,
        Some(other) => {
            return Err(format!(
                "The phone sent {other:?} before its audio greeting."
            ))
        }
        None => return Err("The phone closed the Wi-Fi audio stream.".to_owned()),
    }
    link.set_read_timeout(None)
        .map_err(|error| error.to_string())?;
    link.set_write_timeout(Some(WRITE_TIMEOUT))
        .map_err(|error| error.to_string())?;
    Ok(link)
}

fn write_link(
    link: &mut TcpStream,
    key: Option<&[u8; 32]>,
    kind: u8,
    payload: &[u8],
) -> std::io::Result<()> {
    if let Some(key) = key {
        protocol::write_secure_frame(link, key, kind, payload)
    } else {
        protocol::write_frame(link, kind, payload)
    }
}

fn connect(port: u16) -> Result<TcpStream, String> {
    let address = SocketAddr::from(([127, 0, 0, 1], port));
    let mut link = TcpStream::connect_timeout(&address, CONNECT_TIMEOUT)
        .map_err(|error| format!("Couldn't reach the phone helper: {error}"))?;
    let configure = |result: std::io::Result<()>| {
        result.map_err(|error| format!("Couldn't set up the audio link: {error}"))
    };
    configure(link.set_nodelay(true))?;
    configure(link.set_read_timeout(Some(HELLO_TIMEOUT)))?;
    match protocol::read_frame(&mut link) {
        Ok(Some(Frame::Hello(hello))) => protocol::check_hello(&hello)?,
        Ok(Some(other)) => {
            return Err(format!(
                "The phone helper sent {other:?} before its greeting."
            ))
        }
        Ok(None) => return Err("The phone helper closed the connection.".to_owned()),
        Err(error) => return Err(format!("The phone helper didn't answer: {error}")),
    }
    configure(link.set_read_timeout(None))?;
    configure(link.set_write_timeout(Some(WRITE_TIMEOUT)))?;
    Ok(link)
}

/// The Mac's speaker and microphone while a call is live.
struct LiveAudio {
    speaker: Option<OpenStream>,
    microphone: Option<OpenStream>,
    to_link: Option<Resampler>,
    pending: Vec<f32>,
    buffer: Arc<Mutex<PlayoutBuffer>>,
    rate: Arc<AtomicU32>,
}

impl LiveAudio {
    fn open(
        config: &SessionConfig,
        playback: &Playback,
        buffer_ms: u32,
        inputs: SyncSender<Input>,
        events: &Events,
    ) -> Result<Self, String> {
        let speaker = open_speaker_stream(
            config.speaker.as_deref(),
            Arc::clone(&playback.buffer),
            inputs.clone(),
            Arc::clone(events),
        )?;
        let microphone = open_microphone_stream(
            config.microphone.as_deref(),
            inputs.clone(),
            Arc::clone(events),
        );
        let microphone = match microphone {
            Ok(microphone) => Some(microphone),
            Err(error) => {
                // Keep caller audio playing even when the Mac mic is denied or busy.
                events(SessionEvent::Warning {
                    message: format!(
                        "Mac microphone unavailable; caller audio will still play: {error}"
                    ),
                });
                None
            }
        };
        let per_ms = speaker.rate as usize / 1000;
        {
            let mut buffer = playback
                .buffer
                .lock()
                .map_err(|_| "The playback buffer broke.".to_owned())?;
            buffer.clear();
            buffer.resize(per_ms * buffer_ms as usize, per_ms * buffer_ms as usize * 4);
        }
        playback.rate.store(speaker.rate, Ordering::SeqCst);
        Ok(Self {
            to_link: microphone
                .as_ref()
                .map(|mic| Resampler::new(mic.rate, protocol::SAMPLE_RATE)),
            speaker: Some(speaker),
            microphone,
            pending: Vec::new(),
            buffer: Arc::clone(&playback.buffer),
            rate: Arc::clone(&playback.rate),
        })
    }

    fn reopen_speaker(
        &mut self,
        config: &SessionConfig,
        buffer_ms: u32,
        inputs: SyncSender<Input>,
        events: &Events,
    ) -> Result<(), String> {
        self.speaker.take();
        let mut last_error = String::new();
        let mut reopened = None;
        for delay in [120, 250, 500] {
            thread::sleep(Duration::from_millis(delay));
            match open_speaker_stream(
                config.speaker.as_deref(),
                Arc::clone(&self.buffer),
                inputs.clone(),
                Arc::clone(events),
            ) {
                Ok(speaker) => {
                    reopened = Some(speaker);
                    break;
                }
                Err(error) => last_error = error,
            }
        }
        let speaker = reopened.ok_or_else(|| last_error.clone())?;
        let per_ms = speaker.rate as usize / 1000;
        let mut buffer = self
            .buffer
            .lock()
            .map_err(|_| "The playback buffer broke.".to_owned())?;
        buffer.clear();
        buffer.resize(per_ms * buffer_ms as usize, per_ms * buffer_ms as usize * 4);
        drop(buffer);
        self.rate.store(speaker.rate, Ordering::SeqCst);
        self.speaker = Some(speaker);
        Ok(())
    }

    fn reopen_microphone(
        &mut self,
        config: &SessionConfig,
        inputs: SyncSender<Input>,
        events: &Events,
    ) -> Result<(), String> {
        self.microphone.take();
        let mut last_error = String::new();
        let mut reopened = None;
        for delay in [120, 250, 500] {
            thread::sleep(Duration::from_millis(delay));
            match open_microphone_stream(
                config.microphone.as_deref(),
                inputs.clone(),
                Arc::clone(events),
            ) {
                Ok(microphone) => {
                    reopened = Some(microphone);
                    break;
                }
                Err(error) => last_error = error,
            }
        }
        let microphone = reopened.ok_or_else(|| last_error.clone())?;
        self.to_link = Some(Resampler::new(microphone.rate, protocol::SAMPLE_RATE));
        self.microphone = Some(microphone);
        Ok(())
    }

    fn send(
        &mut self,
        link: &mut TcpStream,
        secure_key: Option<&[u8; 32]>,
        chunk: &[f32],
        muted: bool,
        mut recorder: Option<&mut WavRecorder>,
    ) -> Result<(), String> {
        if muted {
            self.pending.clear();
            self.pending.resize(protocol::FRAME_SAMPLES, 0.0);
        } else if let Some(resampler) = &mut self.to_link {
            resampler.process(chunk, &mut self.pending);
        } else {
            return Ok(());
        }
        while self.pending.len() >= protocol::FRAME_SAMPLES {
            let pcm = protocol::f32_to_pcm16(&self.pending[..protocol::FRAME_SAMPLES]);
            self.pending.drain(..protocol::FRAME_SAMPLES);
            if let Some(writer) = recorder.as_deref_mut() {
                writer.push_microphone(&pcm)?;
            }
            write_link(link, secure_key, protocol::UPLINK, &pcm)
                .map_err(|error| format!("The audio link broke: {error}"))?;
        }
        Ok(())
    }
}

fn open_speaker_stream(
    id: Option<&str>,
    buffer: Arc<Mutex<PlayoutBuffer>>,
    inputs: SyncSender<Input>,
    events: Events,
) -> Result<OpenStream, String> {
    let reported = Arc::new(AtomicBool::new(false));
    let error_reported = Arc::clone(&reported);
    sound::open_speaker(id, buffer, move |error| {
        if error_reported.swap(true, Ordering::SeqCst) {
            return;
        }
        let _ = inputs.try_send(Input::SpeakerFailure(error.clone()));
        events(SessionEvent::Warning {
            message: format!("Speaker problem: {error}"),
        });
    })
}

fn open_microphone_stream(
    id: Option<&str>,
    inputs: SyncSender<Input>,
    events: Events,
) -> Result<OpenStream, String> {
    let mic_inputs = inputs.clone();
    let reported = Arc::new(AtomicBool::new(false));
    let error_reported = Arc::clone(&reported);
    sound::open_microphone(
        id,
        move |samples| {
            // A full queue means the link is behind; dropping keeps the delay short.
            if mic_inputs
                .try_send(Input::Microphone(samples.to_vec()))
                .is_err()
            {
                log::debug!("logName=micChunkDropped");
            }
        },
        move |error| {
            if error_reported.swap(true, Ordering::SeqCst) {
                return;
            }
            let _ = inputs.try_send(Input::MicrophoneFailure(error.clone()));
            events(SessionEvent::Warning {
                message: format!("Microphone problem: {error}"),
            });
        },
    )
}

fn stop_recording(recorder: &mut Option<WavRecorder>, events: &Events) {
    let Some(mut writer) = recorder.take() else {
        return;
    };
    match writer.finish() {
        Ok(()) => events(SessionEvent::Recording {
            active: false,
            error: None,
        }),
        Err(error) => events(SessionEvent::Recording {
            active: false,
            error: Some(format!("Couldn't finalize call recording: {error}")),
        }),
    }
}

struct TimedPcm {
    at: Instant,
    samples: Vec<i16>,
}

/// Explicitly started, local-only stereo WAV recording (caller left, Mac microphone right).
struct WavRecorder {
    file: File,
    caller: VecDeque<TimedPcm>,
    microphone: VecDeque<TimedPcm>,
    data_bytes: u32,
}

impl WavRecorder {
    fn create(path: PathBuf) -> Result<Self, String> {
        let mut file = File::create(path).map_err(|error| error.to_string())?;
        file.write_all(&[0; 44])
            .map_err(|error| error.to_string())?;
        Ok(Self {
            file,
            caller: VecDeque::new(),
            microphone: VecDeque::new(),
            data_bytes: 0,
        })
    }

    fn push_caller(&mut self, pcm: &[u8]) -> Result<(), String> {
        self.push(pcm, true)
    }
    fn push_microphone(&mut self, pcm: &[u8]) -> Result<(), String> {
        self.push(pcm, false)
    }

    fn push(&mut self, pcm: &[u8], caller: bool) -> Result<(), String> {
        let samples: Vec<i16> = pcm
            .chunks_exact(2)
            .map(|p| i16::from_le_bytes([p[0], p[1]]))
            .collect();
        let queue = if caller {
            &mut self.caller
        } else {
            &mut self.microphone
        };
        for frame in samples.chunks(protocol::FRAME_SAMPLES) {
            if frame.len() == protocol::FRAME_SAMPLES {
                queue.push_back(TimedPcm {
                    at: Instant::now(),
                    samples: frame.to_vec(),
                });
            }
        }
        self.flush(false)
    }

    fn flush(&mut self, force: bool) -> Result<(), String> {
        loop {
            let caller_ready = self
                .caller
                .front()
                .is_some_and(|frame| force || frame.at.elapsed() >= Duration::from_millis(40));
            let mic_ready = self
                .microphone
                .front()
                .is_some_and(|frame| force || frame.at.elapsed() >= Duration::from_millis(40));
            let (left, right) = match (self.caller.front(), self.microphone.front()) {
                (Some(_), Some(_)) => (
                    self.caller.pop_front().unwrap().samples,
                    self.microphone.pop_front().unwrap().samples,
                ),
                (Some(_), None) if caller_ready => (
                    self.caller.pop_front().unwrap().samples,
                    vec![0; protocol::FRAME_SAMPLES],
                ),
                (None, Some(_)) if mic_ready => (
                    vec![0; protocol::FRAME_SAMPLES],
                    self.microphone.pop_front().unwrap().samples,
                ),
                _ => break,
            };
            let mut stereo = Vec::with_capacity(protocol::FRAME_SAMPLES * 4);
            for (caller, microphone) in left.iter().zip(right.iter()) {
                stereo.extend_from_slice(&caller.to_le_bytes());
                stereo.extend_from_slice(&microphone.to_le_bytes());
            }
            self.file
                .write_all(&stereo)
                .map_err(|error| error.to_string())?;
            self.data_bytes = self.data_bytes.saturating_add(stereo.len() as u32);
        }
        Ok(())
    }

    fn finish(&mut self) -> Result<(), String> {
        self.flush(true)?;
        let mut header = Vec::with_capacity(44);
        header.extend_from_slice(b"RIFF");
        header.extend_from_slice(&self.data_bytes.saturating_add(36).to_le_bytes());
        header.extend_from_slice(b"WAVEfmt ");
        header.extend_from_slice(&16u32.to_le_bytes());
        header.extend_from_slice(&1u16.to_le_bytes());
        header.extend_from_slice(&2u16.to_le_bytes());
        header.extend_from_slice(&16_000u32.to_le_bytes());
        header.extend_from_slice(&64_000u32.to_le_bytes());
        header.extend_from_slice(&4u16.to_le_bytes());
        header.extend_from_slice(&16u16.to_le_bytes());
        header.extend_from_slice(b"data");
        header.extend_from_slice(&self.data_bytes.to_le_bytes());
        self.file
            .seek(SeekFrom::Start(0))
            .and_then(|_| self.file.write_all(&header))
            .and_then(|_| self.file.flush())
            .map_err(|error| error.to_string())
    }
}

impl Drop for LiveAudio {
    fn drop(&mut self) {
        self.rate.store(0, Ordering::SeqCst);
        if let Ok(mut buffer) = self.buffer.lock() {
            buffer.clear();
        }
    }
}

fn spawn_reader(
    mut link: TcpStream,
    playback: &Playback,
    inputs: SyncSender<Input>,
    events: Events,
    stop: Arc<AtomicBool>,
    secure_key: Option<[u8; 32]>,
) -> Result<JoinHandle<()>, String> {
    let buffer = Arc::clone(&playback.buffer);
    let rate = Arc::clone(&playback.rate);
    thread::Builder::new()
        .name("call-audio-downlink".into())
        .spawn(move || {
            let result = read_phone(
                &mut link,
                &buffer,
                &rate,
                &inputs,
                &events,
                &stop,
                secure_key.as_ref(),
            );
            if inputs.send(Input::PhoneGone(result)).is_err() {
                log::debug!("logName=audioReaderFinishedAfterSession");
            }
        })
        .map_err(|error| format!("Couldn't start the audio reader: {error}"))
}

fn read_phone(
    link: &mut TcpStream,
    buffer: &Mutex<PlayoutBuffer>,
    rate: &AtomicU32,
    inputs: &SyncSender<Input>,
    events: &Events,
    stop: &AtomicBool,
    secure_key: Option<&[u8; 32]>,
) -> Result<(), String> {
    let mut speaker_rate = 0;
    let mut to_speaker = Resampler::new(protocol::SAMPLE_RATE, protocol::SAMPLE_RATE);
    let mut converted = Vec::new();
    let ended = |reason: String| {
        if stop.load(Ordering::SeqCst) {
            Ok(())
        } else {
            Err(reason)
        }
    };
    loop {
        let frame = if let Some(key) = secure_key {
            protocol::read_secure_frame(link, key)
        } else {
            protocol::read_frame(link)
        };
        match frame {
            Ok(Some(Frame::Downlink(pcm))) => {
                let current = rate.load(Ordering::SeqCst);
                if current == 0 {
                    continue;
                }
                let caller_samples = protocol::pcm16_to_f32(&pcm);
                let caller_level = rms(&caller_samples);
                let _ = inputs.try_send(Input::Caller(protocol::f32_to_pcm16(&caller_samples)));
                let _ = inputs.try_send(Input::CallerLevel(caller_level));
                if current != speaker_rate {
                    speaker_rate = current;
                    to_speaker = Resampler::new(protocol::SAMPLE_RATE, speaker_rate);
                }
                converted.clear();
                to_speaker.process(&caller_samples, &mut converted);
                buffer
                    .lock()
                    .map_err(|_| "The playback buffer broke.".to_owned())?
                    .push(&converted);
            }
            Ok(Some(Frame::Call(live))) => {
                if inputs.send(Input::CallLive(live)).is_err() {
                    return Ok(());
                }
            }
            Ok(Some(Frame::Error(message))) => events(SessionEvent::Warning {
                message: explain_phone_error(&message),
            }),
            Ok(Some(Frame::Status(status))) => {
                log::debug!("logName=helperStatus, status={status:?}")
            }
            Ok(Some(_)) => {}
            Ok(None) => return ended("The phone ended the audio link.".to_owned()),
            Err(error) => return ended(format!("The audio link broke: {error}")),
        }
    }
}

fn rms(samples: &[f32]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    (samples.iter().map(|sample| sample * sample).sum::<f32>() / samples.len() as f32).sqrt()
}

fn explain_phone_error(message: &str) -> String {
    if let Some(detail) = message.strip_prefix("uplink:") {
        format!(
            "The caller can't hear the Mac: this phone won't take audio into calls ({}).",
            detail.trim()
        )
    } else if let Some(detail) = message.strip_prefix("downlink:") {
        format!(
            "The caller's voice can't be captured on this phone ({}).",
            detail.trim()
        )
    } else if let Some(detail) = message.strip_prefix("mute:") {
        format!(
            "The phone's own microphone couldn't be muted ({}).",
            detail.trim()
        )
    } else {
        format!("The phone helper reported: {message}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn explains_helper_errors() {
        assert!(explain_phone_error("uplink: no telephony tx").contains("can't hear the Mac"));
        assert!(explain_phone_error("downlink: denied").contains("caller's voice"));
        assert!(explain_phone_error("mute: denied").contains("couldn't be muted"));
        assert!(explain_phone_error("other").contains("other"));
    }

    #[test]
    fn helper_greeting_is_checked_on_connect() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let phone = thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            protocol::write_frame(&mut socket, protocol::HELLO, b"PhoneBridge 1 16000 20").unwrap();
            let mut frame = [0u8; 3];
            std::io::Read::read_exact(&mut socket, &mut frame).unwrap();
            frame
        });
        let mut link = connect(port).unwrap();
        protocol::write_frame(&mut link, protocol::QUIT, &[]).unwrap();
        assert_eq!(phone.join().unwrap(), [protocol::QUIT, 0, 0]);
    }

    #[test]
    fn wrong_greeting_is_refused() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let phone = thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            protocol::write_frame(&mut socket, protocol::HELLO, b"PhoneBridge 9 8000 10").unwrap();
        });
        assert!(connect(port).unwrap_err().contains("different protocol"));
        phone.join().unwrap();
    }

    #[test]
    fn reader_forwards_call_state_and_ends_with_the_phone() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let phone = thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            protocol::write_frame(&mut socket, protocol::CALL, b"1").unwrap();
            protocol::write_frame(&mut socket, protocol::DOWNLINK, &[0u8; 640]).unwrap();
            protocol::write_frame(&mut socket, protocol::CALL, b"0").unwrap();
        });
        let link = TcpStream::connect(("127.0.0.1", port)).unwrap();
        let playback = Playback {
            buffer: Arc::new(Mutex::new(PlayoutBuffer::new(480, 4_800))),
            rate: Arc::new(AtomicU32::new(48_000)),
        };
        let (inputs, received) = mpsc::sync_channel(8);
        let events: Events = Arc::new(|_| {});
        let reader = spawn_reader(
            link,
            &playback,
            inputs,
            events,
            Arc::new(AtomicBool::new(false)),
            None,
        )
        .unwrap();
        phone.join().unwrap();
        let mut seen = Vec::new();
        while let Ok(input) = received.recv_timeout(Duration::from_secs(2)) {
            match input {
                Input::CallLive(live) => seen.push(format!("call {live}")),
                Input::PhoneGone(result) => {
                    seen.push(format!("gone {}", result.is_err()));
                    break;
                }
                _ => {}
            }
        }
        reader.join().unwrap();
        assert_eq!(seen, ["call true", "call false", "gone true"]);
        // 20 ms at 16 kHz becomes about 20 ms at 48 kHz once the filter has filled.
        assert!(playback.buffer.lock().unwrap().len() > 0);
    }
}
