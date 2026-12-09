//! Holds the caller's voice between the network and the speaker. Audio
//! arrives in bursts and on the phone's clock but is played on the Mac's, so
//! the buffer starts playing only once it holds `target` samples, goes quiet
//! and refills if it runs dry, and drops the oldest audio if it grows past
//! `limit`, which keeps the delay bounded.

use std::collections::VecDeque;

pub struct PlayoutBuffer {
    samples: VecDeque<f32>,
    target: usize,
    limit: usize,
    playing: bool,
}

impl PlayoutBuffer {
    pub fn new(target: usize, limit: usize) -> Self {
        Self {
            samples: VecDeque::with_capacity(limit),
            target,
            limit: limit.max(target * 2),
            playing: false,
        }
    }

    /// Sets the sizes once the speaker's sample rate is known.
    pub fn resize(&mut self, target: usize, limit: usize) {
        self.target = target;
        self.limit = limit.max(target * 2);
    }

    pub fn clear(&mut self) {
        self.samples.clear();
        self.playing = false;
    }

    pub fn push(&mut self, samples: &[f32]) {
        self.samples.extend(samples);
        if self.samples.len() > self.limit {
            let excess = self.samples.len() - self.target;
            self.samples.drain(..excess);
        }
    }

    /// Fills `out` with the next samples, or silence while (re)filling.
    pub fn fill(&mut self, out: &mut [f32]) {
        if !self.playing && self.samples.len() >= self.target {
            self.playing = true;
        }
        let available = if self.playing {
            self.samples.len().min(out.len())
        } else {
            0
        };
        for (slot, sample) in out.iter_mut().zip(self.samples.drain(..available)) {
            *slot = sample;
        }
        if self.playing && available < out.len() && available > 0 {
            // Fade a short underrun tail instead of cutting the last voice
            // sample straight to zero, which makes Wi-Fi jitter sound like a click.
            let fade_before = available.min(240);
            let fade_after = (out.len() - available).min(240);
            let fade_start = available - fade_before;
            let fade_len = fade_before + fade_after;
            let level = out[fade_start];
            for (index, sample) in out[fade_start..fade_start + fade_len]
                .iter_mut()
                .enumerate()
            {
                *sample = level * (1.0 - (index + 1) as f32 / fade_len as f32);
            }
            out[fade_start + fade_len..].fill(0.0);
        } else {
            out[available..].fill(0.0);
        }
        if self.playing && available < out.len() {
            self.playing = false;
        }
    }

    #[cfg(test)]
    pub(crate) fn len(&self) -> usize {
        self.samples.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn waits_for_target_before_playing() {
        let mut buffer = PlayoutBuffer::new(4, 16);
        buffer.push(&[0.1, 0.2, 0.3]);
        let mut out = [9.0; 2];
        buffer.fill(&mut out);
        assert_eq!(out, [0.0, 0.0]);
        buffer.push(&[0.4]);
        buffer.fill(&mut out);
        assert_eq!(out, [0.1, 0.2]);
    }

    #[test]
    fn fades_to_quiet_and_refills_after_running_dry() {
        let mut buffer = PlayoutBuffer::new(2, 16);
        buffer.push(&[0.1, 0.2, 0.3]);
        let mut out = [9.0; 4];
        buffer.fill(&mut out);
        assert_eq!(out, [0.075, 0.05, 0.025, 0.0]);
        buffer.push(&[0.4]);
        buffer.fill(&mut out);
        assert_eq!(out, [0.0; 4], "must refill to target before resuming");
        buffer.push(&[0.5]);
        buffer.fill(&mut out);
        assert_eq!(out, [0.3, 0.2, 0.1, 0.0]);
    }

    #[test]
    fn drops_oldest_audio_past_the_limit() {
        let mut buffer = PlayoutBuffer::new(2, 4);
        buffer.push(&[1.0, 2.0, 3.0, 4.0, 5.0]);
        assert_eq!(buffer.len(), 2);
        let mut out = [0.0; 2];
        buffer.fill(&mut out);
        assert_eq!(out, [4.0, 5.0]);
    }
}
