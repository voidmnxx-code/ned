//! Editor state: buffer + cursor + undo/redo + cached highlighting.

use crate::buffer::{advance, clen, Buffer, Pos};
use crate::highlight::{highlight, syntax_for_ext, Span, Syntax};

struct Edit {
    pos: Pos,
    text: String,
    inserted: bool,
    before: Pos,
    after: Pos,
}

pub struct Editor {
    buf: Buffer,
    cur: Pos,
    undo: Vec<Edit>,
    redo: Vec<Edit>,
    syntax: Option<&'static Syntax>,
    version: i32,
    cache: Option<Vec<Vec<Span>>>,
}

impl Default for Editor {
    fn default() -> Self {
        Self::new()
    }
}

impl Editor {
    pub fn new() -> Self {
        Editor {
            buf: Buffer::new(),
            cur: Pos::default(),
            undo: Vec::new(),
            redo: Vec::new(),
            syntax: None,
            version: 0,
            cache: None,
        }
    }

    pub fn set_text(&mut self, text: &str, ext: &str) {
        self.buf = Buffer::from_text(text);
        self.cur = Pos::default();
        self.undo.clear();
        self.redo.clear();
        self.syntax = syntax_for_ext(ext);
        self.touch();
    }

    fn touch(&mut self) {
        self.version = self.version.wrapping_add(1);
        self.cache = None;
    }

    pub fn text(&self) -> String {
        self.buf.text()
    }
    pub fn line_count(&self) -> usize {
        self.buf.line_count()
    }
    pub fn line(&self, i: usize) -> &str {
        self.buf.line(i)
    }
    pub fn cursor(&self) -> Pos {
        self.cur
    }
    pub fn version(&self) -> i32 {
        self.version
    }

    pub fn set_cursor(&mut self, line: usize, col: usize) {
        self.cur = self.buf.clamp(Pos { line, col });
    }

    fn record(&mut self, e: Edit) {
        self.redo.clear();
        self.touch();
        if let Some(last) = self.undo.last_mut() {
            // typing: merge contiguous single-line inserts
            if last.inserted
                && e.inserted
                && last.after == e.pos
                && !last.text.contains('\n')
                && !e.text.contains('\n')
                && clen(&last.text) < 256
            {
                last.text.push_str(&e.text);
                last.after = e.after;
                return;
            }
            // backspacing: merge contiguous single-line deletes
            if !last.inserted
                && !e.inserted
                && e.before == last.after
                && e.pos.line == last.pos.line
                && !last.text.contains('\n')
                && !e.text.contains('\n')
                && advance(e.pos, &e.text) == last.pos
                && clen(&last.text) < 256
            {
                last.text.insert_str(0, &e.text);
                last.pos = e.pos;
                last.after = e.after;
                return;
            }
        }
        self.undo.push(e);
        if self.undo.len() > 20_000 {
            self.undo.drain(..5_000);
        }
    }

    pub fn insert(&mut self, text: &str) {
        let t = text.replace("\r\n", "\n").replace('\r', "\n");
        if t.is_empty() {
            return;
        }
        let before = self.cur;
        let end = self.buf.insert(before, &t);
        self.cur = end;
        self.record(Edit { pos: before, text: t, inserted: true, before, after: end });
    }

    /// Newline with auto-indent (keeps indentation, adds a level after `{`, `[`, `(` or `:` in Python).
    pub fn newline(&mut self) {
        let line = self.buf.line(self.cur.line);
        let head: String = line.chars().take(self.cur.col).collect();
        let mut indent: String = head.chars().take_while(|c| *c == ' ' || *c == '\t').collect();
        let trimmed = head.trim_end();
        let py = self.syntax.map(|s| s.line_comment == "#").unwrap_or(false);
        if trimmed.ends_with('{') || trimmed.ends_with('[') || trimmed.ends_with('(') || (py && trimmed.ends_with(':')) {
            indent.push_str("    ");
        }
        self.insert(&format!("\n{}", indent));
    }

    pub fn backspace(&mut self) {
        if self.cur == Pos::default() {
            return;
        }
        let start = if self.cur.col > 0 {
            Pos { line: self.cur.line, col: self.cur.col - 1 }
        } else {
            Pos { line: self.cur.line - 1, col: self.buf.line_len(self.cur.line - 1) }
        };
        let before = self.cur;
        let removed = self.buf.delete(start, before);
        self.cur = start;
        self.record(Edit { pos: start, text: removed, inserted: false, before, after: start });
    }

    pub fn delete_forward(&mut self) {
        let c = self.cur;
        let end = if c.col < self.buf.line_len(c.line) {
            Pos { line: c.line, col: c.col + 1 }
        } else if c.line + 1 < self.buf.line_count() {
            Pos { line: c.line + 1, col: 0 }
        } else {
            return;
        };
        let removed = self.buf.delete(c, end);
        self.record(Edit { pos: c, text: removed, inserted: false, before: c, after: c });
    }

    /// 0 left, 1 right, 2 up, 3 down, 4 home, 5 end, 6 doc start, 7 doc end.
    pub fn move_cursor(&mut self, dir: i32) {
        let c = self.cur;
        let n = self.buf.line_count();
        self.cur = match dir {
            0 if c.col > 0 => Pos { line: c.line, col: c.col - 1 },
            0 if c.line > 0 => Pos { line: c.line - 1, col: self.buf.line_len(c.line - 1) },
            1 if c.col < self.buf.line_len(c.line) => Pos { line: c.line, col: c.col + 1 },
            1 if c.line + 1 < n => Pos { line: c.line + 1, col: 0 },
            2 if c.line > 0 => self.buf.clamp(Pos { line: c.line - 1, col: c.col }),
            3 if c.line + 1 < n => self.buf.clamp(Pos { line: c.line + 1, col: c.col }),
            4 => Pos { line: c.line, col: 0 },
            5 => Pos { line: c.line, col: self.buf.line_len(c.line) },
            6 => Pos::default(),
            7 => Pos { line: n - 1, col: self.buf.line_len(n - 1) },
            _ => c,
        };
    }

    pub fn undo(&mut self) -> bool {
        let Some(e) = self.undo.pop() else { return false };
        if e.inserted {
            self.buf.delete(e.pos, advance(e.pos, &e.text));
        } else {
            self.buf.insert(e.pos, &e.text);
        }
        self.cur = self.buf.clamp(e.before);
        self.redo.push(e);
        self.touch();
        true
    }

    pub fn redo(&mut self) -> bool {
        let Some(e) = self.redo.pop() else { return false };
        if e.inserted {
            self.buf.insert(e.pos, &e.text);
        } else {
            self.buf.delete(e.pos, advance(e.pos, &e.text));
        }
        self.cur = self.buf.clamp(e.after);
        self.undo.push(e);
        self.touch();
        true
    }

    /// Flattened (start, end, kind) triples for one line.
    pub fn spans(&mut self, line: usize) -> Vec<i32> {
        let Some(syn) = self.syntax else { return Vec::new() };
        if self.cache.is_none() {
            self.cache = Some(highlight(self.buf.lines(), syn));
        }
        self.cache
            .as_ref()
            .and_then(|c| c.get(line))
            .map(|v| v.iter().flat_map(|s| [s.0 as i32, s.1 as i32, s.2 as i32]).collect())
            .unwrap_or_default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typing_coalesces_and_undoes() {
        let mut e = Editor::new();
        for c in "hello".chars() {
            e.insert(&c.to_string());
        }
        assert_eq!(e.text(), "hello");
        assert!(e.undo());
        assert_eq!(e.text(), "");
        assert!(e.redo());
        assert_eq!(e.text(), "hello");
        assert_eq!(e.cursor(), Pos { line: 0, col: 5 });
    }

    #[test]
    fn backspace_across_lines_and_undo() {
        let mut e = Editor::new();
        e.set_text("ab\ncd", "");
        e.set_cursor(1, 0);
        e.backspace();
        assert_eq!(e.text(), "abcd");
        assert_eq!(e.cursor(), Pos { line: 0, col: 2 });
        e.undo();
        assert_eq!(e.text(), "ab\ncd");
        assert_eq!(e.cursor(), Pos { line: 1, col: 0 });
    }

    #[test]
    fn backspace_run_is_one_undo_step() {
        let mut e = Editor::new();
        e.set_text("abcdef", "");
        e.set_cursor(0, 6);
        for _ in 0..3 {
            e.backspace();
        }
        assert_eq!(e.text(), "abc");
        e.undo();
        assert_eq!(e.text(), "abcdef");
        assert_eq!(e.cursor(), Pos { line: 0, col: 6 });
    }

    #[test]
    fn delete_forward_joins_lines() {
        let mut e = Editor::new();
        e.set_text("a\nb", "");
        e.set_cursor(0, 1);
        e.delete_forward();
        assert_eq!(e.text(), "ab");
        e.undo();
        assert_eq!(e.text(), "a\nb");
    }

    #[test]
    fn auto_indent() {
        let mut e = Editor::new();
        e.set_text("  fn x() {", "rs");
        e.set_cursor(0, 10);
        e.newline();
        assert_eq!(e.text(), "  fn x() {\n      ");
        assert_eq!(e.cursor(), Pos { line: 1, col: 6 });
    }

    #[test]
    fn movement_wraps_lines() {
        let mut e = Editor::new();
        e.set_text("ab\ncd", "");
        e.set_cursor(0, 2);
        e.move_cursor(1);
        assert_eq!(e.cursor(), Pos { line: 1, col: 0 });
        e.move_cursor(0);
        assert_eq!(e.cursor(), Pos { line: 0, col: 2 });
    }
}
