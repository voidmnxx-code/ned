//! Line-based text buffer. Columns are counted in Unicode scalar values (chars).

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Debug, Default)]
pub struct Pos {
    pub line: usize,
    pub col: usize,
}

pub fn clen(s: &str) -> usize {
    s.chars().count()
}

fn byte_at(s: &str, col: usize) -> usize {
    s.char_indices().nth(col).map(|(i, _)| i).unwrap_or(s.len())
}

/// Position reached after inserting `text` at `pos`.
pub fn advance(pos: Pos, text: &str) -> Pos {
    let nl = text.matches('\n').count();
    if nl == 0 {
        Pos { line: pos.line, col: pos.col + clen(text) }
    } else {
        let last = text.rsplit('\n').next().unwrap_or("");
        Pos { line: pos.line + nl, col: clen(last) }
    }
}

pub struct Buffer {
    lines: Vec<String>,
}

impl Default for Buffer {
    fn default() -> Self {
        Self::new()
    }
}

impl Buffer {
    pub fn new() -> Self {
        Buffer { lines: vec![String::new()] }
    }

    pub fn from_text(text: &str) -> Self {
        let t = text.replace("\r\n", "\n").replace('\r', "\n");
        Buffer { lines: t.split('\n').map(str::to_owned).collect() }
    }

    pub fn text(&self) -> String {
        self.lines.join("\n")
    }

    pub fn lines(&self) -> &[String] {
        &self.lines
    }

    pub fn line_count(&self) -> usize {
        self.lines.len()
    }

    pub fn line(&self, i: usize) -> &str {
        self.lines.get(i).map(String::as_str).unwrap_or("")
    }

    pub fn line_len(&self, i: usize) -> usize {
        clen(self.line(i))
    }

    pub fn clamp(&self, p: Pos) -> Pos {
        let line = p.line.min(self.lines.len() - 1);
        Pos { line, col: p.col.min(self.line_len(line)) }
    }

    /// Insert `text` (may contain '\n') at `pos`; returns the end position.
    pub fn insert(&mut self, pos: Pos, text: &str) -> Pos {
        let pos = self.clamp(pos);
        let mut parts = text.split('\n');
        let first = parts.next().unwrap_or("");
        let rest: Vec<&str> = parts.collect();
        let b = byte_at(&self.lines[pos.line], pos.col);
        if rest.is_empty() {
            self.lines[pos.line].insert_str(b, first);
            return Pos { line: pos.line, col: pos.col + clen(first) };
        }
        let tail = self.lines[pos.line].split_off(b);
        self.lines[pos.line].push_str(first);
        let mut new_lines: Vec<String> = rest.iter().map(|s| s.to_string()).collect();
        let last = new_lines.len() - 1;
        let end_col = clen(&new_lines[last]);
        new_lines[last].push_str(&tail);
        let at = pos.line + 1;
        let added = new_lines.len();
        self.lines.splice(at..at, new_lines);
        Pos { line: pos.line + added, col: end_col }
    }

    fn ordered(&self, a: Pos, b: Pos) -> (Pos, Pos) {
        let (a, b) = (self.clamp(a), self.clamp(b));
        if a <= b { (a, b) } else { (b, a) }
    }

    /// Text in the range [a, b) (order-insensitive).
    pub fn slice(&self, a: Pos, b: Pos) -> String {
        let (a, b) = self.ordered(a, b);
        if a == b {
            return String::new();
        }
        if a.line == b.line {
            let s = &self.lines[a.line];
            return s[byte_at(s, a.col)..byte_at(s, b.col)].to_string();
        }
        let mut out = self.lines[a.line][byte_at(&self.lines[a.line], a.col)..].to_string();
        for l in a.line + 1..b.line {
            out.push('\n');
            out.push_str(&self.lines[l]);
        }
        out.push('\n');
        out.push_str(&self.lines[b.line][..byte_at(&self.lines[b.line], b.col)]);
        out
    }

    /// Delete the range [a, b) (order-insensitive); returns the removed text.
    pub fn delete(&mut self, a: Pos, b: Pos) -> String {
        let (a, b) = self.ordered(a, b);
        let removed = self.slice(a, b);
        if a == b {
            return removed;
        }
        if a.line == b.line {
            let s = &mut self.lines[a.line];
            let (ba, bb) = (byte_at(s, a.col), byte_at(s, b.col));
            s.drain(ba..bb);
            return removed;
        }
        let ba = byte_at(&self.lines[a.line], a.col);
        let bb = byte_at(&self.lines[b.line], b.col);
        let tail = self.lines[b.line][bb..].to_string();
        self.lines[a.line].truncate(ba);
        self.lines[a.line].push_str(&tail);
        self.lines.drain(a.line + 1..=b.line);
        removed
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(line: usize, col: usize) -> Pos {
        Pos { line, col }
    }

    #[test]
    fn insert_single_and_multi_line() {
        let mut b = Buffer::from_text("héllo\nworld");
        let end = b.insert(p(0, 1), "XY");
        assert_eq!(end, p(0, 3));
        assert_eq!(b.text(), "hXYéllo\nworld");
        let end = b.insert(p(0, 3), "a\nb\nc");
        assert_eq!(end, p(2, 1));
        assert_eq!(b.text(), "hXYa\nb\ncéllo\nworld");
    }

    #[test]
    fn delete_ranges_roundtrip() {
        let mut b = Buffer::from_text("one\ntwo\nthree");
        let removed = b.delete(p(0, 2), p(2, 2));
        assert_eq!(removed, "e\ntwo\nth");
        assert_eq!(b.text(), "onree");
        let end = b.insert(p(0, 2), &removed);
        assert_eq!(end, p(2, 2));
        assert_eq!(b.text(), "one\ntwo\nthree");
    }

    #[test]
    fn slice_matches_delete() {
        let mut b = Buffer::from_text("one\ntwo\nthree");
        assert_eq!(b.slice(p(2, 2), p(0, 2)), "e\ntwo\nth");
        assert_eq!(b.slice(p(1, 1), p(1, 2)), "w");
        assert_eq!(b.delete(p(0, 2), p(2, 2)), "e\ntwo\nth");
    }

    #[test]
    fn crlf_is_normalised() {
        assert_eq!(Buffer::from_text("a\r\nb\rc").text(), "a\nb\nc");
    }

    #[test]
    fn arabic_and_emoji_columns() {
        let mut b = Buffer::from_text("مرحبا😀x");
        assert_eq!(b.line_len(0), 7);
        let removed = b.delete(p(0, 5), p(0, 6));
        assert_eq!(removed, "😀");
        assert_eq!(b.text(), "مرحباx");
    }
}
