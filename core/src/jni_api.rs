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
pub extern "system" fn Java_dev_ned_app_Native_move(_e: JNIEnv, _c: JClass, h: jlong, dir: jint, extend: jboolean) {
    if let Some(e) = ed(h) {
        e.move_cursor(dir, extend != 0);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_setCursor(_e: JNIEnv, _c: JClass, h: jlong, line: jint, col: jint, extend: jboolean) {
    if let Some(e) = ed(h) {
        e.set_cursor(line.max(0) as usize, col.max(0) as usize, extend != 0);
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

/// Returns {startLine, startCol, endLine, endCol} or an empty array when nothing is selected.
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_selection(env: JNIEnv, _c: JClass, h: jlong) -> jintArray {
    let v: Vec<i32> = ed(h)
        .and_then(|e| e.selection())
        .map(|(a, b)| vec![a.line as i32, a.col as i32, b.line as i32, b.col as i32])
        .unwrap_or_default();
    match env.new_int_array(v.len() as jint) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &v);
            arr.into_raw()
        }
        Err(_) => null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_selectedText(mut env: JNIEnv, _c: JClass, h: jlong) -> jstring {
    let s = ed(h).map(|e| e.selected_text()).unwrap_or_default();
    to_jstring(&mut env, &s)
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_selectAll(_e: JNIEnv, _c: JClass, h: jlong) {
    if let Some(e) = ed(h) {
        e.select_all();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_selectWord(_e: JNIEnv, _c: JClass, h: jlong, line: jint, col: jint) {
    if let Some(e) = ed(h) {
        e.select_word_at(line.max(0) as usize, col.max(0) as usize);
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_find(mut env: JNIEnv, _c: JClass, h: jlong, q: JString, forward: jboolean, match_case: jboolean) -> jboolean {
    let Some(q) = read(&mut env, &q) else { return 0 };
    ed(h).map(|e| e.find_next(&q, forward != 0, match_case != 0)).unwrap_or(false) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_replaceCurrent(mut env: JNIEnv, _c: JClass, h: jlong, q: JString, r: JString, match_case: jboolean) -> jboolean {
    let (Some(q), Some(r)) = (read(&mut env, &q), read(&mut env, &r)) else { return 0 };
    ed(h).map(|e| e.replace_current(&q, &r, match_case != 0)).unwrap_or(false) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_replaceAll(mut env: JNIEnv, _c: JClass, h: jlong, q: JString, r: JString, match_case: jboolean) -> jint {
    let (Some(q), Some(r)) = (read(&mut env, &q), read(&mut env, &r)) else { return 0 };
    ed(h).map(|e| e.replace_all(&q, &r, match_case != 0)).unwrap_or(0) as jint
}

/// Extract a .tar.gz into `dest`. Returns "OK entries=N skipped=M errors=K" (+ first errors) or "ERR ...".
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_untar(mut env: JNIEnv, _c: JClass, archive: JString, dest: JString) -> jstring {
    let (Some(a), Some(d)) = (read(&mut env, &archive), read(&mut env, &dest)) else {
        return to_jstring(&mut env, "ERR bad arguments");
    };
    let msg = match crate::untar::untar_gz(std::path::Path::new(&a), std::path::Path::new(&d)) {
        Ok(r) => {
            let mut s = format!("OK entries={} skipped={} errors={}", r.entries, r.skipped, r.errors.len());
            for e in r.errors.iter().take(5) {
                s.push('\n');
                s.push_str(e);
            }
            s
        }
        Err(e) => format!("ERR {}", e),
    };
    to_jstring(&mut env, &msg)
}
