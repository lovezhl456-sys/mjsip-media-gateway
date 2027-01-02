mod gain;
mod model;
mod narrow;
extern crate mjsip_uplink_denoise;

use std::panic::{AssertUnwindSafe, catch_unwind};

// TinySilero 原始模块的帧接口。实际流从 process_samples 进入。
#[allow(dead_code)]
mod media {
    #[allow(clippy::upper_case_acronyms)]
    pub enum Samples {
        PCM { samples: Vec<i16> },
        Other,
    }
    pub struct AudioFrame {
        pub samples: Samples,
        pub timestamp: u64,
        pub sample_rate: u32,
    }
}
pub struct Front {
    activity: model::Activity,
    gain: gain::Gain,
    last: f32,
}

#[unsafe(no_mangle)]
pub extern "C" fn front_new(max_gain_db: i32) -> *mut Front {
    catch_unwind(|| {
        let Some(activity) = model::Activity::new().ok() else {
            return std::ptr::null_mut();
        };
        Box::into_raw(Box::new(Front {
            activity,
            gain: gain::Gain::new(max_gain_db.clamp(1, 12) as f32),
            last: 0.0,
        }))
    })
    .unwrap_or(std::ptr::null_mut())
}

/// -1 表示尚未积满 512 样本，-2 表示运行失败。
///
/// # Safety
/// state 必须是本通仍存活的 front_new 返回值。pcm 须独占且含 320 个可写样本。
/// JNI 调用方负责串行化处理和销毁，同一输入区不能与状态内存重叠。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn front_process(
    state: *mut Front,
    pcm: *mut [i16; 320],
    gain: bool,
    eligible: bool,
) -> f32 {
    catch_unwind(AssertUnwindSafe(|| {
        let ctx = unsafe { &mut *state };
        let audio = unsafe { &mut *pcm };
        let score = ctx.activity.input(if eligible { audio } else { &[0; 320] });
        if let Some(value) = score {
            ctx.last = value.clamp(0., 1.);
        }
        if !eligible {
            ctx.last = 0.;
        }
        if gain && eligible {
            ctx.gain.process(audio, ctx.last);
        }
        score.unwrap_or(-1.)
    }))
    .unwrap_or(-2.)
}

/// # Safety
/// 只可传入空指针或尚未销毁的 front_new 返回值，调用时不得再有并发读写。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn front_drop(state: *mut Front) {
    if !state.is_null() {
        drop(unsafe { Box::from_raw(state) });
    }
}
