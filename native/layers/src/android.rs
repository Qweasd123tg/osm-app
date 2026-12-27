//! Thin Android adapter. The index is shared by WebView IO threads and is
//! immutable for the lifetime of the APK process.
use crate::stops::StopIndex;
use jni::objects::{JByteArray, JClass};
use jni::sys::{jboolean, jbyteArray, jdouble, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::catch_unwind;
use std::sync::OnceLock;

static STOPS: OnceLock<StopIndex> = OnceLock::new();

#[no_mangle]
pub extern "system" fn Java_app_sloi_map_StopNameLayer_initialize(
    env: JNIEnv,
    _: JClass,
    data: JByteArray,
) -> jboolean {
    catch_unwind(|| {
        if STOPS.get().is_some() {
            return JNI_TRUE;
        }
        let Ok(bytes) = env.convert_byte_array(&data) else {
            return JNI_FALSE;
        };
        let Ok(index) = StopIndex::from_bytes(&bytes) else {
            return JNI_FALSE;
        };
        STOPS.get_or_init(|| index);
        JNI_TRUE
    })
    .unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_app_sloi_map_StopNameLayer_visible(
    env: JNIEnv,
    _: JClass,
    zoom: jdouble,
    west: jdouble,
    south: jdouble,
    east: jdouble,
    north: jdouble,
) -> jbyteArray {
    catch_unwind(|| {
        let data = STOPS.get()?.query(zoom, [west, south, east, north]);
        Some(env.byte_array_from_slice(&data).ok()?.into_raw())
    })
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}
