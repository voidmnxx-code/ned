//! Editor state: buffer + cursor + selection + undo/redo + search + cached highlighting.

use crate::buffer::{advance, clen, Buffer, Pos};
use crate::highlight::{highlight, syntax_for_ext, Span, Syntax};

struct Edit {
    pos: Pos,
    text: String,
    inserted: bool,
    before: Pos,
    after: Pos,
    /// Undone/redone together with the previous edit (typing over a selection).
    chain: bool,
}

pub struct Editor {
    buf: Buffer,
    cur: Pos,
    anchor: Option<Pos>,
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

fn is_word(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

fn fold(c: char, match_case: bool) -> char {
    if match_case { c } else { c.to_lowercase().next().unwrap_or(c) }
}

fn chars_of(s: &str, match_case: bool) -> Vec<char> {
    s.chars().map(|c| fold(c, match_case)).collect()
}

/// First match starting at or after `start`.
fn find_in(line: &[char], q: &[char], start: usize) -> Option<usize> {
    if q.is_empty() || line.len() < q.len() {
        return None;
    }
    (start..=line.len() - q.len()).find(|&i| line[i..i + q.len()] == *q)
}

/// Last match that ends at or before `end`.
fn rfind_in(line: &[char], q: &[char], end: usize) -> Option<usize> {
    let end = end.min(line.len());
    if q.is_empty() || end < q.len() {
        return None;
    }
    (0..=end - q.len()).rev().find(|&i| line[i..i + q.len()] == *q)
}

impl Editor {
    pub fn new() -> Self {
        Editor {
            buf: Buffer::new(),
            cur: Pos::default(),
            anchor: None,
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
        self.anchor = None;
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

    // ---- selection ----

    /// Ordered selection range, if any.
    pub fn selection(&self) -> Option<(Pos, Pos)> {
        let a = self.anchor?;
        if a == self.cur {
            None
        } else if a < self.cur {
            Some((a, self.cur))
        } else {
            Some((self.cur, a))
        }
    }

    pub fn selected_text(&self) -> String {
        self.selection().map(|(a, b)| self.buf.slice(a, b)).unwrap_or_default()
    }

    pub fn select_all(&mut self) {
        let n = self.buf.line_count();
        self.anchor = Some(Pos::default());
        self.cur = Pos { line: n - 1, col: self.buf.line_len(n - 1) };
    }

    pub fn select_word_at(&mut self, line: usize, col: usize) {
        let p = self.buf.clamp(Pos { line, col });
        let ch: Vec<char> = self.buf.line(p.line).chars().collect();
        let mut s = p.col.min(ch.len());
        let mut e = s;
        if s < ch.len() && is_word(ch[s]) || (s > 0 && is_word(ch[s - 1])) {
            while s > 0 && is_word(ch[s - 1]) {
                s -= 1;
            }
            while e < ch.len() && is_word(ch[e]) {
                e += 1;
            }
        } else if s < ch.len() {
            e = s + 1; // a single symbol
        } else if s > 0 {
            s -= 1; // end of line: pick the last char
        }
        self.anchor = Some(Pos { line: p.line, col: s });
        self.cur = Pos { line: p.line, col: e };
    }

    /// Deletes the selection (recorded as an edit). Returns true if there was one.
    fn delete_selection(&mut self) -> bool {
        let Some((s, e)) = self.selection() else {
            self.anchor = None;
            return false;
        };
        let before = self.cur;
        let removed = self.buf.delete(s, e);
        self.cur = s;
        self.anchor = None;
        self.record(Edit { pos: s, text: removed, inserted: false, before, after: s, chain: false });
        true
    }

    pub fn set_cursor(&mut self, line: usize, col: usize, extend: bool) {
        if extend {
            if self.anchor.is_none() {
                self.anchor = Some(self.cur);
            }
        } else {
            self.anchor = None;
        }
        self.cur = self.buf.clamp(Pos { line, col });
    }

    // ---- editing ----

    fn record(&mut self, e: Edit) {
        self.redo.clear();
        self.touch();
        if let Some(last) = self.undo.last_mut() {
            // typing: merge contiguous single-line inserts
            if last.inserted
                && e.inserted
                && !e.chain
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

    fn insert_inner(&mut self, text: &str, chain: bool) {
        let t = text.replace("\r\n", "\n").replace('\r', "\n");
        if t.is_empty() {
            return;
        }
        let before = self.cur;
        let end = self.buf.insert(before, &t);
        self.cur = end;
        self.record(Edit { pos: before, text: t, inserted: true, before, after: end, chain });
    }

    /// Insert at the cursor, replacing the selection if there is one.
    pub fn insert(&mut self, text: &str) {
        let had = self.delete_selection();
        self.insert_inner(text, had);
    }

    fn char_at(&self, p: Pos) -> Option<char> {
        self.buf.line(p.line).chars().nth(p.col)
    }

    fn before_cursor(&self) -> Option<char> {
        if self.cur.col == 0 {
            None
        } else {
            self.char_at(Pos { line: self.cur.line, col: self.cur.col - 1 })
        }
    }

    /// One typed character with bracket/quote pairing: wraps a selection, types over an existing closer
    /// and inserts `()`/`[]`/`{}`/quotes together with the cursor between them.
    pub fn type_char(&mut self, ch: char) {
        let close = match ch {
            '(' => Some(')'),
            '[' => Some(']'),
            '{' => Some('}'),
            '"' | '`' | '\'' => Some(ch),
            _ => None,
        };
        // wrap the selection
        if let (Some(c), Some((s, e))) = (close, self.selection()) {
            let inner = self.buf.slice(s, e);
            if !inner.contains('\n') {
                self.delete_selection();
                let text = format!("{}{}{}", ch, inner, c);
                self.insert_inner(&text, true);
                let a = Pos { line: s.line, col: s.col + 1 };
                self.anchor = Some(a);
                self.cur = Pos { line: s.line, col: s.col + 1 + inner.chars().count() };
                return;
            }
        }
        let next = self.char_at(self.cur);
        // type over a closer that is already there
        if matches!(ch, ')' | ']' | '}' | '"' | '`' | '\'') && next == Some(ch) && self.selection().is_none() {
            self.cur.col += 1;
            return;
        }
        if let Some(c) = close {
            let quote = ch == c;
            let prev = self.before_cursor();
            let word_before = prev.map(|p| p.is_alphanumeric() || p == '_').unwrap_or(false);
            let open_before = quote && prev.map(|p| matches!(p, '<' | '&' | '\\')).unwrap_or(false);
            let next_ok = next.map(|n| n.is_whitespace() || matches!(n, ')' | ']' | '}' | ',' | ';' | '>')).unwrap_or(true);
            if next_ok && !(quote && (word_before || open_before)) && self.selection().is_none() {
                let before = self.cur;
                let text = format!("{}{}", ch, c);
                let end = self.buf.insert(before, &text);
                self.cur = Pos { line: before.line, col: before.col + 1 };
                self.record(Edit { pos: before, text, inserted: true, before, after: end, chain: false });
                return;
            }
        }
        self.insert(&ch.to_string());
    }

    /// Newline with auto-indent (keeps indentation, adds a level after `{`, `[`, `(` or `:` in Python).
    pub fn newline(&mut self) {
        let had = self.delete_selection();
        let line = self.buf.line(self.cur.line);
        let head: String = line.chars().take(self.cur.col).collect();
        let mut indent: String = head.chars().take_while(|c| *c == ' ' || *c == '\t').collect();
        let trimmed = head.trim_end();
        let py = self.syntax.map(|s| s.line_comment == "#").unwrap_or(false);
        if trimmed.ends_with('{') || trimmed.ends_with('[') || trimmed.ends_with('(') || (py && trimmed.ends_with(':')) {
            indent.push_str("    ");
        }
        let between = self.before_cursor().map(|o| matches!(o, '{' | '[' | '(')).unwrap_or(false)
            && matches!((self.before_cursor(), self.char_at(self.cur)), (Some('{'), Some('}')) | (Some('['), Some(']')) | (Some('('), Some(')')));
        if between {
            let base: String = indent.chars().take(indent.chars().count().saturating_sub(4)).collect();
            self.insert_inner(&format!("\n{}\n{}", indent, base), had);
            self.cur = Pos { line: self.cur.line - 1, col: indent.chars().count() };
            return;
        }
        self.insert_inner(&format!("\n{}", indent), had);
    }

    pub fn backspace(&mut self) {
        if self.delete_selection() || self.cur == Pos::default() {
            return;
        }
        if let (Some(o), Some(c)) = (self.before_cursor(), self.char_at(self.cur)) {
            if matches!((o, c), ('(', ')') | ('[', ']') | ('{', '}') | ('"', '"') | ('`', '`') | ('\'', '\'')) {
                let start = Pos { line: self.cur.line, col: self.cur.col - 1 };
                let end = Pos { line: self.cur.line, col: self.cur.col + 1 };
                let before = self.cur;
                let removed = self.buf.delete(start, end);
                self.cur = start;
                self.record(Edit { pos: start, text: removed, inserted: false, before, after: start, chain: false });
                return;
            }
        }
        let start = if self.cur.col > 0 {
            Pos { line: self.cur.line, col: self.cur.col - 1 }
        } else {
            Pos { line: self.cur.line - 1, col: self.buf.line_len(self.cur.line - 1) }
        };
        let before = self.cur;
        let removed = self.buf.delete(start, before);
        self.cur = start;
        self.record(Edit { pos: start, text: removed, inserted: false, before, after: start, chain: false });
    }

    pub fn delete_forward(&mut self) {
        if self.delete_selection() {
            return;
        }
        let c = self.cur;
        let end = if c.col < self.buf.line_len(c.line) {
            Pos { line: c.line, col: c.col + 1 }
        } else if c.line + 1 < self.buf.line_count() {
            Pos { line: c.line + 1, col: 0 }
        } else {
            return;
        };
        let removed = self.buf.delete(c, end);
        self.record(Edit { pos: c, text: removed, inserted: false, before: c, after: c, chain: false });
    }

    /// 0 left, 1 right, 2 up, 3 down, 4 home, 5 end, 6 doc start, 7 doc end.
    pub fn move_cursor(&mut self, dir: i32, extend: bool) {
        let c = self.cur;
        let n = self.buf.line_count();
        let next = match dir {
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
        self.set_cursor(next.line, next.col, extend);
    }

    fn apply(&mut self, e: &Edit, forward: bool) {
        if e.inserted == forward {
            self.buf.insert(e.pos, &e.text);
        } else {
            self.buf.delete(e.pos, advance(e.pos, &e.text));
        }
    }

    pub fn undo(&mut self) -> bool {
        let Some(mut e) = self.undo.pop() else { return false };
        self.anchor = None;
        loop {
            self.apply(&e, false);
            self.cur = self.buf.clamp(e.before);
            let chain = e.chain;
            self.redo.push(e);
            if !chain {
                break;
            }
            match self.undo.pop() {
                Some(p) => e = p,
                None => break,
            }
        }
        self.touch();
        true
    }

    pub fn redo(&mut self) -> bool {
        let Some(mut e) = self.redo.pop() else { return false };
        self.anchor = None;
        loop {
            self.apply(&e, true);
            self.cur = self.buf.clamp(e.after);
            self.undo.push(e);
            if !self.redo.last().map(|n| n.chain).unwrap_or(false) {
                break;
            }
            match self.redo.pop() {
                Some(n) => e = n,
                None => break,
            }
        }
        self.touch();
        true
    }

    // ---- search ----

    /// Select the next/previous match of `q` relative to the selection/cursor, wrapping around.
    pub fn find_next(&mut self, q: &str, forward: bool, match_case: bool) -> bool {
        if q.is_empty() || q.contains('\n') {
            return false;
        }
        let qc = chars_of(q, match_case);
        let n = self.buf.line_count();
        let (from_start, from_end) = match self.selection() {
            Some((s, e)) => (s, e),
            None => (self.cur, self.cur),
        };
        for k in 0..=n {
            let (li, hit) = if forward {
                let li = (from_end.line + k) % n;
                let line = chars_of(self.buf.line(li), match_case);
                let start = if k == 0 { from_end.col } else { 0 };
                (li, find_in(&line, &qc, start))
            } else {
                let li = (from_start.line + n - (k % n)) % n;
                let line = chars_of(self.buf.line(li), match_case);
                let end = if k == 0 { from_start.col } else { line.len() };
                (li, rfind_in(&line, &qc, end))
            };
            if let Some(col) = hit {
                self.anchor = Some(Pos { line: li, col });
                self.cur = Pos { line: li, col: col + qc.len() };
                return true;
            }
        }
        false
    }

    /// If the selection is a match of `q`, replace it with `r`, then select the next match.
    pub fn replace_current(&mut self, q: &str, r: &str, match_case: bool) -> bool {
        let sel = self.selected_text();
        let same = !q.is_empty() && chars_of(&sel, match_case) == chars_of(q, match_case);
        if !same {
            self.find_next(q, true, match_case);
            return false;
        }
        self.insert(r);
        self.find_next(q, true, match_case);
        true
    }

    /// Replace every match; one undo step. Returns the number of replacements.
    pub fn replace_all(&mut self, q: &str, r: &str, match_case: bool) -> usize {
        if q.is_empty() || q.contains('\n') {
            return 0;
        }
        let qc = chars_of(q, match_case);
        let mut count = 0;
        let mut out: Vec<String> = Vec::with_capacity(self.buf.line_count());
        for l in self.buf.lines() {
            let orig: Vec<char> = l.chars().collect();
            let folded = chars_of(l, match_case);
            let mut res = String::new();
            let mut i = 0;
            while i < orig.len() {
                if let Some(j) = find_in(&folded, &qc, i) {
                    res.extend(&orig[i..j]);
                    res.push_str(r);
                    i = j + qc.len();
                    count += 1;
                } else {
                    res.extend(&orig[i..]);
                    break;
                }
            }
            out.push(res);
        }
        if count == 0 {
            return 0;
        }
        let keep = self.cur;
        self.select_all();
        self.insert(&out.join("\n"));
        self.anchor = None;
        self.cur = self.buf.clamp(keep);
        count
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

    fn p(line: usize, col: usize) -> Pos {
        Pos { line, col }
    }

    fn ed(text: &str) -> Editor {
        let mut e = Editor::new();
        e.set_text(text, "");
        e
    }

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
        assert_eq!(e.cursor(), p(0, 5));
    }

    #[test]
    fn backspace_across_lines_and_undo() {
        let mut e = ed("ab\ncd");
        e.set_cursor(1, 0, false);
        e.backspace();
        assert_eq!(e.text(), "abcd");
        assert_eq!(e.cursor(), p(0, 2));
        e.undo();
        assert_eq!(e.text(), "ab\ncd");
        assert_eq!(e.cursor(), p(1, 0));
    }

    #[test]
    fn backspace_run_is_one_undo_step() {
        let mut e = ed("abcdef");
        e.set_cursor(0, 6, false);
        for _ in 0..3 {
            e.backspace();
        }
        assert_eq!(e.text(), "abc");
        e.undo();
        assert_eq!(e.text(), "abcdef");
        assert_eq!(e.cursor(), p(0, 6));
    }

    #[test]
    fn delete_forward_joins_lines() {
        let mut e = ed("a\nb");
        e.set_cursor(0, 1, false);
        e.delete_forward();
        assert_eq!(e.text(), "ab");
        e.undo();
        assert_eq!(e.text(), "a\nb");
    }

    #[test]
    fn auto_indent() {
        let mut e = Editor::new();
        e.set_text("  fn x() {", "rs");
        e.set_cursor(0, 10, false);
        e.newline();
        assert_eq!(e.text(), "  fn x() {\n      ");
        assert_eq!(e.cursor(), p(1, 6));
    }

    #[test]
    fn movement_wraps_lines() {
        let mut e = ed("ab\ncd");
        e.set_cursor(0, 2, false);
        e.move_cursor(1, false);
        assert_eq!(e.cursor(), p(1, 0));
        e.move_cursor(0, false);
        assert_eq!(e.cursor(), p(0, 2));
    }

    #[test]
    fn shift_move_extends_selection() {
        let mut e = ed("hello world");
        e.set_cursor(0, 0, false);
        for _ in 0..5 {
            e.move_cursor(1, true);
        }
        assert_eq!(e.selected_text(), "hello");
        e.move_cursor(1, false);
        assert!(e.selection().is_none());
    }

    #[test]
    fn typing_over_selection_is_one_undo_step() {
        let mut e = ed("hello world");
        e.select_word_at(0, 7);
        assert_eq!(e.selected_text(), "world");
        e.insert("X");
        assert_eq!(e.text(), "hello X");
        e.undo();
        assert_eq!(e.text(), "hello world");
        e.redo();
        assert_eq!(e.text(), "hello X");
        e.undo();
        e.undo();
        assert_eq!(e.text(), "hello world");
    }

    #[test]
    fn backspace_deletes_selection_and_multiline_select_all() {
        let mut e = ed("a\nb\nc");
        e.select_all();
        assert_eq!(e.selected_text(), "a\nb\nc");
        e.backspace();
        assert_eq!(e.text(), "");
        e.undo();
        assert_eq!(e.text(), "a\nb\nc");
    }

    #[test]
    fn find_forward_backward_wrap() {
        let mut e = ed("foo bar\nBAR foo\nbar");
        assert!(e.find_next("bar", true, false));
        assert_eq!(e.selection(), Some((p(0, 4), p(0, 7))));
        assert!(e.find_next("bar", true, false));
        assert_eq!(e.selection(), Some((p(1, 0), p(1, 3))));
        assert!(e.find_next("bar", true, false));
        assert_eq!(e.selection(), Some((p(2, 0), p(2, 3))));
        assert!(e.find_next("bar", true, false)); // wraps
        assert_eq!(e.selection(), Some((p(0, 4), p(0, 7))));
        assert!(e.find_next("bar", false, false)); // backwards wraps to the last
        assert_eq!(e.selection(), Some((p(2, 0), p(2, 3))));
        assert!(e.find_next("bar", false, false));
        assert_eq!(e.selection(), Some((p(1, 0), p(1, 3))));
        assert!(!e.find_next("zzz", true, false));
    }

    #[test]
    fn match_case_respected() {
        let mut e = ed("foo FOO");
        assert!(e.find_next("FOO", true, true));
        assert_eq!(e.selection(), Some((p(0, 4), p(0, 7))));
        assert!(!ed("foo").find_next("FOO", true, true));
    }

    #[test]
    fn replace_current_and_all() {
        let mut e = ed("a b a b a");
        assert!(!e.replace_current("a", "X", true)); // selects first match, no replacement yet
        assert!(e.replace_current("a", "X", true));
        assert_eq!(e.text(), "X b a b a");
        assert_eq!(e.replace_all("a", "yy", true), 2);
        assert_eq!(e.text(), "X b yy b yy");
        e.undo();
        assert_eq!(e.text(), "X b a b a");
    }

    #[test]
    fn auto_pairs() {
        let mut e = Editor::new();
        e.type_char('(');
        assert_eq!(e.text(), "()");
        assert_eq!(e.cursor(), p(0, 1));
        e.type_char('a');
        e.type_char(')');
        assert_eq!(e.text(), "(a)");
        assert_eq!(e.cursor(), p(0, 3));
        // backspace removes an empty pair
        let mut e = Editor::new();
        e.type_char('[');
        e.backspace();
        assert_eq!(e.text(), "");
        // undo takes the pair back as one step
        let mut e = Editor::new();
        e.type_char('{');
        e.type_char('x');
        e.undo();
        assert_eq!(e.text(), "{}");
        e.undo();
        assert_eq!(e.text(), "");
    }

    #[test]
    fn auto_pairs_quotes_and_selection() {
        let mut e = Editor::new();
        for c in "don".chars() {
            e.type_char(c);
        }
        e.type_char('\'');
        assert_eq!(e.text(), "don'");           // apostrophe after a word is not paired
        let mut e = ed("abc");
        e.set_cursor(0, 0, false);
        e.set_cursor(0, 3, true);
        e.type_char('"');
        assert_eq!(e.text(), "\"abc\"");
        assert_eq!(e.selected_text(), "abc");
        let mut e = ed("x)");
        e.set_cursor(0, 1, false);
        e.type_char(')');
        assert_eq!(e.text(), "x)");
        assert_eq!(e.cursor(), p(0, 2));
    }

    #[test]
    fn enter_between_braces() {
        let mut e = Editor::new();
        e.type_char('{');
        e.newline();
        assert_eq!(e.text(), "{\n    \n}");
        assert_eq!(e.cursor(), p(1, 4));
    }
}
