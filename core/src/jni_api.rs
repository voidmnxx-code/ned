//! JNI bridge: `dev.ned.app.Native`. All calls come from the Android UI thread.
//! Method names intentionally contain no underscores (JNI name mangling).

use crate::editor::Editor;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jintArray, jlong, jstring};
use jni::JNIEnv;
use std::ptr::null_mut;

fn ed<'a>(h: jlong) -> Option<&'a mut Editor> {
    if h == 0 {
        None
    } else {
        // SAFETY: handle comes from `create` and is freed only by `free`.
        Some(unsafe { &mut *(h as *mut Editor) })
    }
}

fn read(env: &mut JNIEnv, s: &JString) -> Option<String> {
    env.get_string(s).ok().map(String::from)
}

fn to_jstring(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(null_mut())
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_create(_e: JNIEnv, _c: JClass) -> jlong {
    Box::into_raw(Box::new(Editor::new())) as jlong
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_free(_e: JNIEnv, _c: JClass, h: jlong) {
    if h != 0 {
        drop(unsafe { Box::from_raw(h as *mut Editor) });
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_setText(mut env: JNIEnv, _c: JClass, h: jlong, text: JString, ext: JString) {
    let (Some(t), Some(x)) = (read(&mut env, &text), read(&mut env, &ext)) else { return };
    if let Some(e) = ed(h) {
        e.set_text(&t, &x);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_getText(mut env: JNIEnv, _c: JClass, h: jlong) -> jstring {
    match ed(h) {
        Some(e) => to_jstring(&mut env, &e.text()),
        None => null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_lineCount(_e: JNIEnv, _c: JClass, h: jlong) -> jint {
    ed(h).map(|e| e.line_count() as jint).unwrap_or(1)
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_line(mut env: JNIEnv, _c: JClass, h: jlong, i: jint) -> jstring {
    let s = ed(h).map(|e| e.line(i.max(0) as usize).to_string()).unwrap_or_default();
    to_jstring(&mut env, &s)
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_insert(mut env: JNIEnv, _c: JClass, h: jlong, s: JString) {
    if let (Some(t), Some(e)) = (read(&mut env, &s), ed(h)) {
        e.insert(&t);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_newline(_e: JNIEnv, _c: JClass, h: jlong) {
    if let Some(e) = ed(h) {
        e.newline();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_backspace(_e: JNIEnv, _c: JClass, h: jlong) {
    if let Some(e) = ed(h) {
        e.backspace();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_deleteFwd(_e: JNIEnv, _c: JClass, h: jlong) {
    if let Some(e) = ed(h) {
        e.delete_forward();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_move(_e: JNIEnv, _c: JClass, h: jlong, dir: jint) {
    if let Some(e) = ed(h) {
        e.move_cursor(dir);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_setCursor(_e: JNIEnv, _c: JClass, h: jlong, line: jint, col: jint) {
    if let Some(e) = ed(h) {
        e.set_cursor(line.max(0) as usize, col.max(0) as usize);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_cursorLine(_e: JNIEnv, _c: JClass, h: jlong) -> jint {
    ed(h).map(|e| e.cursor().line as jint).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_cursorCol(_e: JNIEnv, _c: JClass, h: jlong) -> jint {
    ed(h).map(|e| e.cursor().col as jint).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_undo(_e: JNIEnv, _c: JClass, h: jlong) -> jboolean {
    ed(h).map(|e| e.undo()).unwrap_or(false) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_redo(_e: JNIEnv, _c: JClass, h: jlong) -> jboolean {
    ed(h).map(|e| e.redo()).unwrap_or(false) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_spans(env: JNIEnv, _c: JClass, h: jlong, line: jint) -> jintArray {
    let v = ed(h).map(|e| e.spans(line.max(0) as usize)).unwrap_or_default();
    match env.new_int_array(v.len() as jint) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &v);
            arr.into_raw()
        }
        Err(_) => null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_version(_e: JNIEnv, _c: JClass, h: jlong) -> jint {
    ed(h).map(|e| e.version()).unwrap_or(0)
}
