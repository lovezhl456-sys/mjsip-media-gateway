use nnnoiseless::DenoiseState;
use std::{
    f32::consts::PI,
    panic::{catch_unwind, AssertUnwindSafe},
    ptr,
    sync::LazyLock,
};

// 8 kHz 和 16 kHz 分别按 6:1、3:1 进入同一个 48 kHz 降噪器。每路独享滤波历史。
const HIGH_BLOCK: usize = DenoiseState::FRAME_SIZE;
const TAPS: usize = 96;
const MAX_INPUT: usize = (TAPS + HIGH_BLOCK) / 3;
static NARROW: LazyLock<[f32; TAPS]> = LazyLock::new(|| kernel(3700.0));
static WIDE: LazyLock<[f32; TAPS]> = LazyLock::new(|| kernel(7450.0));

fn kernel(cutoff: f32) -> [f32; TAPS] {
    let mut taps = [0.0; TAPS];
    for (i, tap) in taps.iter_mut().enumerate() {
        let x = i as f32 - (TAPS - 1) as f32 * 0.5;
        let angle = 2.0 * PI * i as f32 / (TAPS - 1) as f32;
        let window = 0.42 - 0.5 * angle.cos() + 0.08 * (2.0 * angle).cos();
        *tap = (2.0 * PI * cutoff / 48000.0 * x).sin() / (PI * x) * window;
    }
    let gain: f32 = taps.iter().sum();
    taps.iter_mut().for_each(|x| *x /= gain);
    taps
}

struct Stream {
    denoise: Box<DenoiseState<'static>>,
    low: [f32; MAX_INPUT],
    high: [f32; TAPS + HIGH_BLOCK],
}

impl Stream {
    fn process<const RATIO: usize>(&mut self, pcm: &mut [u8], taps: &[f32; TAPS]) {
        let low_taps = TAPS / RATIO;
        let block_len = HIGH_BLOCK / RATIO;
        for block in pcm.chunks_exact_mut(block_len * 2) {
            let mut up = [0.0; HIGH_BLOCK];
            for (i, bytes) in block.as_chunks::<2>().0.iter().enumerate() {
                self.low[low_taps + i] = i16::from_le_bytes([bytes[0], bytes[1]]) as f32;
                for phase in 0..RATIO {
                    let mut value = 0.0;
                    for k in 0..low_taps {
                        value += self.low[low_taps + i - k] * taps[k * RATIO + phase];
                    }
                    up[i * RATIO + phase] = value * RATIO as f32;
                }
            }
            self.denoise.process_frame(&mut self.high[TAPS..], &up);
            for (i, bytes) in block.as_chunks_mut::<2>().0.iter_mut().enumerate() {
                let end = TAPS + i * RATIO + RATIO - 1;
                let sample: f32 = taps
                    .iter()
                    .enumerate()
                    .map(|(k, w)| w * self.high[end - k])
                    .sum();
                bytes.copy_from_slice(&(sample.round() as i16).to_le_bytes());
            }
            self.low.copy_within(block_len..block_len + low_taps, 0);
            self.high.copy_within(HIGH_BLOCK.., 0);
        }
    }
}

#[no_mangle]
extern "C" fn denoise_create() -> *mut Stream {
    catch_unwind(|| {
        Box::into_raw(Box::new(Stream {
            denoise: DenoiseState::new(),
            low: [0.0; MAX_INPUT],
            high: [0.0; TAPS + HIGH_BLOCK],
        }))
    })
    .unwrap_or(ptr::null_mut())
}

// JNI validates the frame and serializes access to the per-call handle.
#[no_mangle]
unsafe extern "C" fn denoise_process(handle: *mut Stream, pcm: *mut [u8; 320]) -> bool {
    catch_unwind(AssertUnwindSafe(|| {
        (*handle).process::<6>(&mut *pcm, &NARROW)
    }))
    .is_ok()
}

#[no_mangle]
unsafe extern "C" fn denoise_wide(handle: *mut Stream, pcm: *mut [u8; 640]) -> bool {
    catch_unwind(AssertUnwindSafe(|| {
        (*handle).process::<3>(&mut *pcm, &WIDE)
    }))
    .is_ok()
}

#[no_mangle]
unsafe extern "C" fn denoise_destroy(handle: *mut Stream) {
    drop(Box::from_raw(handle));
}

#[cfg(test)]
mod tests {
    use super::*;

    fn response(taps: &[f32; TAPS], hz: f32) -> f32 {
        let mut re = 0.;
        let mut im = 0.;
        for (i, value) in taps.iter().enumerate() {
            let phase = 2. * PI * hz * (i as f32) / 48000.;
            re += value * phase.cos();
            im += value * phase.sin();
        }
        re.hypot(im)
    }

    #[test]
    fn filters_keep_wideband_and_limit_images() {
        for taps in [&*NARROW, &*WIDE] {
            assert!((response(taps, 0.) - 1.).abs() < 0.0001);
            assert!((response(taps, 2000.) - 1.).abs() < 0.002);
        }
        assert!(response(&NARROW, 5100.) < 0.002);
        assert!(response(&WIDE, 5100.) > 0.995);
        assert!(response(&WIDE, 9000.) < 0.002);
    }

    #[test]
    fn separate_calls_match_across_block_boundaries_at_both_rates() {
        let new_stream = || Stream {
            denoise: DenoiseState::new(),
            low: [0.; MAX_INPUT],
            high: [0.; TAPS + HIGH_BLOCK],
        };
        for wide in [false, true] {
            let (mut one, mut split) = (new_stream(), new_stream());
            let mut a = [0u8; 1280];
            for (i, sample) in a.as_chunks_mut::<2>().0.iter_mut().enumerate() {
                sample.copy_from_slice(&((i as i16).wrapping_mul(2197)).to_le_bytes());
            }
            let mut b = a;
            if wide {
                one.process::<3>(&mut a, &WIDE);
                for frame in b.as_chunks_mut::<640>().0 {
                    split.process::<3>(frame, &WIDE);
                }
            } else {
                one.process::<6>(&mut a, &NARROW);
                for frame in b.as_chunks_mut::<320>().0 {
                    split.process::<6>(frame, &NARROW);
                }
            }
            assert!(a.iter().any(|x| *x != 0));
            assert_eq!(a, b);
        }
    }
}
