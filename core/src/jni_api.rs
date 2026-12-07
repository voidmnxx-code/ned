//! JNI bridge: `dev.ned.app.Native`. All calls come from the Android UI thread.
//! Method names intentionally contain no underscores (JNI name mangling).

use crate::editor::Editor;
use jni::objects::{JByteArray, JClass, JIntArray, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jint, jintArray, jlong, jstring};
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

/// Outline of `text` as lines of `line<TAB>kind<TAB>name` (0-based lines).
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_outline(mut env: JNIEnv, _c: JClass, text: JString, ext: JString) -> jstring {
    let (Some(t), Some(x)) = (read(&mut env, &text), read(&mut env, &ext)) else { return null_mut() };
    let mut out = String::new();
    for s in crate::symbols::outline(&x, &t) {
        out.push_str(&format!("{}\t{}\t{}\n", s.line, s.kind, s.name));
    }
    to_jstring(&mut env, &out)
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
pub extern "system" fn Java_dev_ned_app_Native_typeChar(_e: JNIEnv, _c: JClass, h: jlong, cp: jint) {
    if let (Some(c), Some(e)) = (char::from_u32(cp as u32), ed(h)) {
        e.type_char(c);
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

// ---------------------------------------------------------------- PTY

use crate::pty::{self, Pty};
use crate::term::Term;
use std::sync::Mutex;

static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

fn set_error(msg: String) {
    if let Ok(mut e) = LAST_ERROR.lock() {
        *e = msg;
    }
}

fn pty_ref<'a>(h: jlong) -> Option<&'a Pty> {
    if h == 0 {
        None
    } else {
        // SAFETY: created by ptyOpen, freed only by ptyFree (called by the single reader thread).
        Some(unsafe { &*(h as *const Pty) })
    }
}

fn strings(env: &mut JNIEnv, arr: &JObjectArray) -> Option<Vec<String>> {
    let n = env.get_array_length(arr).ok()?;
    let mut v = Vec::with_capacity(n as usize);
    for i in 0..n {
        let o = env.get_object_array_element(arr, i).ok()?;
        let js = JString::from(o);
        let s: String = env.get_string(&js).ok()?.into();
        v.push(s);
    }
    Some(v)
}

/// argv, env ("K=V" entries), cwd ("" = inherit). Returns a handle, or 0 (see ptyError).
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyOpen(mut env: JNIEnv, _c: JClass, argv: JObjectArray, envp: JObjectArray, cwd: JString, rows: jint, cols: jint) -> jlong {
    let (Some(argv), Some(envs), Some(cwd)) = (strings(&mut env, &argv), strings(&mut env, &envp), read(&mut env, &cwd)) else {
        set_error("bad arguments".into());
        return 0;
    };
    let pairs: Vec<(String, String)> = envs
        .iter()
        .filter_map(|e| e.split_once('=').map(|(k, v)| (k.to_string(), v.to_string())))
        .collect();
    let cwd = if cwd.is_empty() { None } else { Some(cwd.as_str()) };
    match pty::spawn(&argv, &pairs, cwd, rows.clamp(1, 1000) as u16, cols.clamp(1, 1000) as u16) {
        Ok(p) => Box::into_raw(Box::new(p)) as jlong,
        Err(e) => {
            set_error(e.to_string());
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyError(mut env: JNIEnv, _c: JClass) -> jstring {
    let s = LAST_ERROR.lock().map(|e| e.clone()).unwrap_or_default();
    to_jstring(&mut env, &s)
}

/// Blocking. Returns bytes read, or -1 when the session has ended.
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyRead(env: JNIEnv, _c: JClass, h: jlong, buf: JByteArray) -> jint {
    let Some(p) = pty_ref(h) else { return -1 };
    let len = env.get_array_length(&buf).unwrap_or(0).max(0) as usize;
    if len == 0 {
        return 0;
    }
    let mut tmp = vec![0u8; len.min(65536)];
    match p.read(&mut tmp) {
        Ok(0) | Err(_) => -1,
        Ok(n) => {
            // SAFETY: u8 and i8 have the same layout.
            let signed = unsafe { std::slice::from_raw_parts(tmp.as_ptr() as *const i8, n) };
            let _ = env.set_byte_array_region(&buf, 0, signed);
            n as jint
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyWrite(env: JNIEnv, _c: JClass, h: jlong, data: JByteArray, len: jint) -> jboolean {
    let Some(p) = pty_ref(h) else { return 0 };
    let Ok(v) = env.convert_byte_array(&data) else { return 0 };
    let n = (len.max(0) as usize).min(v.len());
    p.write_all(&v[..n]).is_ok() as jboolean
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyResize(_e: JNIEnv, _c: JClass, h: jlong, rows: jint, cols: jint) {
    if let Some(p) = pty_ref(h) {
        p.resize(rows.clamp(1, 1000) as u16, cols.clamp(1, 1000) as u16);
    }
}

/// Hang up the session; the reader thread then sees EOF.
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyKill(_e: JNIEnv, _c: JClass, h: jlong) {
    if let Some(p) = pty_ref(h) {
        p.kill();
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyWait(_e: JNIEnv, _c: JClass, h: jlong) -> jint {
    pty_ref(h).map(|p| p.wait()).unwrap_or(-1)
}

/// Only the reader thread may call this, after its read returned -1.
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_ptyFree(_e: JNIEnv, _c: JClass, h: jlong) {
    if h != 0 {
        drop(unsafe { Box::from_raw(h as *mut Pty) });
    }
}

// ---------------------------------------------------------------- terminal emulator

fn term_mut<'a>(h: jlong) -> Option<&'a mut Term> {
    if h == 0 {
        None
    } else {
        Some(unsafe { &mut *(h as *mut Term) })
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termNew(_e: JNIEnv, _c: JClass, rows: jint, cols: jint) -> jlong {
    Box::into_raw(Box::new(Term::new(rows.clamp(1, 1000) as usize, cols.clamp(1, 1000) as usize))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termFree(_e: JNIEnv, _c: JClass, h: jlong) {
    if h != 0 {
        drop(unsafe { Box::from_raw(h as *mut Term) });
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termFeed(env: JNIEnv, _c: JClass, h: jlong, data: JByteArray, len: jint) {
    let (Some(t), Ok(v)) = (term_mut(h), env.convert_byte_array(&data)) else { return };
    t.feed(&v[..(len.max(0) as usize).min(v.len())]);
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termResize(_e: JNIEnv, _c: JClass, h: jlong, rows: jint, cols: jint) {
    if let Some(t) = term_mut(h) {
        t.resize(rows.clamp(1, 1000) as usize, cols.clamp(1, 1000) as usize);
    }
}

/// Fills `out` with 4 ints per cell (char, fg, bg, attrs) for the visible screen, `offset` lines scrolled back.
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termDump(env: JNIEnv, _c: JClass, h: jlong, offset: jint, out: JIntArray) {
    let Some(t) = term_mut(h) else { return };
    let want = t.rows() * t.cols() * 4;
    let have = env.get_array_length(&out).unwrap_or(0).max(0) as usize;
    let mut v = vec![0i32; want];
    t.dump(offset.max(0) as usize, &mut v);
    v.truncate(have);
    let _ = env.set_int_array_region(&out, 0, &v);
}

/// {row, col, visible, scrollbackLines, appCursor, bracketedPaste, altScreen}
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termState(env: JNIEnv, _c: JClass, h: jlong) -> jintArray {
    let v: Vec<i32> = match term_mut(h) {
        Some(t) => {
            let (r, c, vis) = t.cursor();
            vec![r as i32, c as i32, vis as i32, t.scrollback_len() as i32, t.app_cursor() as i32, t.bracketed_paste() as i32, t.alt_screen() as i32]
        }
        None => vec![0; 7],
    };
    match env.new_int_array(v.len() as jint) {
        Ok(arr) => {
            let _ = env.set_int_array_region(&arr, 0, &v);
            arr.into_raw()
        }
        Err(_) => null_mut(),
    }
}

/// Bytes the emulator wants sent back to the program (may be empty).
#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termReply(env: JNIEnv, _c: JClass, h: jlong) -> jbyteArray {
    let v = term_mut(h).map(|t| t.take_reply()).unwrap_or_default();
    env.byte_array_from_slice(&v).map(|a| a.into_raw()).unwrap_or(null_mut())
}

#[no_mangle]
pub extern "system" fn Java_dev_ned_app_Native_termTitle(mut env: JNIEnv, _c: JClass, h: jlong) -> jstring {
    let s = term_mut(h).map(|t| t.title().to_string()).unwrap_or_default();
    to_jstring(&mut env, &s)
}
