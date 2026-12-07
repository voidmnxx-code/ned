//! Line-based outline of a source file: functions, types and so on. Heuristic, no parsing.

#[derive(Debug, PartialEq, Eq, Clone)]
pub struct Symbol {
    pub line: usize,
    pub kind: &'static str,
    pub name: String,
}

fn ident_at(s: &str) -> Option<&str> {
    let end = s
        .char_indices()
        .find(|(_, c)| !(c.is_alphanumeric() || *c == '_' || *c == '$'))
        .map(|(i, _)| i)
        .unwrap_or(s.len());
    if end == 0 {
        None
    } else {
        Some(&s[..end])
    }
}

/// Drops leading modifiers such as `pub`, `async` or `export` (each followed by a space).
fn strip_mods<'a>(mut s: &'a str, mods: &[&str]) -> &'a str {
    loop {
        let mut changed = false;
        for m in mods {
            if let Some(rest) = s.strip_prefix(m) {
                if rest.starts_with(' ') {
                    s = rest.trim_start();
                    changed = true;
                }
            }
        }
        if s.starts_with("pub(") {
            if let Some(i) = s.find(')') {
                s = s[i + 1..].trim_start();
                changed = true;
            }
        }
        if !changed {
            return s;
        }
    }
}

fn after_kw<'a>(s: &'a str, kw: &str) -> Option<&'a str> {
    let rest = s.strip_prefix(kw)?;
    if rest.starts_with(' ') {
        Some(rest.trim_start())
    } else {
        None
    }
}

fn rust(t: &str) -> Option<(&'static str, String)> {
    let t = strip_mods(t, &["pub", "async", "unsafe", "extern", "default"]);
    let t = if t.starts_with('"') { t.splitn(2, ' ').nth(1).unwrap_or(t) } else { t };
    for (kw, kind) in [("fn", "fn"), ("struct", "struct"), ("enum", "enum"), ("trait", "trait"), ("mod", "mod"), ("type", "type"), ("union", "struct")] {
        if let Some(r) = after_kw(t, kw) {
            return ident_at(r).map(|n| (kind, n.to_string()));
        }
    }
    if let Some(r) = after_kw(t, "const") {
        if let Some(f) = after_kw(strip_mods(r, &["async", "unsafe", "extern"]), "fn") {
            return ident_at(f).map(|n| ("fn", n.to_string()));
        }
        return ident_at(r).map(|n| ("const", n.to_string()));
    }
    if let Some(r) = after_kw(t, "static") {
        let r = r.strip_prefix("mut ").unwrap_or(r);
        return ident_at(r).map(|n| ("const", n.to_string()));
    }
    if t.starts_with("impl") && (t[4..].starts_with(' ') || t[4..].starts_with('<')) {
        let name = t.trim_end_matches('{').trim().to_string();
        return Some(("impl", name));
    }
    None
}

fn python(t: &str) -> Option<(&'static str, String)> {
    let t = strip_mods(t, &["async"]);
    if let Some(r) = after_kw(t, "def") {
        return ident_at(r).map(|n| ("fn", n.to_string()));
    }
    if let Some(r) = after_kw(t, "class") {
        return ident_at(r).map(|n| ("class", n.to_string()));
    }
    None
}

fn script(t: &str) -> Option<(&'static str, String)> {
    let t = strip_mods(t, &["export", "default", "async", "declare", "abstract"]);
    if let Some(r) = after_kw(t, "function") {
        let r = r.strip_prefix('*').unwrap_or(r).trim_start();
        return ident_at(r).map(|n| ("fn", n.to_string()));
    }
    for (kw, kind) in [("class", "class"), ("interface", "iface"), ("enum", "enum"), ("type", "type")] {
        if let Some(r) = after_kw(t, kw) {
            return ident_at(r).map(|n| (kind, n.to_string()));
        }
    }
    for kw in ["const", "let", "var"] {
        if let Some(r) = after_kw(t, kw) {
            let name = ident_at(r)?;
            let rest = r[name.len()..].trim_start();
            let rest = rest.split_once('=').map(|x| x.1.trim_start()).unwrap_or("");
            let rest = rest.strip_prefix("async ").unwrap_or(rest);
            if rest.starts_with("function") || rest.starts_with('(') && rest.contains("=>") || ident_at(rest).is_some() && rest.contains("=>") {
                return Some(("fn", name.to_string()));
            }
        }
    }
    None
}

const NOT_FN: &[&str] = &["if", "for", "while", "switch", "return", "else", "catch", "do", "new", "sizeof", "case", "throw", "using", "defined"];

/// Java / C family: type declarations by keyword, functions by shape `... name(...) {`.
fn c_like(raw: &str, t: &str, java_like: bool) -> Option<(&'static str, String)> {
    let t = strip_mods(t, &["public", "private", "protected", "static", "final", "abstract", "export", "inline", "extern", "const", "unsafe", "override", "open", "data", "sealed", "internal", "suspend", "async", "synchronized"]);
    for (kw, kind) in [("class", "class"), ("interface", "iface"), ("enum", "enum"), ("record", "class"), ("object", "class"), ("trait", "trait"), ("struct", "struct"), ("namespace", "mod"), ("typedef", "")] {
        if kind.is_empty() {
            continue;
        }
        if let Some(r) = after_kw(t, kw) {
            return ident_at(r).map(|n| (kind, n.to_string()));
        }
    }
    for kw in ["fun", "func", "def"] {
        if let Some(r) = after_kw(t, kw) {
            let r = if r.starts_with('(') { r.split_once(')').map(|x| x.1.trim_start()).unwrap_or(r) } else { r };
            return ident_at(r).map(|n| ("fn", n.to_string()));
        }
    }
    // function shape: has `(`, no `=` or `;` before it, a return type before the name, body or signature
    let paren = t.find('(')?;
    let head = &t[..paren];
    if head.contains('=') || head.contains(';') || head.contains('.') && !java_like {
        return None;
    }
    let indented = raw.starts_with(' ') || raw.starts_with('\t');
    if !java_like && indented {
        return None;
    }
    let name = head.trim_end().rsplit(|c: char| !(c.is_alphanumeric() || c == '_' || c == '~')).next()?;
    if name.is_empty() || NOT_FN.contains(&name) || name.chars().next()?.is_ascii_digit() {
        return None;
    }
    let before = head.trim_end().strip_suffix(name)?.trim();
    if before.is_empty() && java_like {
        // a constructor: only when it is indented once and the name is capitalised
        if !name.chars().next()?.is_uppercase() {
            return None;
        }
    } else if before.is_empty() {
        return None;
    }
    let tail = t[paren..].trim_end();
    if tail.ends_with(';') && !java_like {
        return None;                     // prototype
    }
    if java_like {
        let last_word = before.rsplit(' ').next().unwrap_or("");
        if matches!(last_word, "new" | "return" | "else" | "throw" | "await" | "yield") || tail.contains("->") {
            return None;
        }
        if tail.ends_with(';') && !tail.contains('{') {
            return None;
        }
        if !(tail.ends_with('{') || tail.ends_with(')') || tail.ends_with('}') || tail.contains("throws") || tail.ends_with(',')) {
            return None;
        }
    }
    Some(("fn", name.to_string()))
}

fn shell(t: &str) -> Option<(&'static str, String)> {
    if let Some(r) = after_kw(t, "function") {
        return ident_at(r).map(|n| ("fn", n.to_string()));
    }
    let n = ident_at(t)?;
    let rest = t[n.len()..].trim_start();
    if rest.starts_with("()") {
        return Some(("fn", n.to_string()));
    }
    None
}

pub fn outline(ext: &str, text: &str) -> Vec<Symbol> {
    let ext = ext.to_ascii_lowercase();
    let mut out = Vec::new();
    for (i, raw) in text.lines().enumerate() {
        let t = raw.trim_start();
        if t.is_empty() || t.starts_with("//") || t.starts_with('#') && ext != "rs" && ext != "c" && ext != "h" && ext != "cpp" && ext != "sh" || t.starts_with("/*") || t.starts_with('*') {
            continue;
        }
        let hit = match ext.as_str() {
            "rs" => rust(t),
            "py" | "rb" => python(t),
            "js" | "mjs" | "ts" | "tsx" | "jsx" => script(t),
            "java" | "kt" | "kts" | "scala" | "cs" | "swift" => c_like(raw, t, true),
            "c" | "h" | "cc" | "cpp" | "cxx" | "hpp" | "hh" | "go" | "m" => c_like(raw, t, false),
            "sh" | "bash" | "zsh" => shell(t),
            _ => None,
        };
        if let Some((kind, name)) = hit {
            out.push(Symbol { line: i, kind, name });
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn names(ext: &str, src: &str) -> Vec<String> {
        outline(ext, src).into_iter().map(|s| format!("{}:{}", s.kind, s.name)).collect()
    }

    #[test]
    fn rust_items() {
        let src = "use std::io;\npub struct A {\n    x: i32,\n}\nimpl A {\n    pub fn new() -> Self { A { x: 1 } }\n    pub(crate) async fn run(&self) {}\n}\nenum E { A }\nconst N: i32 = 3;\nconst fn k() {}\nstatic mut G: i32 = 0;\n// fn commented() {}\n";
        assert_eq!(names("rs", src), vec!["struct:A", "impl:impl A", "fn:new", "fn:run", "enum:E", "const:N", "fn:k", "const:G"]);
        assert_eq!(outline("rs", src)[2].line, 5);
    }

    #[test]
    fn python_items() {
        let src = "import os\nclass Foo(Base):\n    def bar(self):\n        pass\nasync def go():\n    pass\n# def no():\n";
        assert_eq!(names("py", src), vec!["class:Foo", "fn:bar", "fn:go"]);
    }

    #[test]
    fn script_items() {
        let src = "export function a() {}\nconst b = (x) => x;\nconst c = 5;\nexport default class D {}\ninterface I {}\nlet e = async function() {};\n";
        assert_eq!(names("ts", src), vec!["fn:a", "fn:b", "class:D", "iface:I", "fn:e"]);
    }

    #[test]
    fn java_items() {
        let src = "public class Main {\n    private int x = 3;\n    public static void main(String[] args) {\n        if (x > 1) { foo(); }\n        return;\n    }\n    Main() {\n    }\n    int add(int a, int b) { return a + b; }\n}\n";
        assert_eq!(names("java", src), vec!["class:Main", "fn:main", "fn:Main", "fn:add"]);
    }

    #[test]
    fn c_items() {
        let src = "#include <stdio.h>\nstatic int helper(int x);\nint helper(int x) {\n    return x;\n}\nstruct P {\n  int a;\n};\nint main(void)\n{\n    printf(\"hi\");\n    return 0;\n}\n";
        assert_eq!(names("c", src), vec!["fn:helper", "struct:P", "fn:main"]);
    }

    #[test]
    fn shell_items() {
        assert_eq!(names("sh", "build() {\n  echo hi\n}\nfunction run { :; }\necho x\n"), vec!["fn:build", "fn:run"]);
    }
}
