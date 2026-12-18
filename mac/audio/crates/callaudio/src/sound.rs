//! The Mac's microphone and speakers (or headset), through cpal. Streams are
//! converted to mono f32 at the device's own rate; the session resamples.

use std::sync::{Arc, Mutex};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{ErrorKind, FromSample, Sample, SampleFormat, SizedSample, StreamConfig};
use serde::Serialize;

use crate::playout::PlayoutBuffer;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SoundDevice {
    /// Stable id to keep in settings.
    pub id: String,
    pub name: String,
}

pub fn input_devices() -> Vec<SoundDevice> {
    match cpal::default_host().input_devices() {
        Ok(devices) => devices.filter_map(describe).collect(),
        Err(error) => {
            log::warn!("logName=inputDevicesFailed, error={error}");
            Vec::new()
        }
    }
}

pub fn output_devices() -> Vec<SoundDevice> {
    match cpal::default_host().output_devices() {
        Ok(devices) => devices.filter_map(describe).collect(),
        Err(error) => {
            log::warn!("logName=outputDevicesFailed, error={error}");
            Vec::new()
        }
    }
}

fn describe(device: cpal::Device) -> Option<SoundDevice> {
    let id = device.id().ok()?.to_string();
    Some(SoundDevice {
        id,
        name: device.to_string(),
    })
}

pub(crate) struct OpenStream {
    // Dropping the stream stops it.
    _stream: cpal::Stream,
    pub(crate) rate: u32,
}

#[derive(Clone, Copy)]
enum Direction {
    Input,
    Output,
}

pub(crate) fn open_microphone(
    id: Option<&str>,
    on_audio: impl FnMut(&[f32]) + Send + 'static,
    on_error: impl FnMut(String) + Send + 'static,
) -> Result<OpenStream, String> {
    let host = cpal::default_host();
    let device = pick(&host, id, Direction::Input)?;
    let supported = device
        .default_input_config()
        .map_err(|error| explain(&error, "microphone"))?;
    let config = supported.config();
    let rate = config.sample_rate;
    let stream = match supported.sample_format() {
        SampleFormat::F32 => input_stream::<f32>(&device, config, on_audio, on_error),
        SampleFormat::I16 => input_stream::<i16>(&device, config, on_audio, on_error),
        SampleFormat::I32 => input_stream::<i32>(&device, config, on_audio, on_error),
        other => Err(format!(
            "The microphone uses a sample format PhoneBridge can't read ({other})."
        )),
    }?;
    stream
        .play()
        .map_err(|error| explain(&error, "microphone"))?;
    Ok(OpenStream {
        _stream: stream,
        rate,
    })
}

pub(crate) fn open_speaker(
    id: Option<&str>,
    playout: Arc<Mutex<PlayoutBuffer>>,
    on_error: impl FnMut(String) + Send + 'static,
) -> Result<OpenStream, String> {
    let host = cpal::default_host();
    let device = pick(&host, id, Direction::Output)?;
    let supported = device
        .default_output_config()
        .map_err(|error| explain(&error, "speaker"))?;
    let config = supported.config();
    let rate = config.sample_rate;
    let stream = match supported.sample_format() {
        SampleFormat::F32 => output_stream::<f32>(&device, config, playout, on_error),
        SampleFormat::I16 => output_stream::<i16>(&device, config, playout, on_error),
        SampleFormat::I32 => output_stream::<i32>(&device, config, playout, on_error),
        other => Err(format!(
            "The speaker uses a sample format PhoneBridge can't write ({other})."
        )),
    }?;
    stream.play().map_err(|error| explain(&error, "speaker"))?;
    Ok(OpenStream {
        _stream: stream,
        rate,
    })
}

fn input_stream<T>(
    device: &cpal::Device,
    config: StreamConfig,
    mut on_audio: impl FnMut(&[f32]) + Send + 'static,
    mut on_error: impl FnMut(String) + Send + 'static,
) -> Result<cpal::Stream, String>
where
    T: SizedSample,
    f32: FromSample<T>,
{
    let channels = usize::from(config.channels.max(1));
    let mut mono = Vec::new();
    device
        .build_input_stream::<T, _, _>(
            config,
            move |data: &[T], _| {
                mono.clear();
                mono.extend(data.chunks(channels).map(|frame| {
                    frame
                        .iter()
                        .map(|sample| f32::from_sample(*sample))
                        .sum::<f32>()
                        / frame.len() as f32
                }));
                on_audio(&mono);
            },
            move |error| on_error(error.to_string()),
            None,
        )
        .map_err(|error| explain(&error, "microphone"))
}

fn output_stream<T>(
    device: &cpal::Device,
    config: StreamConfig,
    playout: Arc<Mutex<PlayoutBuffer>>,
    mut on_error: impl FnMut(String) + Send + 'static,
) -> Result<cpal::Stream, String>
where
    T: SizedSample + FromSample<f32>,
{
    let channels = usize::from(config.channels.max(1));
    let mut mono = Vec::new();
    let mut last_sample = 0.0f32;
    device
        .build_output_stream::<T, _, _>(
            config,
            move |data: &mut [T], _| {
                mono.resize(data.len() / channels, 0.0);
                // Never wait on the network thread from the audio thread.
                match playout.try_lock() {
                    Ok(mut buffer) => buffer.fill(&mut mono),
                    Err(_) => {
                        // A brief lock collision must not hard-cut a nonzero
                        // output sample; taper the missed device block quietly.
                        let fade = mono.len().min(240);
                        for (index, sample) in mono[..fade].iter_mut().enumerate() {
                            *sample = last_sample * (fade - index - 1) as f32 / fade.max(1) as f32;
                        }
                        mono[fade..].fill(0.0);
                    }
                }
                if let Some(sample) = mono.last() {
                    last_sample = *sample;
                }
                for (frame, sample) in data.chunks_mut(channels).zip(&mono) {
                    frame.fill(T::from_sample(*sample));
                }
            },
            move |error| on_error(error.to_string()),
            None,
        )
        .map_err(|error| explain(&error, "speaker"))
}

fn pick(host: &cpal::Host, id: Option<&str>, direction: Direction) -> Result<cpal::Device, String> {
    if let Some(id) = id {
        match id.parse::<cpal::DeviceId>() {
            Ok(device_id) => match host.device_by_id(&device_id) {
                Some(device) => return Ok(device),
                None => log::warn!("logName=savedSoundDeviceMissing, usingDefault=true"),
            },
            Err(error) => log::warn!("logName=savedSoundDeviceUnreadable, error={error}"),
        }
    }
    match direction {
        Direction::Input => host
            .default_input_device()
            .ok_or_else(|| "No microphone is available.".to_owned()),
        Direction::Output => host
            .default_output_device()
            .ok_or_else(|| "No speaker or headset is available.".to_owned()),
    }
}

fn explain(error: &cpal::Error, what: &str) -> String {
    match error.kind() {
        ErrorKind::PermissionDenied if what == "microphone" => {
            "PhoneBridge isn't allowed to use the microphone. Turn it on in System Settings › \
             Privacy & Security › Microphone."
                .to_owned()
        }
        ErrorKind::DeviceNotAvailable => format!("The {what} was disconnected."),
        ErrorKind::DeviceBusy => format!("Another app is using the {what}."),
        _ => format!("The {what} couldn't be used: {error}"),
    }
}
