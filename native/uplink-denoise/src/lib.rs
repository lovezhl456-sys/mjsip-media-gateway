use nnnoiseless::DenoiseState;
use std::{
    f32::consts::PI,
    panic::{catch_unwind, AssertUnwindSafe},
    ptr,
    sync::LazyLock,
};

// 6:1 polyphase, causal windowed-sinc FIR. Keep both filter tails across calls.
const RATIO: usize = 6;
const LOW_BLOCK: usize = 80;
const HIGH_BLOCK: usize = DenoiseState::FRAME_SIZE;
const TAPS: usize = 96;
const LOW_TAPS: usize = TAPS / RATIO;
static KERNEL: LazyLock<[f32; TAPS]> = LazyLock::new(|| {
    let mut taps = [0.0; TAPS];
    for (i, tap) in taps.iter_mut().enumerate() {
        let x = i as f32 - (TAPS - 1) as f32 * 0.5;
        let angle = 2.0 * PI * i as f32 / (TAPS - 1) as f32;
        let window = 0.42 - 0.5 * angle.cos() + 0.08 * (2.0 * angle).cos();
        *tap = (2.0 * PI * 3700.0 / 48000.0 * x).sin() / (PI * x) * window;
    }
    let gain: f32 = taps.iter().sum();
    taps.iter_mut().for_each(|x| *x /= gain);
    taps
});

struct Stream {
    denoise: Box<DenoiseState<'static>>,
    low: [f32; LOW_TAPS + LOW_BLOCK],
    high: [f32; TAPS + HIGH_BLOCK],
}

impl Stream {
    fn process(&mut self, pcm: &mut [u8; 320]) {
        for block in pcm.chunks_exact_mut(LOW_BLOCK * 2) {
            let mut up = [0.0; HIGH_BLOCK];
            for (i, bytes) in block.chunks_exact(2).enumerate() {
                self.low[LOW_TAPS + i] = i16::from_le_bytes([bytes[0], bytes[1]]) as f32;
                for phase in 0..RATIO {
                    let mut value = 0.0;
                    for k in 0..LOW_TAPS {
                        value += self.low[LOW_TAPS + i - k] * KERNEL[k * RATIO + phase];
                    }
                    up[i * RATIO + phase] = value * RATIO as f32;
                }
            }
            self.denoise.process_frame(&mut self.high[TAPS..], &up);
            for (i, bytes) in block.chunks_exact_mut(2).enumerate() {
                let end = TAPS + i * RATIO + RATIO - 1;
                let sample: f32 = KERNEL
                    .iter()
                    .enumerate()
                    .map(|(k, w)| w * self.high[end - k])
                    .sum();
                bytes.copy_from_slice(&(sample.round() as i16).to_le_bytes());
            }
            self.low.copy_within(LOW_BLOCK.., 0);
            self.high.copy_within(HIGH_BLOCK.., 0);
        }
    }
}

#[no_mangle]
extern "C" fn denoise_create() -> *mut Stream {
    catch_unwind(|| {
        Box::into_raw(Box::new(Stream {
            denoise: DenoiseState::new(),
            low: [0.0; LOW_TAPS + LOW_BLOCK],
            high: [0.0; TAPS + HIGH_BLOCK],
        }))
    })
    .unwrap_or(ptr::null_mut())
}

// JNI validates the frame and serializes access to the per-call handle.
#[no_mangle]
unsafe extern "C" fn denoise_process(handle: *mut Stream, pcm: *mut [u8; 320]) -> bool {
    catch_unwind(AssertUnwindSafe(|| (*handle).process(&mut *pcm))).is_ok()
}

#[no_mangle]
unsafe extern "C" fn denoise_destroy(handle: *mut Stream) {
    drop(Box::from_raw(handle));
}
