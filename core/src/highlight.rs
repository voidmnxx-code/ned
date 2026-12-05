//! Small hand-written tokenizer. Spans are (start, end, kind) in char indices.

pub const KEYWORD: u8 = 1;
pub const STRING: u8 = 2;
pub const COMMENT: u8 = 3;
pub const NUMBER: u8 = 4;
pub const TYPE: u8 = 5;
pub const FUNC: u8 = 6;

pub type Span = (u32, u32, u8);

pub struct Syntax {
    pub keywords: &'static [&'static str],
    pub line_comment: &'static str,
    pub block_comment: bool,
    /// true: `'x'` is a char literal (short); false: `'...'` is a full string.
    pub short_single_quote: bool,
}

const RUST: Syntax = Syntax {
    keywords: &[
        "as", "async", "await", "break", "const", "continue", "crate", "dyn", "else", "enum",
        "extern", "false", "fn", "for", "if", "impl", "in", "let", "loop", "match", "mod", "move",
        "mut", "pub", "ref", "return", "self", "Self", "static", "struct", "super", "trait",
        "true", "type", "unsafe", "use", "where", "while",
    ],
    line_comment: "//",
    block_comment: true,
    short_single_quote: true,
};

const C: Syntax = Syntax {
    keywords: &[
        "auto", "break", "case", "char", "class", "const", "continue", "default", "delete", "do",
        "double", "else", "enum", "extern", "false", "float", "for", "goto", "if", "include",
        "inline", "int", "long", "namespace", "new", "nullptr", "private", "protected", "public",
        "register", "return", "short", "signed", "sizeof", "static", "struct", "switch",
        "template", "this", "true", "typedef", "typename", "union", "unsigned", "using", "virtual",
        "void", "volatile", "while", "define", "ifdef", "ifndef", "endif",
    ],
    line_comment: "//",
    block_comment: true,
    short_single_quote: true,
};

const JAVA: Syntax = Syntax {
    keywords: &[
        "abstract", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
        "continue", "default", "do", "double", "else", "enum", "extends", "false", "final",
        "finally", "float", "for", "if", "implements", "import", "instanceof", "int", "interface",
        "long", "new", "null", "package", "private", "protected", "public", "return", "short",
        "static", "super", "switch", "this", "throw", "throws", "true", "try", "void", "while",
        "fun", "val", "var", "when", "object", "override", "is", "in", "data", "sealed",
    ],
    line_comment: "//",
    block_comment: true,
    short_single_quote: true,
};

const JS: Syntax = Syntax {
    keywords: &[
        "async", "await", "break", "case", "catch", "class", "const", "continue", "default",
        "delete", "do", "else", "export", "extends", "false", "finally", "for", "function", "if",
        "import", "in", "instanceof", "let", "new", "null", "of", "return", "super", "switch",
        "this", "throw", "true", "try", "typeof", "undefined", "var", "void", "while", "yield",
        "interface", "type", "enum", "implements", "readonly",
    ],
    line_comment: "//",
    block_comment: true,
    short_single_quote: false,
};

const PY: Syntax = Syntax {
    keywords: &[
        "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class",
        "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global",
        "if", "import", "in", "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return",
        "try", "while", "with", "yield",
    ],
    line_comment: "#",
    block_comment: false,
    short_single_quote: false,
};

const SHELL: Syntax = Syntax {
    keywords: &[
        "if", "then", "else", "elif", "fi", "for", "while", "do", "done", "case", "esac",
        "function", "return", "in", "export", "local",
    ],
    line_comment: "#",
    block_comment: false,
    short_single_quote: false,
};

pub fn syntax_for_ext(ext: &str) -> Option<&'static Syntax> {
    match ext.to_ascii_lowercase().as_str() {
        "rs" => Some(&RUST),
        "c" | "h" | "cc" | "cpp" | "cxx" | "hpp" | "hh" | "cs" | "go" | "m" => Some(&C),
        "java" | "kt" | "kts" | "scala" | "swift" => Some(&JAVA),
        "js" | "mjs" | "ts" | "tsx" | "jsx" | "json" => Some(&JS),
        "py" | "rb" | "toml" | "yml" | "yaml" => Some(&PY),
        "sh" | "bash" | "zsh" => Some(&SHELL),
        _ => None,
    }
}

fn is_ident(c: char) -> bool {
    c.is_alphanumeric() || c == '_'
}

/// Returns (end index, closed?) for a block comment body scanned from `from`.
fn find_close(ch: &[char], from: usize) -> (usize, bool) {
    let mut j = from;
    while j < ch.len() {
        if ch[j] == '*' && ch.get(j + 1) == Some(&'/') {
            return (j + 2, true);
        }
        j += 1;
    }
    (ch.len(), false)
}

fn starts_with(ch: &[char], i: usize, pat: &str) -> bool {
    let mut k = i;
    for p in pat.chars() {
        if ch.get(k) != Some(&p) {
            return false;
        }
        k += 1;
    }
    true
}

/// End (exclusive) of a quoted run starting at `i`, to end of line if unterminated.
fn scan_quoted(ch: &[char], i: usize) -> usize {
    let q = ch[i];
    let mut j = i + 1;
    while j < ch.len() {
        if ch[j] == '\\' {
            j += 2;
            continue;
        }
        if ch[j] == q {
            return j + 1;
        }
        j += 1;
    }
    ch.len()
}

pub fn highlight(lines: &[String], syn: &Syntax) -> Vec<Vec<Span>> {
    let mut out = Vec::with_capacity(lines.len());
    let mut in_block = false;
    for line in lines {
        let ch: Vec<char> = line.chars().collect();
        let mut spans: Vec<Span> = Vec::new();
        let mut i = 0usize;
        while i < ch.len() {
            if in_block {
                let (end, closed) = find_close(&ch, i);
                spans.push((i as u32, end as u32, COMMENT));
                i = end;
                in_block = !closed;
                continue;
            }
            let c = ch[i];
            if !syn.line_comment.is_empty() && starts_with(&ch, i, syn.line_comment) {
                spans.push((i as u32, ch.len() as u32, COMMENT));
                break;
            }
            if syn.block_comment && c == '/' && ch.get(i + 1) == Some(&'*') {
                let (end, closed) = find_close(&ch, i + 2);
                spans.push((i as u32, end as u32, COMMENT));
                i = end;
                in_block = !closed;
                continue;
            }
            if c == '"' || c == '`' || (c == '\'' && !syn.short_single_quote) {
                let end = scan_quoted(&ch, i).min(ch.len());
                spans.push((i as u32, end as u32, STRING));
                i = end;
                continue;
            }
            if c == '\'' && syn.short_single_quote {
                // char literal: 'x' or '\n'; otherwise (lifetime) leave alone
                let end = scan_quoted(&ch, i);
                if end - i <= 5 && ch.get(end - 1) == Some(&'\'') {
                    spans.push((i as u32, end as u32, STRING));
                    i = end;
                } else {
                    i += 1;
                }
                continue;
            }
            if c.is_ascii_digit() && (i == 0 || !is_ident(ch[i - 1])) {
                let s = i;
                while i < ch.len() && (ch[i].is_alphanumeric() || ch[i] == '.' || ch[i] == '_') {
                    i += 1;
                }
                spans.push((s as u32, i as u32, NUMBER));
                continue;
            }
            if c.is_alphabetic() || c == '_' {
                let s = i;
                while i < ch.len() && is_ident(ch[i]) {
                    i += 1;
                }
                let word: String = ch[s..i].iter().collect();
                if syn.keywords.contains(&word.as_str()) {
                    spans.push((s as u32, i as u32, KEYWORD));
                } else if ch[s].is_uppercase() {
                    spans.push((s as u32, i as u32, TYPE));
                } else if ch.get(i) == Some(&'(') {
                    spans.push((s as u32, i as u32, FUNC));
                }
                continue;
            }
            i += 1;
        }
        out.push(spans);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(src: &str, ext: &str) -> Vec<Vec<Span>> {
        let lines: Vec<String> = src.split('\n').map(str::to_owned).collect();
        highlight(&lines, syntax_for_ext(ext).unwrap())
    }

    #[test]
    fn rust_basics() {
        let s = run("fn main() { let x = 42; } // hi", "rs");
        let kinds: Vec<u8> = s[0].iter().map(|t| t.2).collect();
        assert_eq!(kinds, vec![KEYWORD, FUNC, KEYWORD, NUMBER, COMMENT]);
    }

    #[test]
    fn block_comment_spans_lines() {
        let s = run("a /* x\ny */ b\nc", "c");
        assert_eq!(s[0].last().unwrap().2, COMMENT);
        assert_eq!(s[1][0], (0, 4, COMMENT));
        assert!(s[2].is_empty());
    }

    #[test]
    fn lifetime_is_not_a_string() {
        let s = run("fn f<'a>(x: &'a str) {}", "rs");
        assert!(s[0].iter().all(|t| t.2 != STRING));
    }

    #[test]
    fn python_strings_and_comments() {
        let s = run("x = 'a#b' # c", "py");
        let kinds: Vec<u8> = s[0].iter().map(|t| t.2).collect();
        assert_eq!(kinds, vec![STRING, COMMENT]);
    }
}
