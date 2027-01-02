use sonora_agc2::{
    adaptive_digital_gain_controller::{AdaptiveDigitalGainController, FrameInfo},
    common::{MIN_LEVEL_DBFS, SATURATION_PROTECTOR_INITIAL_HEADROOM_DB, float_s16_to_dbfs},
    limiter::Limiter,
    noise_level_estimator::NoiseLevelEstimator,
    saturation_protector::SaturationProtector,
    speech_level_estimator::{AdaptiveDigitalConfig, SpeechLevelEstimator},
};

pub struct Gain {
    voice: SpeechLevelEstimator,
    noise: NoiseLevelEstimator,
    protection: SaturationProtector,
    agc: AdaptiveDigitalGainController,
    limit: Limiter,
}

impl Gain {
    pub fn new(max_gain_db: f32) -> Self {
        // 不在刚接通的静音或不确定语音上施加预增益。
        let config = AdaptiveDigitalConfig {
            headroom_db: 6.0,
            max_gain_db,
            initial_gain_db: 0.0,
            max_gain_change_db_per_second: 6.0,
            max_output_noise_level_dbfs: -48.0,
        };
        Self {
            voice: SpeechLevelEstimator::new(&config, 12),
            noise: NoiseLevelEstimator::default(),
            protection: SaturationProtector::new(SATURATION_PROTECTOR_INITIAL_HEADROOM_DB, 12),
            agc: AdaptiveDigitalGainController::new(config, 12),
            limit: Limiter::new(160),
        }
    }
    pub fn process(&mut self, samples: &mut [i16], probability: f32) {
        for block in samples.as_chunks_mut::<160>().0 {
            let mut pcm = [0.0_f32; 160];
            for (s, &x) in pcm.iter_mut().zip(block.iter()) {
                *s = f32::from(x);
            }
            let rms = (pcm.iter().map(|x| x * x).sum::<f32>() / 160.).sqrt();
            let peak = pcm.iter().map(|s| s.abs()).fold(0.0_f32, f32::max);
            self.voice
                .update(float_s16_to_dbfs(rms).max(MIN_LEVEL_DBFS), probability);
            self.protection.analyze(
                probability,
                float_s16_to_dbfs(peak),
                self.voice.level_dbfs(),
            );
            let info = FrameInfo {
                speech_probability: probability,
                speech_level_dbfs: self.voice.level_dbfs(),
                speech_level_reliable: self.voice.is_confident(),
                noise_rms_dbfs: self.noise.analyze(&[&pcm]),
                headroom_db: self.protection.headroom_db(),
                limiter_envelope_dbfs: self.limit.last_audio_level(),
            };
            self.agc.process(&info, &mut [&mut pcm]);
            self.limit.process(&mut [&mut pcm]);
            for (dst, out) in block.iter_mut().zip(pcm) {
                *dst = out.round().clamp(-32635., 32635.) as i16;
            }
        }
    }
}
