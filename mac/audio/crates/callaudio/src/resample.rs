//! Streaming sample-rate conversion by band-limited (windowed-sinc)
//! interpolation. Mac audio devices usually run at 44.1 or 48 kHz while the
//! call link runs at 16 kHz.

use std::f64::consts::PI;

/// Zero crossings of the sinc on each side, at the narrower of the two rates.
const ZERO_CROSSINGS: f64 = 16.0;
/// Keep the passband a little below Nyquist so the filter has room to roll off.
const BANDWIDTH: f64 = 0.92;
/// Kernel table entries per input sample of distance.
const TABLE_STEPS: usize = 256;

pub struct Resampler {
    /// Input samples advanced per output sample.
    step: f64,
    /// Filter half-width in input samples.
    radius: usize,
    /// The windowed sinc sampled from distance 0 to `radius`.
    kernel: Vec<f64>,
    buffer: Vec<f32>,
    /// Time of the next output sample, in input samples from `buffer[0]`.
    position: f64,
    passthrough: bool,
}

impl Resampler {
    pub fn new(from_rate: u32, to_rate: u32) -> Self {
        let step = f64::from(from_rate) / f64::from(to_rate);
        let cutoff = (1.0 / step).min(1.0) * BANDWIDTH;
        let radius = (ZERO_CROSSINGS / cutoff).ceil() as usize;
        let kernel = (0..=radius * TABLE_STEPS + 1)
            .map(|i| {
                let distance = i as f64 / TABLE_STEPS as f64;
                cutoff * sinc(cutoff * distance) * hann(distance / radius as f64)
            })
            .collect();
        Self {
            step,
            radius,
            kernel,
            // Leading silence lets the first output sample see a full window.
            buffer: vec![0.0; radius],
            position: radius as f64,
            passthrough: from_rate == to_rate,
        }
    }

    pub fn process(&mut self, input: &[f32], output: &mut Vec<f32>) {
        if self.passthrough {
            output.extend_from_slice(input);
            return;
        }
        self.buffer.extend_from_slice(input);
        while self.position + (self.radius as f64) < self.buffer.len() as f64 {
            output.push(self.interpolate(self.position));
            self.position += self.step;
        }
        let consumed = (self.position.floor() as usize).saturating_sub(self.radius);
        if consumed > 0 {
            self.buffer.drain(..consumed);
            self.position -= consumed as f64;
        }
    }

    fn interpolate(&self, time: f64) -> f32 {
        let center = time.floor() as isize;
        let radius = self.radius as isize;
        let mut sum = 0.0;
        let mut weight = 0.0;
        for index in (center - radius + 1)..=(center + radius) {
            let tap = self.tap(time - index as f64);
            sum += tap * f64::from(self.buffer[index as usize]);
            weight += tap;
        }
        // Normalising by the tap sum keeps the DC gain exactly 1.
        (sum / weight) as f32
    }

    fn tap(&self, distance: f64) -> f64 {
        let scaled = distance.abs() * TABLE_STEPS as f64;
        let index = scaled as usize;
        if index + 1 >= self.kernel.len() {
            return 0.0;
        }
        let fraction = scaled - index as f64;
        self.kernel[index] * (1.0 - fraction) + self.kernel[index + 1] * fraction
    }
}

fn sinc(x: f64) -> f64 {
    if x.abs() < 1e-9 {
        1.0
    } else {
        (PI * x).sin() / (PI * x)
    }
}

fn hann(x: f64) -> f64 {
    if x.abs() >= 1.0 {
        0.0
    } else {
        0.5 * (1.0 + (PI * x).cos())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(rate: u32, frequency: f64, seconds: f64) -> Vec<f32> {
        let count = (f64::from(rate) * seconds) as usize;
        (0..count)
            .map(|n| (2.0 * PI * frequency * n as f64 / f64::from(rate)).sin() as f32 * 0.5)
            .collect()
    }

    fn convert(from: u32, to: u32, input: &[f32], chunk: usize) -> Vec<f32> {
        let mut resampler = Resampler::new(from, to);
        let mut output = Vec::new();
        for piece in input.chunks(chunk) {
            resampler.process(piece, &mut output);
        }
        output
    }

    fn rms(samples: &[f32]) -> f64 {
        (samples.iter().map(|s| f64::from(*s).powi(2)).sum::<f64>() / samples.len() as f64).sqrt()
    }

    fn zero_crossings(samples: &[f32]) -> usize {
        samples
            .windows(2)
            .filter(|w| (w[0] < 0.0) != (w[1] < 0.0))
            .count()
    }

    #[test]
    fn same_rate_passes_through() {
        let input = sine(16_000, 440.0, 0.1);
        assert_eq!(convert(16_000, 16_000, &input, 160), input);
    }

    #[test]
    fn output_length_follows_the_ratio() {
        let input = vec![0.0; 48_000];
        let output = convert(48_000, 16_000, &input, 480);
        assert!(
            (output.len() as i64 - 16_000).abs() < 40,
            "{}",
            output.len()
        );
        let output = convert(16_000, 44_100, &input[..16_000], 320);
        assert!(
            (output.len() as i64 - 44_100).abs() < 120,
            "{}",
            output.len()
        );
    }

    #[test]
    fn keeps_a_voice_band_tone() {
        let output = convert(48_000, 16_000, &sine(48_000, 1_000.0, 1.0), 512);
        let steady = &output[2_000..14_000];
        assert!(
            (rms(steady) - 0.5 / 2f64.sqrt()).abs() < 0.01,
            "rms {}",
            rms(steady)
        );
        // 1 kHz at 16 kHz is 750 cycles in 12 000 samples, two crossings each.
        let crossings = zero_crossings(steady);
        assert!((crossings as i64 - 1_500).abs() < 5, "{crossings}");
    }

    #[test]
    fn removes_tones_above_the_new_nyquist() {
        // 12 kHz can't exist at 16 kHz; it must be filtered, not folded to 4 kHz.
        let output = convert(48_000, 16_000, &sine(48_000, 12_000.0, 0.5), 480);
        assert!(
            rms(&output[1_000..7_000]) < 0.01,
            "rms {}",
            rms(&output[1_000..7_000])
        );
    }

    #[test]
    fn keeps_dc_level() {
        let output = convert(16_000, 48_000, &vec![0.25; 8_000], 160);
        assert!(output[2_000..20_000]
            .iter()
            .all(|s| (s - 0.25).abs() < 1e-3));
    }
}
