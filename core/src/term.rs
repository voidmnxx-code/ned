//! Terminal emulator core (xterm-ish): parses the byte stream from a PTY into a cell grid.
//! Colors are tagged u32s: 0 = default, 0x01000000|i = palette index, 0x02000000|rgb = truecolor.

use std::collections::VecDeque;
use unicode_width::UnicodeWidthChar;
use vte::{Params, Parser, Perform};

pub const BOLD: u8 = 1;
pub const DIM: u8 = 2;
pub const ITALIC: u8 = 4;
pub const UNDERLINE: u8 = 8;
pub const INVERSE: u8 = 16;
pub const STRIKE: u8 = 32;
/// First cell of a double-width character; the next cell holds '\0'.
pub const WIDE: u8 = 64;

const MAX_SCROLLBACK: usize = 5000;

pub fn idx_color(i: u8) -> u32 {
    0x0100_0000 | i as u32
}

pub fn rgb_color(r: u8, g: u8, b: u8) -> u32 {
    0x0200_0000 | ((r as u32) << 16) | ((g as u32) << 8) | b as u32
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Cell {
    pub ch: char,
    pub fg: u32,
    pub bg: u32,
    pub attrs: u8,
}

const BLANK: Cell = Cell { ch: ' ', fg: 0, bg: 0, attrs: 0 };

#[derive(Clone)]
struct Grid {
    rows: usize,
    cols: usize,
    cells: Vec<Cell>,
}

impl Grid {
    fn new(rows: usize, cols: usize) -> Grid {
        Grid { rows, cols, cells: vec![BLANK; rows * cols] }
    }

    fn row(&self, r: usize) -> &[Cell] {
        &self.cells[r * self.cols..(r + 1) * self.cols]
    }

    fn row_mut(&mut self, r: usize) -> &mut [Cell] {
        let c = self.cols;
        &mut self.cells[r * c..(r + 1) * c]
    }

    /// Copy of the top-left part, resized.
    fn resized(&self, rows: usize, cols: usize, skip_top: usize) -> Grid {
        let mut g = Grid::new(rows, cols);
        for r in 0..rows {
            let src = r + skip_top;
            if src >= self.rows {
                break;
            }
            let n = cols.min(self.cols);
            g.row_mut(r)[..n].copy_from_slice(&self.row(src)[..n]);
        }
        g
    }
}

#[derive(Clone, Copy)]
struct SavedCursor {
    cx: usize,
    cy: usize,
    fg: u32,
    bg: u32,
    attrs: u8,
    wrap: bool,
}

struct State {
    rows: usize,
    cols: usize,
    grid: Grid,
    main_saved: Option<Grid>, // main screen while the alternate one is shown
    scrollback: VecDeque<Vec<Cell>>,
    cx: usize,
    cy: usize,
    wrap_pending: bool,
    fg: u32,
    bg: u32,
    attrs: u8,
    top: usize,
    bot: usize,
    saved: Option<SavedCursor>,
    alt_cursor: Option<SavedCursor>,
    tabs: Vec<bool>,
    autowrap: bool,
    cursor_visible: bool,
    app_cursor: bool,
    bracketed: bool,
    g0_gfx: bool,
    g1_gfx: bool,
    use_g1: bool,
    reply: Vec<u8>,
    title: String,
}

fn default_tabs(cols: usize) -> Vec<bool> {
    (0..cols).map(|c| c % 8 == 0 && c != 0).collect()
}

fn line_drawing(c: char) -> char {
    match c {
        'j' => '┘',
        'k' => '┐',
        'l' => '┌',
        'm' => '└',
        'n' => '┼',
        'q' => '─',
        't' => '├',
        'u' => '┤',
        'v' => '┴',
        'w' => '┬',
        'x' => '│',
        'a' => '▒',
        '`' => '◆',
        'f' => '°',
        'g' => '±',
        '~' => '·',
        '0' => '█',
        _ => c,
    }
}

impl State {
    fn new(rows: usize, cols: usize) -> State {
        State {
            rows,
            cols,
            grid: Grid::new(rows, cols),
            main_saved: None,
            scrollback: VecDeque::new(),
            cx: 0,
            cy: 0,
            wrap_pending: false,
            fg: 0,
            bg: 0,
            attrs: 0,
            top: 0,
            bot: rows - 1,
            saved: None,
            alt_cursor: None,
            tabs: default_tabs(cols),
            autowrap: true,
            cursor_visible: true,
            app_cursor: false,
            bracketed: false,
            g0_gfx: false,
            g1_gfx: false,
            use_g1: false,
            reply: Vec::new(),
            title: String::new(),
        }
    }

    fn blank(&self) -> Cell {
        Cell { ch: ' ', fg: 0, bg: self.bg, attrs: 0 }
    }

    // ---- scrolling ----

    fn scroll_up(&mut self, n: usize) {
        let (top, bot, cols) = (self.top, self.bot, self.cols);
        let blank = self.blank();
        for _ in 0..n.min(bot - top + 1) {
            if top == 0 && self.main_saved.is_none() {
                self.scrollback.push_back(self.grid.row(0).to_vec());
                if self.scrollback.len() > MAX_SCROLLBACK {
                    self.scrollback.pop_front();
                }
            }
            self.grid.cells[top * cols..(bot + 1) * cols].rotate_left(cols);
            self.grid.row_mut(bot).fill(blank);
        }
    }

    fn scroll_down(&mut self, n: usize) {
        let (top, bot, cols) = (self.top, self.bot, self.cols);
        let blank = self.blank();
        for _ in 0..n.min(bot - top + 1) {
            self.grid.cells[top * cols..(bot + 1) * cols].rotate_right(cols);
            self.grid.row_mut(top).fill(blank);
        }
    }

    fn index(&mut self) {
        if self.cy == self.bot {
            self.scroll_up(1);
        } else if self.cy + 1 < self.rows {
            self.cy += 1;
        }
    }

    fn reverse_index(&mut self) {
        if self.cy == self.top {
            self.scroll_down(1);
        } else if self.cy > 0 {
            self.cy -= 1;
        }
    }

    // ---- printing ----

    fn clear_wide_overlap(&mut self, r: usize, c: usize) {
        let blank = self.blank();
        let cols = self.cols;
        let row = self.grid.row_mut(r);
        if row[c].ch == '\0' && c > 0 {
            row[c - 1] = blank;
        }
        if row[c].attrs & WIDE != 0 && c + 1 < cols {
            row[c + 1] = blank;
        }
    }

    fn put_char(&mut self, c: char) {
        let gfx = if self.use_g1 { self.g1_gfx } else { self.g0_gfx };
        let c = if gfx { line_drawing(c) } else { c };
        let w = c.width().unwrap_or(0);
        if w == 0 {
            return; // combining marks and control characters are not drawn
        }
        if self.wrap_pending {
            if self.autowrap {
                self.cx = 0;
                self.index();
            }
            self.wrap_pending = false;
        }
        if w == 2 && self.cx + 1 >= self.cols {
            if self.autowrap {
                self.cx = 0;
                self.index();
            } else {
                return;
            }
        }
        let (r, x) = (self.cy, self.cx);
        self.clear_wide_overlap(r, x);
        if w == 2 {
            self.clear_wide_overlap(r, x + 1);
        }
        let cell = Cell { ch: c, fg: self.fg, bg: self.bg, attrs: self.attrs | if w == 2 { WIDE } else { 0 } };
        let row = self.grid.row_mut(r);
        row[x] = cell;
        if w == 2 {
            row[x + 1] = Cell { ch: '\0', fg: cell.fg, bg: cell.bg, attrs: self.attrs };
        }
        self.cx += w;
        if self.cx >= self.cols {
            self.cx = self.cols - 1;
            self.wrap_pending = self.autowrap;
        }
    }

    fn tab_forward(&mut self, n: usize) {
        for _ in 0..n {
            let mut x = self.cx + 1;
            while x < self.cols - 1 && !self.tabs[x] {
                x += 1;
            }
            self.cx = x.min(self.cols - 1);
        }
        self.wrap_pending = false;
    }

    fn tab_back(&mut self, n: usize) {
        for _ in 0..n {
            let mut x = self.cx.saturating_sub(1);
            while x > 0 && !self.tabs[x] {
                x -= 1;
            }
            self.cx = x;
        }
        self.wrap_pending = false;
    }

    // ---- erasing / editing ----

    fn erase_range(&mut self, r: usize, from: usize, to: usize) {
        let blank = self.blank();
        let to = to.min(self.cols);
        if from < to {
            self.grid.row_mut(r)[from..to].fill(blank);
        }
    }

    fn erase_display(&mut self, mode: usize) {
        match mode {
            0 => {
                self.erase_range(self.cy, self.cx, self.cols);
                for r in self.cy + 1..self.rows {
                    self.erase_range(r, 0, self.cols);
                }
            }
            1 => {
                for r in 0..self.cy {
                    self.erase_range(r, 0, self.cols);
                }
                self.erase_range(self.cy, 0, self.cx + 1);
            }
            2 => {
                for r in 0..self.rows {
                    self.erase_range(r, 0, self.cols);
                }
            }
            3 => self.scrollback.clear(),
            _ => {}
        }
    }

    fn erase_line(&mut self, mode: usize) {
        match mode {
            0 => self.erase_range(self.cy, self.cx, self.cols),
            1 => self.erase_range(self.cy, 0, self.cx + 1),
            2 => self.erase_range(self.cy, 0, self.cols),
            _ => {}
        }
    }

    fn insert_lines(&mut self, n: usize) {
        if self.cy < self.top || self.cy > self.bot {
            return;
        }
        let (cols, cy, bot) = (self.cols, self.cy, self.bot);
        let blank = self.blank();
        for _ in 0..n.min(bot - cy + 1) {
            self.grid.cells[cy * cols..(bot + 1) * cols].rotate_right(cols);
            self.grid.row_mut(cy).fill(blank);
        }
        self.cx = 0;
        self.wrap_pending = false;
    }

    fn delete_lines(&mut self, n: usize) {
        if self.cy < self.top || self.cy > self.bot {
            return;
        }
        let (cols, cy, bot) = (self.cols, self.cy, self.bot);
        let blank = self.blank();
        for _ in 0..n.min(bot - cy + 1) {
            self.grid.cells[cy * cols..(bot + 1) * cols].rotate_left(cols);
            self.grid.row_mut(bot).fill(blank);
        }
        self.cx = 0;
        self.wrap_pending = false;
    }

    fn insert_chars(&mut self, n: usize) {
        let (cx, cy) = (self.cx, self.cy);
        let blank = self.blank();
        let n = n.min(self.cols - cx);
        let row = &mut self.grid.row_mut(cy)[cx..];
        row.rotate_right(n);
        row[..n].fill(blank);
        self.wrap_pending = false;
    }

    fn delete_chars(&mut self, n: usize) {
        let (cx, cy) = (self.cx, self.cy);
        let blank = self.blank();
        let n = n.min(self.cols - cx);
        let row = &mut self.grid.row_mut(cy)[cx..];
        row.rotate_left(n);
        let len = row.len();
        row[len - n..].fill(blank);
        self.wrap_pending = false;
    }

    // ---- cursor save / modes ----

    fn save_cursor(&mut self) {
        self.saved = Some(SavedCursor { cx: self.cx, cy: self.cy, fg: self.fg, bg: self.bg, attrs: self.attrs, wrap: self.wrap_pending });
    }

    fn restore_cursor(&mut self) {
        if let Some(s) = self.saved {
            self.cx = s.cx.min(self.cols - 1);
            self.cy = s.cy.min(self.rows - 1);
            self.fg = s.fg;
            self.bg = s.bg;
            self.attrs = s.attrs;
            self.wrap_pending = s.wrap;
        }
    }

    fn enter_alt(&mut self, save_cursor: bool) {
        if self.main_saved.is_some() {
            return;
        }
        if save_cursor {
            self.alt_cursor = Some(SavedCursor { cx: self.cx, cy: self.cy, fg: self.fg, bg: self.bg, attrs: self.attrs, wrap: self.wrap_pending });
        }
        let main = std::mem::replace(&mut self.grid, Grid::new(self.rows, self.cols));
        self.main_saved = Some(main);
    }

    fn leave_alt(&mut self, restore_cursor: bool) {
        if let Some(main) = self.main_saved.take() {
            self.grid = main;
            if restore_cursor {
                if let Some(s) = self.alt_cursor.take() {
                    self.cx = s.cx.min(self.cols - 1);
                    self.cy = s.cy.min(self.rows - 1);
                    self.fg = s.fg;
                    self.bg = s.bg;
                    self.attrs = s.attrs;
                    self.wrap_pending = s.wrap;
                }
            }
        }
    }

    fn reset(&mut self) {
        let (rows, cols) = (self.rows, self.cols);
        let sb = std::mem::take(&mut self.scrollback);
        *self = State::new(rows, cols);
        self.scrollback = sb;
    }

    fn resize(&mut self, rows: usize, cols: usize) {
        let rows = rows.max(1);
        let cols = cols.max(1);
        if rows == self.rows && cols == self.cols {
            return;
        }
        // keep the cursor line visible: push lines that no longer fit into the scrollback
        let shift = if self.cy >= rows { self.cy + 1 - rows } else { 0 };
        if self.main_saved.is_none() {
            for r in 0..shift.min(self.grid.rows) {
                self.scrollback.push_back(self.grid.row(r).to_vec());
            }
            while self.scrollback.len() > MAX_SCROLLBACK {
                self.scrollback.pop_front();
            }
        }
        self.grid = self.grid.resized(rows, cols, shift);
        if let Some(m) = self.main_saved.take() {
            self.main_saved = Some(m.resized(rows, cols, shift));
        }
        self.rows = rows;
        self.cols = cols;
        self.cy -= shift.min(self.cy);
        self.cy = self.cy.min(rows - 1);
        self.cx = self.cx.min(cols - 1);
        self.top = 0;
        self.bot = rows - 1;
        self.tabs = default_tabs(cols);
        self.wrap_pending = false;
    }

    // ---- SGR ----

    fn sgr(&mut self, ps: &[Vec<u16>]) {
        if ps.is_empty() {
            self.fg = 0;
            self.bg = 0;
            self.attrs = 0;
            return;
        }
        let mut i = 0;
        while i < ps.len() {
            let p = &ps[i];
            let code = p.first().copied().unwrap_or(0);
            match code {
                0 => {
                    self.fg = 0;
                    self.bg = 0;
                    self.attrs = 0;
                }
                1 => self.attrs |= BOLD,
                2 => self.attrs |= DIM,
                3 => self.attrs |= ITALIC,
                4 | 21 => self.attrs |= UNDERLINE,
                7 => self.attrs |= INVERSE,
                9 => self.attrs |= STRIKE,
                22 => self.attrs &= !(BOLD | DIM),
                23 => self.attrs &= !ITALIC,
                24 => self.attrs &= !UNDERLINE,
                27 => self.attrs &= !INVERSE,
                29 => self.attrs &= !STRIKE,
                30..=37 => self.fg = idx_color((code - 30) as u8),
                39 => self.fg = 0,
                40..=47 => self.bg = idx_color((code - 40) as u8),
                49 => self.bg = 0,
                90..=97 => self.fg = idx_color((code - 90 + 8) as u8),
                100..=107 => self.bg = idx_color((code - 100 + 8) as u8),
                38 | 48 => {
                    let (color, used) = Self::extended_color(ps, i);
                    if let Some(c) = color {
                        if code == 38 {
                            self.fg = c;
                        } else {
                            self.bg = c;
                        }
                    }
                    i += used;
                }
                _ => {}
            }
            i += 1;
        }
    }

    /// Parses `38;5;n`, `38;2;r;g;b` and the colon forms. Returns (color, extra params consumed).
    fn extended_color(ps: &[Vec<u16>], i: usize) -> (Option<u32>, usize) {
        let p = &ps[i];
        if p.len() > 1 {
            // colon form: 38:5:n or 38:2:[cs:]r:g:b
            return match p[1] {
                5 => (p.get(2).map(|&n| idx_color(n.min(255) as u8)), 0),
                2 if p.len() >= 5 => {
                    let l = p.len();
                    (Some(rgb_color(p[l - 3].min(255) as u8, p[l - 2].min(255) as u8, p[l - 1].min(255) as u8)), 0)
                }
                _ => (None, 0),
            };
        }
        let get = |k: usize| ps.get(i + k).and_then(|v| v.first()).copied();
        match get(1) {
            Some(5) => (get(2).map(|n| idx_color(n.min(255) as u8)), 2),
            Some(2) => match (get(2), get(3), get(4)) {
                (Some(r), Some(g), Some(b)) => (Some(rgb_color(r.min(255) as u8, g.min(255) as u8, b.min(255) as u8)), 4),
                _ => (None, 4),
            },
            _ => (None, 0),
        }
    }

    fn set_private_mode(&mut self, mode: u16, on: bool) {
        match mode {
            1 => self.app_cursor = on,
            7 => self.autowrap = on,
            25 => self.cursor_visible = on,
            47 | 1047 => {
                if on {
                    self.enter_alt(false)
                } else {
                    self.leave_alt(false)
                }
            }
            1048 => {
                if on {
                    self.save_cursor()
                } else {
                    self.restore_cursor()
                }
            }
            1049 => {
                if on {
                    self.enter_alt(true)
                } else {
                    self.leave_alt(true)
                }
            }
            2004 => self.bracketed = on,
            _ => {}
        }
    }
}

impl Perform for State {
    fn print(&mut self, c: char) {
        self.put_char(c);
    }

    fn execute(&mut self, byte: u8) {
        match byte {
            0x08 => {
                self.cx = self.cx.saturating_sub(1);
                self.wrap_pending = false;
            }
            0x09 => self.tab_forward(1),
            0x0a | 0x0b | 0x0c => {
                self.wrap_pending = false;
                self.index();
            }
            0x0d => {
                self.cx = 0;
                self.wrap_pending = false;
            }
            0x0e => self.use_g1 = true,
            0x0f => self.use_g1 = false,
            _ => {}
        }
    }

    fn csi_dispatch(&mut self, params: &Params, inter: &[u8], _ignore: bool, action: char) {
        let ps: Vec<Vec<u16>> = params.iter().map(|p| p.to_vec()).collect();
        let raw = |i: usize| -> usize { ps.get(i).and_then(|p| p.first()).copied().unwrap_or(0) as usize };
        let arg = |i: usize, d: usize| -> usize {
            let v = raw(i);
            if v == 0 { d } else { v }
        };
        let private = inter.first() == Some(&b'?');
        match action {
            'A' => {
                let lim = if self.cy >= self.top { self.top } else { 0 };
                self.cy = self.cy.saturating_sub(arg(0, 1)).max(lim);
                self.wrap_pending = false;
            }
            'B' | 'e' => {
                let lim = if self.cy <= self.bot { self.bot } else { self.rows - 1 };
                self.cy = (self.cy + arg(0, 1)).min(lim);
                self.wrap_pending = false;
            }
            'C' | 'a' => {
                self.cx = (self.cx + arg(0, 1)).min(self.cols - 1);
                self.wrap_pending = false;
            }
            'D' => {
                self.cx = self.cx.saturating_sub(arg(0, 1));
                self.wrap_pending = false;
            }
            'E' => {
                self.cx = 0;
                self.cy = (self.cy + arg(0, 1)).min(self.rows - 1);
                self.wrap_pending = false;
            }
            'F' => {
                self.cx = 0;
                self.cy = self.cy.saturating_sub(arg(0, 1));
                self.wrap_pending = false;
            }
            'G' | '`' => {
                self.cx = (arg(0, 1) - 1).min(self.cols - 1);
                self.wrap_pending = false;
            }
            'H' | 'f' => {
                self.cy = (arg(0, 1) - 1).min(self.rows - 1);
                self.cx = (arg(1, 1) - 1).min(self.cols - 1);
                self.wrap_pending = false;
            }
            'd' => {
                self.cy = (arg(0, 1) - 1).min(self.rows - 1);
                self.wrap_pending = false;
            }
            'I' => self.tab_forward(arg(0, 1)),
            'Z' => self.tab_back(arg(0, 1)),
            'J' => self.erase_display(raw(0)),
            'K' => self.erase_line(raw(0)),
            'L' => self.insert_lines(arg(0, 1)),
            'M' => self.delete_lines(arg(0, 1)),
            '@' => self.insert_chars(arg(0, 1)),
            'P' => self.delete_chars(arg(0, 1)),
            'X' => {
                let n = arg(0, 1);
                self.erase_range(self.cy, self.cx, self.cx + n);
            }
            'S' => self.scroll_up(arg(0, 1)),
            'T' => self.scroll_down(arg(0, 1)),
            'r' => {
                let top = arg(0, 1) - 1;
                let bot = arg(1, self.rows) - 1;
                if top < bot && bot < self.rows {
                    self.top = top;
                    self.bot = bot;
                }
                self.cx = 0;
                self.cy = 0;
                self.wrap_pending = false;
            }
            'm' => self.sgr(&ps),
            'h' | 'l' => {
                if private {
                    for p in &ps {
                        if let Some(&m) = p.first() {
                            self.set_private_mode(m, action == 'h');
                        }
                    }
                }
            }
            'n' if !private => match raw(0) {
                5 => self.reply.extend_from_slice(b"\x1b[0n"),
                6 => {
                    let s = format!("\x1b[{};{}R", self.cy + 1, self.cx + 1);
                    self.reply.extend_from_slice(s.as_bytes());
                }
                _ => {}
            },
            'c' => {
                if inter.first() == Some(&b'>') {
                    self.reply.extend_from_slice(b"\x1b[>0;10;0c");
                } else if inter.is_empty() && raw(0) == 0 {
                    self.reply.extend_from_slice(b"\x1b[?62;c");
                }
            }
            'g' => match raw(0) {
                0 => {
                    let x = self.cx;
                    self.tabs[x] = false;
                }
                3 => self.tabs.iter_mut().for_each(|t| *t = false),
                _ => {}
            },
            's' if inter.is_empty() => self.save_cursor(),
            'u' if inter.is_empty() => self.restore_cursor(),
            _ => {}
        }
    }

    fn esc_dispatch(&mut self, inter: &[u8], _ignore: bool, byte: u8) {
        match (inter.first().copied(), byte) {
            (None, b'M') => self.reverse_index(),
            (None, b'D') => self.index(),
            (None, b'E') => {
                self.cx = 0;
                self.index();
            }
            (None, b'7') => self.save_cursor(),
            (None, b'8') => self.restore_cursor(),
            (None, b'c') => self.reset(),
            (None, b'H') => {
                let x = self.cx;
                self.tabs[x] = true;
            }
            (Some(b'('), b) => self.g0_gfx = b == b'0',
            (Some(b')'), b) => self.g1_gfx = b == b'0',
            (Some(b'#'), b'8') => {
                for r in 0..self.rows {
                    self.grid.row_mut(r).fill(Cell { ch: 'E', fg: 0, bg: 0, attrs: 0 });
                }
            }
            _ => {}
        }
    }

    fn osc_dispatch(&mut self, params: &[&[u8]], _bell: bool) {
        if params.len() >= 2 && (params[0] == b"0" || params[0] == b"2") {
            self.title = String::from_utf8_lossy(params[1]).into_owned();
        }
    }
}

pub struct Term {
    parser: Parser,
    st: State,
}

impl Term {
    pub fn new(rows: usize, cols: usize) -> Term {
        Term { parser: Parser::new(), st: State::new(rows.max(1), cols.max(1)) }
    }

    pub fn feed(&mut self, data: &[u8]) {
        for &b in data {
            self.parser.advance(&mut self.st, b);
        }
    }

    pub fn resize(&mut self, rows: usize, cols: usize) {
        self.st.resize(rows, cols);
    }

    pub fn rows(&self) -> usize {
        self.st.rows
    }
    pub fn cols(&self) -> usize {
        self.st.cols
    }
    pub fn scrollback_len(&self) -> usize {
        self.st.scrollback.len()
    }
    pub fn alt_screen(&self) -> bool {
        self.st.main_saved.is_some()
    }
    pub fn app_cursor(&self) -> bool {
        self.st.app_cursor
    }
    pub fn bracketed_paste(&self) -> bool {
        self.st.bracketed
    }
    pub fn title(&self) -> &str {
        &self.st.title
    }

    /// (row, col, visible)
    pub fn cursor(&self) -> (usize, usize, bool) {
        (self.st.cy, self.st.cx, self.st.cursor_visible)
    }

    /// Bytes the terminal wants to send back to the program (cursor position reports, ...).
    pub fn take_reply(&mut self) -> Vec<u8> {
        std::mem::take(&mut self.st.reply)
    }

    pub fn cell(&self, row: usize, col: usize) -> Cell {
        self.st.grid.row(row)[col]
    }

    /// Plain text of one screen row (trailing blanks trimmed); for tests and copy.
    pub fn row_text(&self, row: usize) -> String {
        let s: String = self.st.grid.row(row).iter().filter(|c| c.ch != '\0').map(|c| c.ch).collect();
        s.trim_end().to_string()
    }

    /// Fill `out` with 4 ints per visible cell: char, fg, bg, attrs. `offset` lines scrolled back.
    pub fn dump(&self, offset: usize, out: &mut [i32]) {
        let sb = self.st.scrollback.len();
        let offset = if self.st.main_saved.is_some() { 0 } else { offset.min(sb) };
        let (rows, cols) = (self.st.rows, self.st.cols);
        for r in 0..rows {
            let idx = sb - offset + r;
            let line: Option<&Vec<Cell>> = if idx < sb { self.st.scrollback.get(idx) } else { None };
            for c in 0..cols {
                let cell = match line {
                    Some(l) => l.get(c).copied().unwrap_or(BLANK),
                    None if idx >= sb => self.st.grid.row(idx - sb)[c],
                    None => BLANK,
                };
                let o = (r * cols + c) * 4;
                if o + 3 < out.len() {
                    out[o] = cell.ch as i32;
                    out[o + 1] = cell.fg as i32;
                    out[o + 2] = cell.bg as i32;
                    out[o + 3] = cell.attrs as i32;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn term(rows: usize, cols: usize, input: &str) -> Term {
        let mut t = Term::new(rows, cols);
        t.feed(input.as_bytes());
        t
    }

    #[test]
    fn plain_text_and_newlines() {
        let t = term(3, 10, "hello\r\nworld");
        assert_eq!(t.row_text(0), "hello");
        assert_eq!(t.row_text(1), "world");
        assert_eq!(t.cursor(), (1, 5, true));
    }

    #[test]
    fn autowrap() {
        let t = term(3, 5, "abcdefg");
        assert_eq!(t.row_text(0), "abcde");
        assert_eq!(t.row_text(1), "fg");
    }

    #[test]
    fn scrolling_fills_scrollback() {
        let t = term(3, 4, "1\r\n2\r\n3\r\n4");
        assert_eq!(t.row_text(0), "2");
        assert_eq!(t.row_text(2), "4");
        assert_eq!(t.scrollback_len(), 1);
        let mut out = vec![0i32; 3 * 4 * 4];
        t.dump(1, &mut out);
        assert_eq!(out[0], '1' as i32, "scrolled back one line shows the old first line");
        t.dump(0, &mut out);
        assert_eq!(out[0], '2' as i32);
    }

    #[test]
    fn colors_and_attributes() {
        let t = term(2, 20, "\x1b[1;31mR\x1b[0mn\x1b[38;2;1;2;3mT\x1b[48;5;200mB\x1b[39;49mD\x1b[38:2::9:8:7mC");
        assert_eq!((t.cell(0, 0).fg, t.cell(0, 0).attrs), (idx_color(1), BOLD));
        assert_eq!((t.cell(0, 1).fg, t.cell(0, 1).attrs), (0, 0));
        assert_eq!(t.cell(0, 2).fg, rgb_color(1, 2, 3));
        assert_eq!(t.cell(0, 3).bg, idx_color(200));
        assert_eq!((t.cell(0, 4).fg, t.cell(0, 4).bg), (0, 0));
        assert_eq!(t.cell(0, 5).fg, rgb_color(9, 8, 7));
    }

    #[test]
    fn strikethrough_sets_only_its_own_bit() {
        let t = term(1, 4, "\x1b[1m\x1b[9mS\x1b[29mN");
        assert_eq!(t.cell(0, 0).attrs, BOLD | STRIKE);
        assert_eq!(t.cell(0, 1).attrs, BOLD);
    }

    #[test]
    fn bright_colors() {
        let t = term(1, 4, "\x1b[92mG\x1b[104mB");
        assert_eq!(t.cell(0, 0).fg, idx_color(10));
        assert_eq!(t.cell(0, 1).bg, idx_color(12));
    }

    #[test]
    fn cursor_addressing_and_erase() {
        let mut t = term(4, 10, "AAAAAAAAAA\r\nBBBBBBBBBB\x1b[2;4H");
        assert_eq!(t.cursor(), (1, 3, true));
        t.feed(b"\x1b[K");
        assert_eq!(t.row_text(1), "BBB");
        t.feed(b"\x1b[2;1H\x1b[1J");
        assert_eq!(t.row_text(0), "");
        assert_eq!(t.row_text(1), " BB", "ED 1 also erases the cursor cell");
        t.feed(b"\x1b[2J");
        assert_eq!(t.row_text(1), "");
    }

    #[test]
    fn insert_delete_chars_and_lines() {
        let mut t = term(4, 6, "abcdef\x1b[1;3H\x1b[2P");
        assert_eq!(t.row_text(0), "abef");
        t.feed(b"\x1b[2@");
        assert_eq!(t.row_text(0), "ab  ef");
        let mut t2 = term(3, 3, "a\r\nb\r\nc\x1b[2;1H\x1b[L");
        assert_eq!((t2.row_text(1), t2.row_text(2)), ("".into(), "b".into()));
        t2.feed(b"\x1b[M");
        assert_eq!(t2.row_text(1), "b");
    }

    #[test]
    fn scroll_region() {
        let t = term(5, 3, "a\r\nb\r\nc\r\nd\r\ne\x1b[2;4r\x1b[4;1H\n");
        assert_eq!(t.row_text(0), "a");
        assert_eq!(t.row_text(1), "c");
        assert_eq!(t.row_text(3), "");
        assert_eq!(t.row_text(4), "e");
        assert_eq!(t.scrollback_len(), 0, "a partial region never feeds the scrollback");
    }

    #[test]
    fn alternate_screen_restores_main() {
        let mut t = term(3, 10, "main\x1b[?1049h");
        assert!(t.alt_screen());
        t.feed(b"\x1b[2J\x1b[Halt");
        assert_eq!(t.row_text(0), "alt");
        t.feed(b"\x1b[?1049l");
        assert!(!t.alt_screen());
        assert_eq!(t.row_text(0), "main");
        assert_eq!(t.cursor().1, 4);
    }

    #[test]
    fn wide_characters_take_two_cells() {
        let t = term(2, 6, "你a");
        assert_eq!(t.cell(0, 0).ch, '你');
        assert!(t.cell(0, 0).attrs & WIDE != 0);
        assert_eq!(t.cell(0, 1).ch, '\0');
        assert_eq!(t.cell(0, 2).ch, 'a');
        assert_eq!(t.row_text(0), "你a");
    }

    #[test]
    fn wide_char_wraps_instead_of_splitting() {
        let t = term(2, 3, "ab你");
        assert_eq!(t.row_text(0), "ab");
        assert_eq!(t.row_text(1), "你");
    }

    #[test]
    fn replies_to_status_queries() {
        let mut t = term(5, 10, "\x1b[3;4H\x1b[6n");
        assert_eq!(t.take_reply(), b"\x1b[3;4R");
        t.feed(b"\x1b[5n\x1b[c");
        assert_eq!(t.take_reply(), b"\x1b[0n\x1b[?62;c");
        assert!(t.take_reply().is_empty());
    }

    #[test]
    fn line_drawing_charset() {
        let t = term(1, 4, "\x1b(0lqk\x1b(Bq");
        assert_eq!(t.row_text(0), "┌─┐q");
    }

    #[test]
    fn modes_and_title() {
        let mut t = term(2, 5, "\x1b[?25l\x1b[?1h\x1b[?2004h\x1b]0;my title\x07");
        assert!(!t.cursor().2);
        assert!(t.app_cursor() && t.bracketed_paste());
        assert_eq!(t.title(), "my title");
        t.feed(b"\x1b[?25h\x1b[?1l");
        assert!(t.cursor().2 && !t.app_cursor());
    }

    #[test]
    fn resize_keeps_content_and_cursor_visible() {
        let mut t = term(4, 6, "a\r\nb\r\nc\r\nd");
        t.resize(2, 4);
        assert_eq!(t.rows(), 2);
        assert_eq!(t.row_text(1), "d");
        assert_eq!(t.cursor().0, 1);
        assert_eq!(t.scrollback_len(), 2);
        t.resize(5, 8);
        assert_eq!((t.rows(), t.cols()), (5, 8));
    }

    #[test]
    fn tabs_and_backspace() {
        let t = term(1, 20, "a\tb\x08c");
        assert_eq!(t.cell(0, 8).ch, 'c');
        assert_eq!(t.cell(0, 0).ch, 'a');
    }

    #[test]
    fn garbage_never_panics() {
        let mut t = Term::new(5, 7);
        let mut x: u32 = 12345;
        let mut data = Vec::new();
        for _ in 0..20000 {
            x = x.wrapping_mul(1103515245).wrapping_add(12345);
            data.push((x >> 16) as u8);
        }
        t.feed(&data);
        t.resize(3, 3);
        t.feed(&data);
        let mut out = vec![0; 3 * 3 * 4];
        t.dump(2, &mut out);
    }
}
