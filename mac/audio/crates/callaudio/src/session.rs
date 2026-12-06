//! Call audio on the Mac. A session connects to the phone helper ahead of
//! time (while the phone rings, say) and waits; when the phone reports that a
//! call's audio is live, it opens the Mac's speaker and microphone, plays the
//! caller and sends the microphone into the call, and closes them again when
//! the call ends. The session thread owns the audio streams.

use std::net::{Shutdown, SocketAddr, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError, SyncSender};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use serde::Serialize;

use crate::adb::Adb;
use crate::helper::HelperProcess;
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
    Connecting { step: String },
    /// Connected to the phone and waiting for a call's audio to go live.
    Ready { via: Via },
    /// A call is live and its audio runs through the Mac.
    Live { via: Via },
    /// Live, low-rate voice levels for the call indicator; these never include audio samples.
    Level { microphone: f32, caller: f32 },
    /// Audio flows, but something is missing or degraded.
    Warning { message: String },
    Stopped { error: Option<String> },
}

type Events = Arc<dyn Fn(SessionEvent) + Send + Sync>;

enum Input {
    Microphone(Vec<f32>),
    CallerLevel(f32),
    CallLive(bool),
    PhoneGone(Result<(), String>),
    Route(String),
}

pub struct Session {
    stop: Arc<AtomicBool>,
    control: SyncSender<Input>,
    thread: Option<JoinHandle<()>>,
}

impl Session {
    pub fn start(config: SessionConfig, on_event: impl Fn(SessionEvent) + Send + Sync + 'static) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let (control, commands) = mpsc::sync_channel(8);
        let events: Events = Arc::new(on_event);
        let spawned = {
            let stop = Arc::clone(&stop);
            let events = Arc::clone(&events);
            thread::Builder::new().name("call-audio".into()).spawn(move || {
                let error = run(&config, &stop, &events, commands).err();
                events(SessionEvent::Stopped { error });
            })
        };
        match spawned {
            Ok(thread) => Self { stop, control, thread: Some(thread) },
            Err(error) => {
                events(SessionEvent::Stopped { error: Some(format!("Couldn't start call audio: {error}")) });
                Self { stop, control, thread: None }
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

fn run(config: &SessionConfig, stop: &Arc<AtomicBool>, events: &Events, commands: mpsc::Receiver<Input>) -> Result<(), String> {
    events(SessionEvent::Connecting { step: "Finding the phone…".to_owned() });
    let target = network::find_phone(&config.adb, &config.prefs)?;
    if stop.load(Ordering::SeqCst) {
        return Ok(());
    }
    let via = target.via;
    events(SessionEvent::Connecting { step: format!("Connecting over {}…", via.label()) });
    let helper = HelperProcess::start(&config.adb, &target.serial, via.buffer_ms(), config.mute_phone_mic, &config.initial_route)?;
    let mut link = connect(helper.port)?;

    let playback = Playback {
        buffer: Arc::new(Mutex::new(PlayoutBuffer::new(0, 0))),
        rate: Arc::new(AtomicU32::new(0)),
    };
    let (inputs, received) = mpsc::sync_channel::<Input>(INPUT_QUEUE);
    let reader_link = link
        .try_clone()
        .map_err(|error| format!("Couldn't share the audio link: {error}"))?;
    let reader = spawn_reader(reader_link, &playback, inputs.clone(), Arc::clone(events), Arc::clone(stop))?;
    events(SessionEvent::Ready { via });

    let mut live: Option<LiveAudio> = None;
    let mut microphone_level = 0.0f32;
    let mut caller_level = 0.0f32;
    let mut last_level_event = std::time::Instant::now();
    let outcome = loop {
        if stop.load(Ordering::SeqCst) {
            break Ok(());
        }
        while let Ok(Input::Route(route)) = commands.try_recv() {
            protocol::write_frame(&mut link, protocol::ROUTE, route.as_bytes())
                .map_err(|error| format!("Couldn't switch call audio: {error}"))?;
            if route != "mac" && live.take().is_some() {
                events(SessionEvent::Ready { via });
            }
        }
        match received.recv_timeout(POLL) {
            Ok(Input::Microphone(chunk)) => {
                microphone_level = if config.mute_mac_mic { 0.0 } else { rms(&chunk) };
                if let Some(audio) = &mut live {
                    if let Err(error) = audio.send(&mut link, &chunk, config.mute_mac_mic) {
                        break Err(error);
                    }
                }
                if last_level_event.elapsed() >= Duration::from_millis(50) {
                    events(SessionEvent::Level { microphone: microphone_level, caller: caller_level });
                    last_level_event = std::time::Instant::now();
                }
            }
            Ok(Input::CallerLevel(level)) => {
                caller_level = level;
                if last_level_event.elapsed() >= Duration::from_millis(50) {
                    events(SessionEvent::Level { microphone: microphone_level, caller: caller_level });
                    last_level_event = std::time::Instant::now();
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
            }
            Ok(Input::CallLive(true)) => {}
            Ok(Input::PhoneGone(result)) => break result,
            Ok(Input::Route(route)) => {
                protocol::write_frame(&mut link, protocol::ROUTE, route.as_bytes())
                    .map_err(|error| format!("Couldn't switch call audio: {error}"))?;
                if route != "mac" && live.take().is_some() { events(SessionEvent::Ready { via }); }
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => break Err("The audio reader stopped.".to_owned()),
        }
    };

    drop(live);
    if let Err(error) = protocol::write_frame(&mut link, protocol::QUIT, &[]) {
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

fn connect(port: u16) -> Result<TcpStream, String> {
    let address = SocketAddr::from(([127, 0, 0, 1], port));
    let mut link = TcpStream::connect_timeout(&address, CONNECT_TIMEOUT)
        .map_err(|error| format!("Couldn't reach the phone helper: {error}"))?;
    let configure =
        |result: std::io::Result<()>| result.map_err(|error| format!("Couldn't set up the audio link: {error}"));
    configure(link.set_nodelay(true))?;
    configure(link.set_read_timeout(Some(HELLO_TIMEOUT)))?;
    match protocol::read_frame(&mut link) {
        Ok(Some(Frame::Hello(hello))) => protocol::check_hello(&hello)?,
        Ok(Some(other)) => return Err(format!("The phone helper sent {other:?} before its greeting.")),
        Ok(None) => return Err("The phone helper closed the connection.".to_owned()),
        Err(error) => return Err(format!("The phone helper didn't answer: {error}")),
    }
    configure(link.set_read_timeout(None))?;
    configure(link.set_write_timeout(Some(WRITE_TIMEOUT)))?;
    Ok(link)
}

/// The Mac's speaker and microphone while a call is live.
struct LiveAudio {
    _speaker: OpenStream,
    _microphone: OpenStream,
    to_link: Resampler,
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
        let speaker_events = Arc::clone(events);
        let speaker = sound::open_speaker(config.speaker.as_deref(), Arc::clone(&playback.buffer), move |error| {
            speaker_events(SessionEvent::Warning { message: format!("Speaker problem: {error}") });
        })?;
        let mic_events = Arc::clone(events);
        let microphone = sound::open_microphone(
            config.microphone.as_deref(),
            move |samples| {
                // A full queue means the link is behind; dropping keeps the delay short.
                if inputs.try_send(Input::Microphone(samples.to_vec())).is_err() {
                    log::debug!("logName=micChunkDropped");
                }
            },
            move |error| mic_events(SessionEvent::Warning { message: format!("Microphone problem: {error}") }),
        )?;
        let per_ms = speaker.rate as usize / 1000;
        {
            let mut buffer = playback.buffer.lock().map_err(|_| "The playback buffer broke.".to_owned())?;
            buffer.clear();
            buffer.resize(per_ms * buffer_ms as usize, per_ms * buffer_ms as usize * 4);
        }
        playback.rate.store(speaker.rate, Ordering::SeqCst);
        Ok(Self {
            to_link: Resampler::new(microphone.rate, protocol::SAMPLE_RATE),
            _speaker: speaker,
            _microphone: microphone,
            pending: Vec::new(),
            buffer: Arc::clone(&playback.buffer),
            rate: Arc::clone(&playback.rate),
        })
    }

    fn send(&mut self, link: &mut TcpStream, chunk: &[f32], muted: bool) -> Result<(), String> {
        if muted {
            self.pending.clear();
            self.pending.resize(protocol::FRAME_SAMPLES, 0.0);
        } else {
            self.to_link.process(chunk, &mut self.pending);
        }
        while self.pending.len() >= protocol::FRAME_SAMPLES {
            let pcm = protocol::f32_to_pcm16(&self.pending[..protocol::FRAME_SAMPLES]);
            self.pending.drain(..protocol::FRAME_SAMPLES);
            protocol::write_frame(link, protocol::UPLINK, &pcm)
                .map_err(|error| format!("The audio link broke: {error}"))?;
        }
        Ok(())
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
) -> Result<JoinHandle<()>, String> {
    let buffer = Arc::clone(&playback.buffer);
    let rate = Arc::clone(&playback.rate);
    thread::Builder::new()
        .name("call-audio-downlink".into())
        .spawn(move || {
            let result = read_phone(&mut link, &buffer, &rate, &inputs, &events, &stop);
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
) -> Result<(), String> {
    let mut speaker_rate = 0;
    let mut to_speaker = Resampler::new(protocol::SAMPLE_RATE, protocol::SAMPLE_RATE);
    let mut converted = Vec::new();
    let ended = |reason: String| if stop.load(Ordering::SeqCst) { Ok(()) } else { Err(reason) };
    loop {
        match protocol::read_frame(link) {
            Ok(Some(Frame::Downlink(pcm))) => {
                let current = rate.load(Ordering::SeqCst);
                if current == 0 {
                    continue;
                }
                let caller_samples = protocol::pcm16_to_f32(&pcm);
                let caller_level = rms(&caller_samples);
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
            Ok(Some(Frame::Error(message))) => events(SessionEvent::Warning { message: explain_phone_error(&message) }),
            Ok(Some(Frame::Status(status))) => log::debug!("logName=helperStatus, status={status:?}"),
            Ok(Some(_)) => {}
            Ok(None) => return ended("The phone ended the audio link.".to_owned()),
            Err(error) => return ended(format!("The audio link broke: {error}")),
        }
    }
}

fn rms(samples: &[f32]) -> f32 {
    if samples.is_empty() { return 0.0; }
    (samples.iter().map(|sample| sample * sample).sum::<f32>() / samples.len() as f32).sqrt()
}

fn explain_phone_error(message: &str) -> String {
    if let Some(detail) = message.strip_prefix("uplink:") {
        format!("The caller can't hear the Mac: this phone won't take audio into calls ({}).", detail.trim())
    } else if let Some(detail) = message.strip_prefix("downlink:") {
        format!("The caller's voice can't be captured on this phone ({}).", detail.trim())
    } else if let Some(detail) = message.strip_prefix("mute:") {
        format!("The phone's own microphone couldn't be muted ({}).", detail.trim())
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
        let reader = spawn_reader(link, &playback, inputs, events, Arc::new(AtomicBool::new(false))).unwrap();
        phone.join().unwrap();
        let mut seen = Vec::new();
        while let Ok(input) = received.recv_timeout(Duration::from_secs(2)) {
            match input {
                Input::CallLive(live) => seen.push(format!("call {live}")),
                Input::PhoneGone(result) => {
                    seen.push(format!("gone {}", result.is_err()));
                    break;
                }
                Input::Microphone(_) => {}
            }
        }
        reader.join().unwrap();
        assert_eq!(seen, ["call true", "call false", "gone true"]);
        // 20 ms at 16 kHz becomes about 20 ms at 48 kHz once the filter has filled.
        assert!(playback.buffer.lock().unwrap().len() > 0);
    }
}
