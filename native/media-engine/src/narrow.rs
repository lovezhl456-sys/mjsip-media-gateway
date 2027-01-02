use audio_codec::{
    Decoder, Encoder,
    g722::{G722Decoder, G722Encoder},
    g729::{G729Decoder, G729Encoder},
};
use std::panic::{AssertUnwindSafe, catch_unwind};

pub struct Channels {
    encoder: Box<dyn Encoder>,
    decoder: Box<dyn Decoder>,
    samples: usize,
}

fn decoder(kind: i32) -> Box<dyn Decoder> {
    let mut d: Box<dyn Decoder> = if kind == 9 {
        Box::new(G722Decoder::new())
    } else {
        Box::new(G729Decoder::new())
    };
    d.enable_concealment();
    d
}

#[unsafe(no_mangle)]
pub extern "C" fn speech_codec_new(kind: i32) -> *mut Channels {
    catch_unwind(|| {
        let encoder: Box<dyn Encoder> = match kind {
            9 => Box::new(G722Encoder::new()),
            18 => Box::new(G729Encoder::new()),
            _ => return std::ptr::null_mut(),
        };
        Box::into_raw(Box::new(Channels {
            encoder,
            decoder: decoder(kind),
            samples: if kind == 9 { 320 } else { 160 },
        }))
    })
    .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn speech_codec_reset(ctx: *mut Channels, encoding: bool) -> bool {
    catch_unwind(AssertUnwindSafe(|| {
        let c = unsafe { &mut *ctx };
        if encoding {
            c.encoder = if c.samples == 320 {
                Box::new(G722Encoder::new())
            } else {
                Box::new(G729Encoder::new())
            };
        } else {
            c.decoder = decoder(if c.samples == 320 { 9 } else { 18 });
        }
    }))
    .is_ok()
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn speech_encode(ctx: *mut Channels, pcm: *const i16, buf: *mut u8) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let c = unsafe { &mut *ctx };
        let samples = unsafe { std::slice::from_raw_parts(pcm, c.samples) };
        let out = unsafe { std::slice::from_raw_parts_mut(buf, 160) };
        c.encoder.encode_into(samples, out).unwrap_or(0) as i32
    }))
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn speech_decode(
    ctx: *mut Channels,
    data: *const u8,
    len: i32,
    pcm: *mut i16,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let c = unsafe { &mut *ctx };
        let samples = unsafe { std::slice::from_raw_parts_mut(pcm, c.samples) };
        if len == 0 {
            c.decoder.conceal_into(c.samples, samples).unwrap_or(0) as i32
        } else {
            let input = unsafe { std::slice::from_raw_parts(data, len as usize) };
            c.decoder.decode_into(input, samples).unwrap_or(0) as i32
        }
    }))
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn speech_codec_drop(ctx: *mut Channels) {
    if !ctx.is_null() {
        drop(unsafe { Box::from_raw(ctx) });
    }
}
