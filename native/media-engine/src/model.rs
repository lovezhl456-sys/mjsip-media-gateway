#![allow(dead_code)]
// 与本机锁定版本的 TinySilero 对接。只消费 16 kHz 单声道概率，不接管判轮或事件。
#[allow(clippy::too_many_arguments)]
mod simd {
    include!(concat!(env!("TINY_VAD_DIR"), "/simd.rs"));
}
mod utils {
    include!(concat!(env!("TINY_VAD_DIR"), "/utils.rs"));
}
#[allow(clippy::identity_op, clippy::needless_range_loop)]
mod tiny_silero {
    include!(concat!(env!("OUT_DIR"), "/tiny_silero.rs"));
}

pub struct VADOption {
    pub voice_threshold: f32,
    pub min_level_dbfs: Option<f32>,
}
pub trait VadEngine {
    fn process(&mut self, frame: &mut crate::media::AudioFrame) -> Vec<(bool, u64)>;
    fn last_probability(&self) -> Option<f32>;
}
pub struct Activity(tiny_silero::TinySilero);
impl Activity {
    pub fn new() -> anyhow::Result<Self> {
        let option = VADOption {
            voice_threshold: 0.5,
            min_level_dbfs: None,
        };
        Ok(Self(tiny_silero::TinySilero::new(option)?))
    }
    pub fn input(&mut self, samples: &[i16]) -> Option<f32> {
        self.0.process_samples(samples).last().copied()
    }
}

#[cfg(test)]
mod tests {
    use super::Activity;

    fn sample() -> Vec<i16> {
        (0..2048).map(|i| (i as i16).wrapping_mul(1267)).collect()
    }

    #[test]
    fn empty_and_short_frames_cannot_create_extra_decisions() {
        let mut vad = Activity::new().unwrap();
        assert_eq!(vad.input(&[]), None);
        assert_eq!(vad.input(&[0; 511]), None);
        let score = vad.input(&[0]).unwrap();
        assert!((0.0..=1.0).contains(&score));
        assert_eq!(vad.input(&[]), None);
    }

    #[test]
    fn stream_boundaries_and_new_calls_preserve_the_same_probabilities() {
        let audio = sample();
        let mut baseline = Activity::new().unwrap();
        let expected: Vec<_> = audio
            .chunks(512)
            .filter_map(|p| baseline.input(p))
            .collect();
        assert_eq!(expected.len(), 4);
        for step in [80, 127, 320, 512] {
            let mut call = Activity::new().unwrap();
            let actual: Vec<_> = audio.chunks(step).filter_map(|p| call.input(p)).collect();
            assert_eq!(expected, actual);
            // 新通话不能接到上一通尚未满帧的尾巴。
            assert_eq!(call.input(&[123; 511]), None);
        }
    }
}
