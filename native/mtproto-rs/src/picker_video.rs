use std::ffi::c_void;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, LazyLock};

use jni::errors::LogErrorAndDefault;
use jni::objects::{JByteBuffer, JObject};
use jni::sys::{JNIEnv, jint, jlong, jobject};
use jni::{Env, EnvUnowned};
use openh264::decoder::{Decoder, DecoderConfig, Flush};
use openh264::formats::YUVSource;
use parking_lot::Mutex;

use crate::{HashMap, HashMapExt};

static NEXT: AtomicI64 = AtomicI64::new(1);
static DECODERS: LazyLock<Mutex<HashMap<i64, Arc<Mutex<Decoder>>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

#[repr(C)]
#[derive(Default)]
struct BitmapInfo {
    width: u32,
    height: u32,
    stride: u32,
    format: i32,
    flags: u32,
}

#[link(name = "jnigraphics")]
unsafe extern "C" {
    fn AndroidBitmap_getInfo(env: *mut JNIEnv, bitmap: jobject, info: *mut BitmapInfo) -> jint;
    fn AndroidBitmap_lockPixels(env: *mut JNIEnv, bitmap: jobject, ptr: *mut *mut c_void) -> jint;
    fn AndroidBitmap_unlockPixels(env: *mut JNIEnv, bitmap: jobject) -> jint;
}

#[jni::jni_mangle("org.monogram.mtproto.PickerH264")]
pub extern "system" fn create(_env: EnvUnowned, _this: JObject) -> jlong {
    let config = DecoderConfig::new().flush_after_decode(Flush::NoFlush);
    let Ok(decoder) = Decoder::with_api_config(openh264::OpenH264API::from_source(), config) else {
        return 0;
    };
    let handle = NEXT.fetch_add(1, Ordering::Relaxed);
    DECODERS
        .lock()
        .insert(handle, Arc::new(Mutex::new(decoder)));
    handle
}

#[jni::jni_mangle("org.monogram.mtproto.PickerH264")]
pub extern "system" fn destroy(_env: EnvUnowned, _this: JObject, handle: jlong) {
    DECODERS.lock().remove(&handle);
}

#[jni::jni_mangle("org.monogram.mtproto.PickerH264")]
pub extern "system" fn decode<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    handle: jlong,
    packet: JByteBuffer<'local>,
    size: jint,
    bitmap: JObject<'local>,
) -> jint {
    env.with_env(|env| {
        Ok::<_, jni::errors::Error>(decode_packet(env, handle, &packet, size, &bitmap))
    })
    .resolve::<LogErrorAndDefault>()
}

fn decode_packet(
    env: &Env<'_>,
    handle: i64,
    packet: &JByteBuffer<'_>,
    size: i32,
    bitmap: &JObject<'_>,
) -> i32 {
    let Ok(len) = usize::try_from(size) else {
        return -1;
    };
    let Ok(capacity) = env.get_direct_buffer_capacity(packet) else {
        return -1;
    };
    if len == 0 || len > capacity || len > 4 * 1024 * 1024 {
        return -1;
    }
    let Ok(base) = env.get_direct_buffer_address(packet) else {
        return -1;
    };
    // The caller owns this direct buffer and doesn't touch it during decode.
    let bytes = unsafe { std::slice::from_raw_parts(base, len) };
    let decoder = DECODERS.lock().get(&handle).cloned();
    let Some(decoder) = decoder else { return -1 };
    let mut decoder = decoder.lock();
    match decoder.decode(bytes) {
        Ok(Some(frame)) => {
            if bitmap.is_null() || write_bitmap(env, bitmap, &frame) {
                1
            } else {
                -1
            }
        }
        Ok(None) => 0,
        Err(_) => -1,
    }
}

fn write_bitmap(env: &Env<'_>, bitmap: &JObject<'_>, frame: &impl YUVSource) -> bool {
    let (src_w, src_h) = frame.dimensions();
    let (ys, us, vs) = frame.strides();
    if !(1..=3840).contains(&src_w) || !(1..=3840).contains(&src_h) || src_w * src_h > 3840 * 2160 {
        return false;
    }
    let (y, u, v) = (frame.y(), frame.u(), frame.v());
    let chroma_width = src_w.div_ceil(2);
    let chroma_height = src_h.div_ceil(2);
    if ys < src_w
        || us < chroma_width
        || vs < chroma_width
        || ys.checked_mul(src_h).is_none_or(|len| y.len() < len)
        || us
            .checked_mul(chroma_height)
            .is_none_or(|len| u.len() < len)
        || vs
            .checked_mul(chroma_height)
            .is_none_or(|len| v.len() < len)
    {
        return false;
    }
    let mut info = BitmapInfo::default();
    let raw_env = env.get_raw();
    let raw_bitmap = bitmap.as_raw();
    const RGBA_8888: i32 = 1;
    const RGB_565: i32 = 4;
    let pixel_bytes;
    let mut ptr = std::ptr::null_mut();
    // Only the writable back buffer is passed to JNI. Check its format and walk by row stride.
    unsafe {
        if AndroidBitmap_getInfo(raw_env, raw_bitmap, &mut info) != 0 {
            return false;
        }
        pixel_bytes = match info.format {
            RGBA_8888 => 4,
            RGB_565 => 2,
            _ => return false,
        };
        if !(1..=540).contains(&info.width)
            || !(1..=540).contains(&info.height)
            || info.stride < info.width * pixel_bytes
            || AndroidBitmap_lockPixels(raw_env, raw_bitmap, &mut ptr) != 0
        {
            return false;
        }
        if ptr.is_null() {
            AndroidBitmap_unlockPixels(raw_env, raw_bitmap);
            return false;
        }
        let dst_w = info.width as usize;
        let dst_h = info.height as usize;
        let dst_stride = info.stride as usize;
        let dst = std::slice::from_raw_parts_mut(ptr.cast::<u8>(), dst_stride * dst_h);
        for row in 0..dst_h {
            let sy = row * src_h / dst_h;
            for col in 0..dst_w {
                let sx = col * src_w / dst_w;
                let luma = 298 * (i32::from(y[sy * ys + sx]) - 16).max(0);
                let cb = i32::from(u[(sy / 2) * us + sx / 2]) - 128;
                let cr = i32::from(v[(sy / 2) * vs + sx / 2]) - 128;
                let offset = row * dst_stride + col * pixel_bytes as usize;
                let r = ((luma + 409 * cr + 128) >> 8).clamp(0, 255) as u8;
                let g = ((luma - 100 * cb - 208 * cr + 128) >> 8).clamp(0, 255) as u8;
                let b = ((luma + 516 * cb + 128) >> 8).clamp(0, 255) as u8;
                if pixel_bytes == 2 {
                    let packed =
                        (u16::from(r >> 3) << 11) | (u16::from(g >> 2) << 5) | u16::from(b >> 3);
                    dst[offset..offset + 2].copy_from_slice(&packed.to_ne_bytes());
                } else {
                    dst[offset..offset + 4].copy_from_slice(&[r, g, b, 255]);
                }
            }
        }
        AndroidBitmap_unlockPixels(raw_env, raw_bitmap) == 0
    }
}
