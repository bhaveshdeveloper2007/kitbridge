//! Frames exchanged with the phone-side helper (android/helper):
//! `type (1 byte) | length (2 bytes, little-endian) | payload`.
//! Audio is 16 kHz mono 16-bit little-endian PCM in 20 ms frames.

use std::io::{self, Read, Write};

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};

pub const VERSION: u32 = 1;
pub const SAMPLE_RATE: u32 = 16_000;
pub const FRAME_MS: u32 = 20;
pub const FRAME_SAMPLES: usize = (SAMPLE_RATE / 1000 * FRAME_MS) as usize;

pub const HELLO: u8 = b'H';
pub const DOWNLINK: u8 = b'D';
pub const UPLINK: u8 = b'U';
pub const ERROR: u8 = b'E';
pub const STATUS: u8 = b'S';
/// Phone to Mac: `1` when a call's audio goes live, `0` when it ends.
pub const CALL: u8 = b'C';
pub const ROUTE: u8 = b'R';
pub const QUIT: u8 = b'Q';

const MAX_PAYLOAD: usize = u16::MAX as usize;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Frame {
    Hello(String),
    /// The caller's voice.
    Downlink(Vec<u8>),
    /// Whether a call's audio is live on the phone.
    Call(bool),
    Route(String),
    Error(String),
    Status(String),
    Other(u8),
}

pub fn write_frame(out: &mut impl Write, kind: u8, payload: &[u8]) -> io::Result<()> {
    let length = u16::try_from(payload.len())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "frame payload too long"))?;
    let [low, high] = length.to_le_bytes();
    out.write_all(&[kind, low, high])?;
    out.write_all(payload)?;
    out.flush()
}

/// Returns `None` when the connection closed cleanly between frames.
pub fn read_frame(input: &mut impl Read) -> io::Result<Option<Frame>> {
    let mut header = [0u8; 3];
    match input.read(&mut header[..1])? {
        0 => return Ok(None),
        _ => input.read_exact(&mut header[1..])?,
    }
    let length = u16::from_le_bytes([header[1], header[2]]) as usize;
    debug_assert!(length <= MAX_PAYLOAD);
    let mut payload = vec![0u8; length];
    input.read_exact(&mut payload)?;
    Ok(Some(decode_frame(header[0], payload)))
}

/// Write one audio protocol frame encrypted with the per-call 256-bit key.
/// The outer length and random nonce allow framing before authentication.
pub fn write_secure_frame(
    out: &mut (impl Write + ?Sized),
    key: &[u8; 32],
    kind: u8,
    payload: &[u8],
) -> io::Result<()> {
    let length = u16::try_from(payload.len())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "frame payload too long"))?;
    let cipher = Aes256Gcm::new_from_slice(key)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid audio key"))?;
    let mut nonce_bytes = [0u8; 12];
    std::fs::File::open("/dev/urandom")?.read_exact(&mut nonce_bytes)?;
    let mut plain = Vec::with_capacity(payload.len() + 3);
    plain.push(kind);
    plain.extend_from_slice(&length.to_le_bytes());
    plain.extend_from_slice(payload);
    let encrypted = cipher
        .encrypt(Nonce::from_slice(&nonce_bytes), plain.as_ref())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "couldn't encrypt audio frame"))?;
    let frame_len = (nonce_bytes.len() + encrypted.len()) as u32;
    out.write_all(&frame_len.to_be_bytes())?;
    out.write_all(&nonce_bytes)?;
    out.write_all(&encrypted)?;
    out.flush()
}

/// Read and authenticate one encrypted audio frame. Invalid or altered frames
/// terminate the stream instead of being passed into the call audio path.
pub fn read_secure_frame(input: &mut impl Read, key: &[u8; 32]) -> io::Result<Option<Frame>> {
    let mut len = [0u8; 4];
    match input.read(&mut len[..1])? {
        0 => return Ok(None),
        _ => input.read_exact(&mut len[1..])?,
    }
    let len = u32::from_be_bytes(len) as usize;
    if !(12 + 16 + 3..=12 + 16 + u16::MAX as usize + 3).contains(&len) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid encrypted audio frame length",
        ));
    }
    let mut nonce = [0u8; 12];
    input.read_exact(&mut nonce)?;
    let mut encrypted = vec![0u8; len - nonce.len()];
    input.read_exact(&mut encrypted)?;
    let cipher = Aes256Gcm::new_from_slice(key)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid audio key"))?;
    let plain = cipher
        .decrypt(Nonce::from_slice(&nonce), encrypted.as_ref())
        .map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                "audio frame authentication failed",
            )
        })?;
    if plain.len() < 3 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "truncated decrypted audio frame",
        ));
    }
    let length = u16::from_le_bytes([plain[1], plain[2]]) as usize;
    if plain.len() != length + 3 {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid decrypted audio frame length",
        ));
    }
    Ok(Some(decode_frame(plain[0], plain[3..].to_vec())))
}

fn decode_frame(kind: u8, payload: Vec<u8>) -> Frame {
    let text = || String::from_utf8_lossy(&payload).into_owned();
    match kind {
        HELLO => Frame::Hello(text()),
        DOWNLINK => Frame::Downlink(payload),
        CALL => Frame::Call(payload.first() == Some(&b'1')),
        ROUTE => Frame::Route(text()),
        ERROR => Frame::Error(text()),
        STATUS => Frame::Status(text()),
        other => Frame::Other(other),
    }
}

/// Checks the helper's `PhoneBridge VERSION SAMPLE_RATE FRAME_MS` greeting.
pub fn check_hello(hello: &str) -> Result<(), String> {
    let expected = format!("PhoneBridge {VERSION} {SAMPLE_RATE} {FRAME_MS}");
    let normalized = hello.split_whitespace().collect::<Vec<_>>().join(" ");
    if normalized == expected {
        Ok(())
    } else if normalized.starts_with("PhoneBridge ") {
        Err(format!(
            "the phone helper speaks a different protocol ({normalized})"
        ))
    } else {
        Err(format!(
            "unexpected greeting from the phone helper: {hello:?}"
        ))
    }
}

pub fn pcm16_to_f32(bytes: &[u8]) -> Vec<f32> {
    let (pairs, _odd_byte) = bytes.as_chunks::<2>();
    pairs
        .iter()
        .map(|pair| f32::from(i16::from_le_bytes(*pair)) / 32768.0)
        .collect()
}

pub fn f32_to_pcm16(samples: &[f32]) -> Vec<u8> {
    samples
        .iter()
        .flat_map(|sample| ((sample.clamp(-1.0, 1.0) * 32767.0).round() as i16).to_le_bytes())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames_round_trip() {
        let mut wire = Vec::new();
        write_frame(&mut wire, HELLO, b"PhoneBridge 1 16000 20").unwrap();
        write_frame(&mut wire, DOWNLINK, &[1, 2, 3, 4]).unwrap();
        write_frame(&mut wire, ERROR, "uplink: nope".as_bytes()).unwrap();
        write_frame(&mut wire, CALL, b"1").unwrap();
        write_frame(&mut wire, CALL, b"0").unwrap();
        let mut reader = wire.as_slice();
        assert_eq!(
            read_frame(&mut reader).unwrap(),
            Some(Frame::Hello("PhoneBridge 1 16000 20".into()))
        );
        assert_eq!(
            read_frame(&mut reader).unwrap(),
            Some(Frame::Downlink(vec![1, 2, 3, 4]))
        );
        assert_eq!(
            read_frame(&mut reader).unwrap(),
            Some(Frame::Error("uplink: nope".into()))
        );
        assert_eq!(read_frame(&mut reader).unwrap(), Some(Frame::Call(true)));
        assert_eq!(read_frame(&mut reader).unwrap(), Some(Frame::Call(false)));
        assert_eq!(read_frame(&mut reader).unwrap(), None);
    }

    #[test]
    fn truncated_frame_is_an_error() {
        let wire = [DOWNLINK, 10, 0, 1, 2];
        assert!(read_frame(&mut wire.as_slice()).is_err());
    }

    #[test]
    fn hello_must_match() {
        assert!(check_hello("PhoneBridge 1 16000 20").is_ok());
        assert!(check_hello("PhoneBridge 2 16000 20").is_err());
        assert!(check_hello("hello").is_err());
    }

    #[test]
    fn pcm_conversion_round_trips_and_clips() {
        let samples = [0.0, 0.5, -0.5, 1.5, -1.5];
        let back = pcm16_to_f32(&f32_to_pcm16(&samples));
        assert!((back[1] - 0.5).abs() < 1e-3);
        assert!((back[2] + 0.5).abs() < 1e-3);
        assert!(back[3] <= 1.0 && back[3] > 0.99);
        assert!(back[4] >= -1.0 && back[4] < -0.99);
        assert_eq!(f32_to_pcm16(&[0.0]).len(), 2);
    }

    #[test]
    fn secure_frames_authenticate_and_round_trip() {
        let key = [0x5a; 32];
        let mut wire = Vec::new();
        write_secure_frame(&mut wire, &key, DOWNLINK, &[7, 8, 9]).unwrap();
        assert_eq!(
            read_secure_frame(&mut wire.as_slice(), &key).unwrap(),
            Some(Frame::Downlink(vec![7, 8, 9]))
        );
        let last = wire.len() - 1;
        wire[last] ^= 1;
        assert!(read_secure_frame(&mut wire.as_slice(), &key).is_err());
    }
}
