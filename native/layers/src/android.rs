//! Thin Android adapter. The index is shared by WebView IO threads and is
//! immutable for the lifetime of the APK process.
use crate::{stops::StopIndex, wind};
use jni::objects::{JByteArray, JClass, JDoubleArray, JFloatArray, JObject};
use jni::sys::{jboolean, jbyteArray, jdouble, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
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

// Only the finite-volume arrays and results cross JNI, keeping the scene
// rasterizer and the Java fallback on one shared physical input.
#[no_mangle]
pub extern "system" fn Java_app_sloi_map_NativeWindProjection_projectNative(
    mut env: JNIEnv,
    _: JClass,
    width: jint,
    height: jint,
    cell: jdouble,
    levels: JDoubleArray,
    speed: JFloatArray,
    mobility: JFloatArray,
    east: jdouble,
    south: jdouble,
    iterations: jint,
    owner: JObject,
    output_east: JFloatArray,
    output_south: JFloatArray,
    output_quality: JDoubleArray,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let w = usize::try_from(width).ok()?;
        let h = usize::try_from(height).ok()?;
        let level_count = env.get_array_length(&levels).ok()? as usize;
        let n = wind::valid_shape(w, h, level_count)?;
        let layers = level_count - 1;
        let iterations = usize::try_from(iterations).ok()?;
        if iterations > 128
            || env.get_array_length(&speed).ok()? as usize != n
            || env.get_array_length(&mobility).ok()? as usize != n
            || env.get_array_length(&output_east).ok()? as usize != (w + 1) * h * layers
            || env.get_array_length(&output_south).ok()? as usize != w * (h + 1) * layers
            || env.get_array_length(&output_quality).ok()? != 4
        {
            return None;
        }
        let mut layer_values = vec![0.0; level_count];
        let mut speeds = vec![0.0; n];
        let mut mobilities = vec![0.0; n];
        env.get_double_array_region(&levels, 0, &mut layer_values)
            .ok()?;
        env.get_float_array_region(&speed, 0, &mut speeds).ok()?;
        env.get_float_array_region(&mobility, 0, &mut mobilities)
            .ok()?;
        let input = wind::Input {
            width: w,
            height: h,
            cell,
            levels: &layer_values,
            speed: &speeds,
            mobility: &mobilities,
            east,
            south,
            iterations,
        };
        // Future.cancel(true) interrupts this same Java worker. Poll its
        // interrupt bit between bounded assembly/solver iterations.
        let result = wind::solve(&input, || {
            env.call_method(&owner, "isInterrupted", "()Z", &[])
                .and_then(|value| value.z())
                .unwrap_or(true)
        })?;
        env.set_float_array_region(&output_east, 0, &result.east)
            .ok()?;
        env.set_float_array_region(&output_south, 0, &result.south)
            .ok()?;
        let q = result.quality;
        env.set_double_array_region(
            &output_quality,
            0,
            &[
                q.iterations as f64,
                q.initial_rms,
                q.residual_rms,
                q.max_ground_divergence,
            ],
        )
        .ok()?;
        Some(())
    }))
    .ok()
    .flatten()
    .map(|_| JNI_TRUE)
    .unwrap_or(JNI_FALSE)
}
