//! The only bridge to Kotlin: start once, then `call(json)`.
use crate::{Core, Options};
use jni::{JNIEnv, objects::{GlobalRef, JClass, JObject, JString}, sys::jstring};
use std::{panic::{AssertUnwindSafe, catch_unwind}, sync::{Mutex, OnceLock}};

static CORE: OnceLock<Core> = OnceLock::new();
static STARTING: Mutex<Option<GlobalRef>> = Mutex::new(None);

fn text(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s).map(Into::into).map_err(|e| e.to_string())
}
fn give(env: &JNIEnv, s: String) -> jstring {
    env.new_string(s).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// Returns an empty string when running, otherwise the reason it could not start.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_wrap_link_Core_start(mut env: JNIEnv, _: JClass, ctx: JObject, dir: JString, downloads: JString, name: JString) -> jstring {
    let mut go = || -> Result<(), String> {
        let mut guard = STARTING.lock().unwrap_or_else(|e| e.into_inner());
        if CORE.get().is_some() {
            return Ok(());
        }
        if guard.is_none() {
            let vm = env.get_java_vm().map_err(|e| e.to_string())?;
            let g = env.new_global_ref(&ctx).map_err(|e| e.to_string())?;
            // SAFETY: the VM lives as long as the process and the global ref is kept in STARTING forever.
            unsafe { iroh::dns::install_android_jni_context(vm.get_java_vm_pointer() as *mut _, g.as_obj().as_raw() as *mut _) };
            *guard = Some(g);
        }
        let o = Options { data_dir: text(&mut env, &dir)?.into(), downloads: text(&mut env, &downloads)?.into(), name: text(&mut env, &name)?, internet: true };
        let _ = CORE.set(Core::start(o)?);
        Ok(())
    };
    let r = catch_unwind(AssertUnwindSafe(&mut go)).unwrap_or_else(|_| Err("the engine crashed while starting".into()));
    give(&env, r.err().unwrap_or_default())
}

/// Whether the laptop waits for a camera picture right now.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_wrap_link_Core_wanted(_: JNIEnv, _: JClass) -> jni::sys::jboolean {
    CORE.get().is_some_and(|c| catch_unwind(AssertUnwindSafe(|| c.wanted())).unwrap_or(false)) as jni::sys::jboolean
}
/// One camera picture for the laptop: how far it has to be turned clockwise, then the JPEG.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_wrap_link_Core_show(env: JNIEnv, _: JClass, turn: jni::sys::jint, jpeg: jni::objects::JByteArray) {
    if let (Some(c), Ok(b)) = (CORE.get(), env.convert_byte_array(&jpeg)) { let _ = catch_unwind(AssertUnwindSafe(|| c.show(serde_json::json!({"turn": turn}), b))); }
}

/// `{json}` as UTF-8, a zero byte, then the JPEG. Only the text when there is no new picture.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_wrap_link_Core_screen(mut env: JNIEnv, _: JClass, msg: JString) -> jni::sys::jbyteArray {
    let r = match (CORE.get(), text(&mut env, &msg)) {
        (Some(c), Ok(m)) => catch_unwind(AssertUnwindSafe(|| { let m: serde_json::Value = serde_json::from_str(&m).unwrap_or_default(); if m["thumb"].is_string() { c.thumb(&m) } else { c.screen(&m) } })).unwrap_or_else(|_| Err("internal error".into())),
        _ => Err("not started".into()),
    };
    let (v, jpeg) = r.unwrap_or_else(|e| (serde_json::json!({"err": e}), vec![]));
    let mut out = v.to_string().into_bytes();
    out.push(0);
    out.extend(jpeg);
    env.byte_array_from_slice(&out).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_wrap_link_Core_call(mut env: JNIEnv, _: JClass, msg: JString) -> jstring {
    let out = match (CORE.get(), text(&mut env, &msg)) {
        (Some(c), Ok(m)) => catch_unwind(AssertUnwindSafe(|| c.call(&m))).unwrap_or_else(|_| r#"{"err":"internal error"}"#.into()),
        _ => r#"{"err":"not started"}"#.into(),
    };
    give(&env, out)
}
