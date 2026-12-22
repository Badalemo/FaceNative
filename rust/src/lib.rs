pub mod auth;
pub mod engine;
pub mod loopback;
pub mod media_bridge;
#[cfg(test)]
mod shareplay_tests;
pub mod signaling;
pub mod state;

use jni::objects::{JByteArray, JClass, JObjectArray, JObject, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::engine::FaceNativeEngine;

fn init_call_tls() {
    // Both ring and AWS-LC are enabled in the QuickRelay fork, so rustls
    // cannot infer a provider. Keep the first one installed across JNI inits.
    if rustls_psk::crypto::CryptoProvider::get_default().is_none() {
        let _ = rustls_psk::crypto::aws_lc_rs::default_provider().install_default();
    }
}

#[test]
fn call_tls_survives_repeated_init() {
    init_call_tls();
    let first = rustls_psk::crypto::CryptoProvider::get_default().unwrap();
    init_call_tls();
    let config = rustls_psk::ClientConfig::builder()
        .with_root_certificates(rustls_psk::RootCertStore::empty())
        .with_no_client_auth();
    assert!(std::sync::Arc::ptr_eq(first, config.crypto_provider()));
}

fn init_logging() {
    #[cfg(target_os = "android")]
    {
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("FaceNativeCore"),
        );
    }
}

fn jstr_to_string(env: &mut JNIEnv, s: &JString) -> String {
    if s.is_null() {
        return String::new();
    }
    env.get_string(s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn jarray_to_strings(env: &mut JNIEnv, arr: &JObjectArray) -> Vec<String> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = env.get_array_length(arr).unwrap_or(0);
    let mut out = Vec::with_capacity(len as usize);
    for i in 0..len {
        if let Ok(elem) = env.get_object_array_element(arr, i) {
            let jstr = JString::from(elem);
            let s = jstr_to_string(env, &jstr);
            if !s.is_empty() {
                out.push(s);
            }
        }
    }
    out
}

fn string_to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    data_dir: JString,
    callback: JObject,
    keys: JByteArray,
) -> jboolean {
    init_logging();
    init_call_tls();
    let dir = jstr_to_string(&mut env, &data_dir);
    let Ok(jvm) = env.get_java_vm() else { return JNI_FALSE };
    let Ok(global_cb) = env.new_global_ref(callback) else { return JNI_FALSE };
    let Ok(mut state) = env.convert_byte_array(keys) else { return JNI_FALSE };
    let initialized = FaceNativeEngine::init(dir, jvm, global_cb, &state).is_ok();
    state.fill(0);
    if initialized { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeConfigureRelay(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
    code: JString,
    beeper_token: JString,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let host_s = jstr_to_string(&mut env, &host);
    let code_s = jstr_to_string(&mut env, &code);
    let token_s = {
        let raw = jstr_to_string(&mut env, &beeper_token);
        if raw.is_empty() { None } else { Some(raw) }
    };
    engine.configure_relay(host_s, code_s, token_s);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSignInApple(
    mut env: JNIEnv,
    _class: JClass,
    email: JString,
    password: JString,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let email_s = jstr_to_string(&mut env, &email);
    let password_s = jstr_to_string(&mut env, &password);
    engine.sign_in_apple(email_s, password_s);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSubmitTwoFactor(
    mut env: JNIEnv,
    _class: JClass,
    code: JString,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let code_s = jstr_to_string(&mut env, &code);
    engine.submit_two_factor(code_s);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeCheckRelay(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    let Ok(engine) = FaceNativeEngine::get() else { return JNI_FALSE };
    if engine.rt.block_on(engine.auth.check_relay()) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeRetryRenewal(
    _env: JNIEnv,
    _class: JClass,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let signaling = engine.signaling.clone();
    engine.rt.spawn(async move { signaling.retry_renewal().await });
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeRegisterIds(
    _env: JNIEnv,
    _class: JClass,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    engine.register_ids();
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeUpdateNetworkInterfaces(
    mut env: JNIEnv,
    _class: JClass,
    ips: JObjectArray,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let list = jarray_to_strings(&mut env, &ips);
    engine.update_network_interfaces(list);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeMoveCall(
    mut env: JNIEnv,
    _class: JClass,
    action: JString,
    guid: JString,
    data: JString,
) -> jstring {
    let action = jstr_to_string(&mut env, &action);
    let guid = jstr_to_string(&mut env, &guid);
    let data = jstr_to_string(&mut env, &data);
    let result = std::panic::catch_unwind(|| {
        FaceNativeEngine::get()?.move_call(&action, &guid, &data)
    }).ok().and_then(Result::ok).unwrap_or_default();
    string_to_jstring(&mut env, &result)
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeValidateTarget(
    mut env: JNIEnv,
    _class: JClass,
    target: JString,
) -> jboolean {
    let Ok(engine) = FaceNativeEngine::get() else {
        return JNI_FALSE;
    };
    let t = jstr_to_string(&mut env, &target);
    if engine.validate_target(t) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeStartCall(
    mut env: JNIEnv,
    _class: JClass,
    targets: JObjectArray,
    is_video: jboolean,
    caller: JString,
) -> jstring {
    let Ok(engine) = FaceNativeEngine::get() else {
        return string_to_jstring(&mut env, "");
    };
    let list = jarray_to_strings(&mut env, &targets);
    let caller = jstr_to_string(&mut env, &caller);
    let guid = engine.start_call(list, is_video != JNI_FALSE, caller);
    string_to_jstring(&mut env, &guid)
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeAnswerCall(
    mut env: JNIEnv,
    _class: JClass,
    guid: JString,
    is_video: jboolean,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let g = jstr_to_string(&mut env, &guid);
    engine.answer_call(g, is_video != JNI_FALSE);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeDeclineCall(
    mut env: JNIEnv,
    _class: JClass,
    guid: JString,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let g = jstr_to_string(&mut env, &guid);
    engine.decline_call(g);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeEndCall(
    mut env: JNIEnv,
    _class: JClass,
    guid: JString,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let g = jstr_to_string(&mut env, &guid);
    engine.end_call(g);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSetVideoEnabled(
    mut env: JNIEnv,
    _class: JClass,
    guid: JString,
    enabled: jboolean,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let g = jstr_to_string(&mut env, &guid);
    engine.set_video_enabled(g, enabled != JNI_FALSE);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSetScreenEnabled(
    mut env: JNIEnv,
    _class: JClass,
    guid: JString,
    enabled: jboolean,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let g = jstr_to_string(&mut env, &guid);
    engine.set_screen_enabled(g, enabled != JNI_FALSE);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeRequestRemoteKeyframe(
    _env: JNIEnv,
    _class: JClass,
    screen: jboolean,
) -> jboolean {
    let Ok(engine) = FaceNativeEngine::get() else { return JNI_FALSE };
    engine.request_remote_keyframe(screen != JNI_FALSE).into()
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSetVideoOrientation(
    _env: JNIEnv,
    _class: JClass,
    rotation_deg: jint,
    is_back: jboolean,
    is_mirrored: jboolean,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    engine.set_video_orientation(rotation_deg, is_back != JNI_FALSE, is_mirrored != JNI_FALSE);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeUpgradeToVideo(
    mut env: JNIEnv,
    _class: JClass,
    guid: JString,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let g = jstr_to_string(&mut env, &guid);
    engine.upgrade_to_video(g);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeStartLoopbackCall(
    mut env: JNIEnv,
    _class: JClass,
    is_video: jboolean,
    incoming: jboolean,
) -> jstring {
    let Ok(engine) = FaceNativeEngine::get() else {
        return string_to_jstring(&mut env, "");
    };
    let guid = engine.start_loopback_call(is_video != JNI_FALSE, incoming != JNI_FALSE);
    string_to_jstring(&mut env, &guid)
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSendVideoFrame(
    env: JNIEnv,
    _class: JClass,
    codec: jint,
    is_config: jboolean,
    data: JByteArray,
    timestamp: jint,
    width: jint,
    height: jint,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let Ok(bytes) = env.convert_byte_array(data) else { return };
    engine.send_video_frame(
        codec,
        is_config != JNI_FALSE,
        &bytes,
        timestamp as u32,
        width.max(0) as u16,
        height.max(0) as u16,
    );
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSendScreenFrame(
    env: JNIEnv,
    _class: JClass,
    codec: jint,
    is_config: jboolean,
    data: JByteArray,
    timestamp: jint,
    width: jint,
    height: jint,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let Ok(bytes) = env.convert_byte_array(data) else { return };
    engine.send_screen_frame(
        codec,
        is_config != JNI_FALSE,
        &bytes,
        timestamp as u32,
        width.max(0) as u16,
        height.max(0) as u16,
    );
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSendScreenAudioPcm(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    timestamp: jint,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let Ok(bytes) = env.convert_byte_array(data) else { return };
    engine.send_screen_audio_pcm(&bytes, timestamp as u32);
}

#[no_mangle]
pub extern "system" fn Java_com_facenative_android_core_NativeBridge_nativeSendAudioPcm(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) {
    let Ok(engine) = FaceNativeEngine::get() else { return };
    let Ok(bytes) = env.convert_byte_array(data) else { return };
    engine.send_audio_pcm(&bytes);
}
