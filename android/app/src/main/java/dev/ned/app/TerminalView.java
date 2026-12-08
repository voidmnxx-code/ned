package dev.ned.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.InputType;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

/** Draws a {@link TerminalSession}'s cell grid and turns touch and keyboard input into terminal bytes. */
final class TerminalView extends View implements TerminalSession.Listener {
    private static final int DEF_FG = 0xFFCDD6F4, DEF_BG = 0xFF1E1E2E, CURSOR = 0xAAF5E0DC, SELECTION = 0x554A90E2;
    private static final int[] ANSI = {
        0xFF45475A, 0xFFF38BA8, 0xFFA6E3A1, 0xFFF9E2AF, 0xFF89B4FA, 0xFFF5C2E7, 0xFF94E2D5, 0xFFBAC2DE,
        0xFF585B70, 0xFFF38BA8, 0xFFA6E3A1, 0xFFF9E2AF, 0xFF89B4FA, 0xFFF5C2E7, 0xFF94E2D5, 0xFFA6ADC8
    };
    // cell attribute bits (must match core/src/term.rs)
    private static final int BOLD = 1, DIM = 2, ITALIC = 4, UNDERLINE = 8, INVERSE = 16, STRIKE = 32, WIDE = 64;
    private static final int STYLE_MASK = BOLD | DIM | ITALIC | UNDERLINE | STRIKE;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint();
    private final Typeface mono;
    private boolean runsOk;             // true when ASCII advances are uniform, so whole runs may be drawn at once
    private final StringBuilder run = new StringBuilder();
    private final GestureDetector gestures;

    private float cellW, cellH, baseline;
    private TerminalSession session;
    private int rows = 24, cols = 80;
    private int[] cells = new int[rows * cols * 4];
    private int[] lastState = new int[7];
    private int offset;                 // lines scrolled back
    private float scrollAccum;
    private int composing;
    private int selA = -1, selB = -1;   // selected cells (row * cols + col)
    private final android.view.ScaleGestureDetector pinch;
    private SelMenu menu;
    private int dragging = -1;                  // 0: start handle, 1: end handle
    private int fixedCell;
    private float handleR;
    private float textSp = 13;
    /** Called with the new size when the user zooms with two fingers. */
    java.util.function.Consumer<Float> zoomListener;
    private boolean selecting;

    /** One-shot modifiers toggled by the on-screen Ctrl/Alt keys. */
    boolean ctrl, alt;
    Runnable modifierListener;

    TerminalView(Context ctx) {
        super(ctx);
        mono = Fonts.mono(ctx);
        setFocusable(true);
        setFocusableInTouchMode(true);
        handleR = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 9, getResources().getDisplayMetrics());
        menu = new SelMenu(this, new String[]{"Copy", "Paste", "Select all"}, new SelMenu.Host() {
            @Override public void rect(android.graphics.Rect out) { selectionRect(out); }
            @Override public void item(int i) { menuItem(i); }
        });
        setTextSizeSp(13);
        pinch = new android.view.ScaleGestureDetector(ctx, new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(android.view.ScaleGestureDetector d) {
                float sp = Math.max(8f, Math.min(28f, textSp * d.getScaleFactor()));
                if (Math.round(sp * 2) != Math.round(textSp * 2)) {
                    setTextSizeSp(sp);
                    if (zoomListener != null) zoomListener.accept(sp);
                    return true;
                }
                return false;       // keep accumulating until the size really changes
            }
        });
        gestures = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) {
                return true;
            }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                requestFocus();
                selA = selB = -1;
                InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(TerminalView.this, 0);
                invalidate();
                return true;
            }
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (selecting) return true;
                scrollAccum += dy;
                int lines = (int) (scrollAccum / cellH);
                if (lines != 0) {
                    scrollAccum -= lines * cellH;
                    scrollLines(lines);
                }
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                selA = selB = cellAt(e.getX(), e.getY());
                selecting = true;
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                invalidate();
            }
        });
    }

    // ---- sizing ----

    void setTextSizeSp(float sp) {
        textSp = sp;
        paint.setTypeface(mono);
        paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics()));
        Paint.FontMetrics fm = paint.getFontMetrics();
        cellW = paint.measureText("M");
        runsOk = Math.abs(paint.measureText("i") - cellW) < 0.5f && Math.abs(paint.measureText("W") - cellW) < 0.5f;
        cellH = (float) Math.ceil(fm.descent - fm.ascent);
        baseline = -fm.ascent;
        if (getWidth() > 0) onSizeChanged(getWidth(), getHeight(), getWidth(), getHeight());
    }

    int rows() { return rows; }
    int cols() { return cols; }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        int c = Math.max(2, (int) (w / cellW));
        int r = Math.max(2, (int) (h / cellH));
        if (c == cols && r == rows) return;
        cols = c;
        rows = r;
        cells = new int[rows * cols * 4];
        if (session != null) session.resize(rows, cols);
        invalidate();
    }

    void setSession(TerminalSession s) {
        if (session != null && session != s) session.listener = null;
        session = s;
        offset = 0;
        selA = selB = -1;
        composing = 0;
        if (s != null) {
            s.listener = this;
            s.resize(rows, cols);
        }
        invalidate();
    }

    @Override public void onScreenChanged() {
        invalidate();
    }

    // ---- drawing ----

    private static int resolve(int tagged, int dflt) {
        int tag = tagged >>> 24;
        if (tag == 1) return palette(tagged & 0xFF);
        if (tag == 2) return 0xFF000000 | (tagged & 0xFFFFFF);
        return dflt;
    }

    private static int palette(int i) {
        if (i < 16) return ANSI[i];
        if (i < 232) {
            int n = i - 16;
            int r = n / 36, g = (n / 6) % 6, b = n % 6;
            return 0xFF000000 | (lvl(r) << 16) | (lvl(g) << 8) | lvl(b);
        }
        int v = 8 + 10 * (i - 232);
        return 0xFF000000 | (v << 16) | (v << 8) | v;
    }

    private static int lvl(int v) {
        return v == 0 ? 0 : 55 + 40 * v;
    }

    private int fgOf(int r, int c) {
        int o = (r * cols + c) * 4;
        boolean inv = (cells[o + 3] & INVERSE) != 0;
        int col = inv ? resolve(cells[o + 2], DEF_BG) : resolve(cells[o + 1], DEF_FG);
        if ((cells[o + 3] & DIM) != 0) col = (col & 0x00FFFFFF) | 0x99000000;
        return col;
    }

    private int bgOf(int r, int c) {
        int o = (r * cols + c) * 4;
        boolean inv = (cells[o + 3] & INVERSE) != 0;
        return inv ? resolve(cells[o + 1], DEF_FG) : resolve(cells[o + 2], DEF_BG);
    }

    private void drawRun(Canvas cv, CharSequence text, int col, int row, int fg, int attrs, int cellsWide) {
        paint.setTypeface(mono);
        paint.setFakeBoldText((attrs & BOLD) != 0);
        paint.setTextSkewX((attrs & ITALIC) != 0 ? -0.2f : 0f);
        paint.setColor(fg);
        float x = col * cellW, y = row * cellH;
        cv.drawText(text, 0, text.length(), x, y + baseline, paint);
        if ((attrs & UNDERLINE) != 0) {
            fill.setColor(fg);
            cv.drawRect(x, y + baseline + 1, x + cellsWide * cellW, y + baseline + 2, fill);
        }
        if ((attrs & STRIKE) != 0) {
            fill.setColor(fg);
            float my = y + cellH / 2f;
            cv.drawRect(x, my, x + cellsWide * cellW, my + 1, fill);
        }
    }

    @Override protected void onDraw(Canvas cv) {
        cv.drawColor(DEF_BG);
        TerminalSession s = session;
        if (s == null) return;
        int[] st = s.snapshot(offset, cells);
        if (st == null) return;
        lastState = st;
        if (offset > st[3]) offset = st[3];

        for (int r = 0; r < rows; r++) {
            float y = r * cellH;
            int c0 = 0;
            while (c0 < cols) {
                int bg = bgOf(r, c0);
                int c1 = c0 + 1;
                while (c1 < cols && bgOf(r, c1) == bg) c1++;
                if (bg != DEF_BG) {
                    fill.setColor(bg);
                    cv.drawRect(c0 * cellW, y, c1 * cellW, y + cellH, fill);
                }
                c0 = c1;
            }
            if (selA >= 0) {
                int lo = Math.min(selA, selB), hi = Math.max(selA, selB);
                if (r >= lo / cols && r <= hi / cols) {
                    int from = r == lo / cols ? lo % cols : 0;
                    int to = r == hi / cols ? hi % cols + 1 : cols;
                    fill.setColor(SELECTION);
                    cv.drawRect(from * cellW, y, to * cellW, y + cellH, fill);
                }
            }
            int c = 0;
            while (c < cols) {
                int o = (r * cols + c) * 4;
                int ch = cells[o];
                if (ch == 0 || ch == ' ') {
                    c++;
                    continue;
                }
                int attrs = cells[o + 3];
                int fg = fgOf(r, c);
                if (runsOk && ch > 0x20 && ch < 0x7f) {
                    run.setLength(0);
                    run.append((char) ch);
                    int e = c + 1;
                    while (e < cols) {
                        int o2 = (r * cols + e) * 4;
                        int ch2 = cells[o2];
                        if (!(ch2 == ' ' || (ch2 > 0x20 && ch2 < 0x7f))) break;
                        if (fgOf(r, e) != fg || (cells[o2 + 3] & STYLE_MASK) != (attrs & STYLE_MASK)) break;
                        run.append((char) ch2);
                        e++;
                    }
                    int len = run.length();
                    while (len > 1 && run.charAt(len - 1) == ' ') len--;
                    run.setLength(len);
                    drawRun(cv, run, c, r, fg, attrs, len);
                    c = e;
                } else {
                    drawRun(cv, new String(Character.toChars(ch)), c, r, fg, attrs, (attrs & WIDE) != 0 ? 2 : 1);
                    c += (attrs & WIDE) != 0 ? 2 : 1;
                }
            }
        }
        if (offset == 0 && st[2] == 1 && st[0] < rows && st[1] < cols) {
            boolean wide = (cells[(st[0] * cols + st[1]) * 4 + 3] & WIDE) != 0;
            fill.setColor(CURSOR);
            cv.drawRect(st[1] * cellW, st[0] * cellH, (st[1] + (wide ? 2 : 1)) * cellW, (st[0] + 1) * cellH, fill);
        }
        if (selA >= 0) {
            int lo = Math.min(selA, selB), hi = Math.max(selA, selB);
            SelMenu.drawHandle(cv, fill, (lo % cols) * cellW, (lo / cols + 1) * cellH, handleR);
            SelMenu.drawHandle(cv, fill, (hi % cols + 1) * cellW, (hi / cols + 1) * cellH, handleR);
        } else if (menu.active()) {
            post(menu::finish);
        }
    }

    // ---- scrolling / selection ----

    private int rowAt(float y) {
        return Math.max(0, Math.min(rows - 1, (int) (y / cellH)));
    }

    private void selectionRect(android.graphics.Rect out) {
        if (selA < 0) {
            out.set(0, 0, 1, 1);
            return;
        }
        int lo = Math.min(selA, selB), hi = Math.max(selA, selB);
        boolean one = lo / cols == hi / cols;
        out.set((int) (one ? (lo % cols) * cellW : 0), (int) ((lo / cols) * cellH),
                (int) (one ? (hi % cols + 1) * cellW : getWidth()), (int) ((hi / cols + 1) * cellH + handleR * 3));
        out.intersect(0, 0, getWidth(), getHeight());
    }

    private void menuItem(int i) {
        if (i == 0) {
            copySelection();
            menu.finish();
        } else if (i == 1) {
            selA = selB = -1;
            paste();
            menu.finish();
            invalidate();
        } else {
            selA = 0;
            selB = rows * cols - 1;
            invalidate();
            menu.show();
        }
    }

    /** 0 / 1 when the touch is on the start / end handle, else -1; sets the cell that stays fixed. */
    private int handleAt(float x, float y) {
        if (selA < 0) return -1;
        int lo = Math.min(selA, selB), hi = Math.max(selA, selB);
        float sx = (lo % cols) * cellW, sy = (lo / cols + 1) * cellH + handleR * 1.5f;
        float ex = (hi % cols + 1) * cellW, ey = (hi / cols + 1) * cellH + handleR * 1.5f;
        float reach = handleR * 3;
        double ds = Math.hypot(x - sx, y - sy), de = Math.hypot(x - ex, y - ey);
        if (Math.min(ds, de) > reach) return -1;
        if (ds < de) {
            fixedCell = hi;
            return 0;
        }
        fixedCell = lo;
        return 1;
    }

    private int cellAt(float x, float y) {
        int c = Math.max(0, Math.min(cols - 1, (int) (x / cellW)));
        return rowAt(y) * cols + c;
    }

    private void scrollLines(int lines) {
        if (lastState[6] == 1) {            // alternate screen (less, vim...): swipes become arrow keys
            String key = (lastState[4] == 1 ? "\u001bO" : "\u001b[") + (lines > 0 ? "B" : "A");
            for (int i = 0; i < Math.min(Math.abs(lines), 10); i++) rawSend(key);
            return;
        }
        offset = Math.max(0, Math.min(lastState[3], offset - lines));
        invalidate();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        pinch.onTouchEvent(e);
        if (pinch.isInProgress() || e.getPointerCount() > 1) {
            selecting = false;
            return true;
        }
        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            dragging = handleAt(e.getX(), e.getY());
            if (dragging >= 0) menu.hideWhileDragging();
        }
        if (dragging >= 0) {
            if (act == MotionEvent.ACTION_MOVE) {
                selA = fixedCell;
                selB = cellAt(e.getX(), e.getY() - handleR * 2.5f);
                invalidate();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                dragging = -1;
                menu.unhide();
            }
            return true;
        }
        gestures.onTouchEvent(e);
        if (selecting) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_MOVE) {
                selB = cellAt(e.getX(), e.getY());
                invalidate();
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                selecting = false;
                if (selA >= 0) menu.show();
            }
        }
        return true;
    }

    String selectedText() {
        if (selA < 0) return "";
        StringBuilder sb = new StringBuilder();
        int lo = Math.min(selA, selB), hi = Math.max(selA, selB);
        for (int r = lo / cols; r <= hi / cols && r < rows; r++) {
            StringBuilder line = new StringBuilder();
            int from = r == lo / cols ? lo % cols : 0;
            int to = r == hi / cols ? hi % cols + 1 : cols;
            for (int c = from; c < to; c++) {
                int ch = cells[(r * cols + c) * 4];
                if (ch == 0) continue;
                line.appendCodePoint(ch);
            }
            int len = line.length();
            while (len > 0 && line.charAt(len - 1) == ' ') len--;
            sb.append(line, 0, len);
            if (r < hi / cols) sb.append('\n');
        }
        return sb.toString();
    }

    void copySelection() {
        String t = selectedText();
        if (t.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("ned", t));
        selA = selB = -1;
        invalidate();
    }

    void paste() {
        ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return;
        CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(getContext());
        if (t != null && session != null) {
            offset = 0;
            session.paste(t.toString());
        }
    }

    // ---- sending input ----

    private void rawSend(String s) {
        if (session != null) session.sendText(s);
    }

    private void clearModifiers() {
        if (ctrl || alt) {
            ctrl = false;
            alt = false;
            if (modifierListener != null) modifierListener.run();
        }
    }

    private static int controlChar(int c) {
        if (c >= 'a' && c <= 'z') return c - 'a' + 1;
        if (c >= 'A' && c <= 'Z') return c - 'A' + 1;
        switch (c) {
            case ' ': case '@': return 0;
            case '[': return 27;
            case '\\': return 28;
            case ']': return 29;
            case '^': return 30;
            case '_': return 31;
            case '?': return 127;
            default: return -1;
        }
    }

    /** Text typed by the user, with the on-screen Ctrl/Alt applied to a single character. */
    void send(String s) {
        if (s.isEmpty() || session == null) return;
        offset = 0;
        selA = selB = -1;
        if ((ctrl || alt) && s.codePointCount(0, s.length()) == 1) {
            String out = s;
            if (ctrl) {
                int cc = controlChar(s.codePointAt(0));
                if (cc >= 0) out = String.valueOf((char) cc);
            }
            if (alt) out = "\u001b" + out;
            clearModifiers();
            rawSend(out);
        } else {
            rawSend(s);
        }
    }

    private String keySequence(int code, boolean shift, boolean ctrlOn, boolean altOn) {
        int mod = 1 + (shift ? 1 : 0) + (altOn ? 2 : 0) + (ctrlOn ? 4 : 0);
        boolean app = lastState[4] == 1;
        switch (code) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return "\r";
            case KeyEvent.KEYCODE_DEL: return altOn ? "\u001b\u007f" : "\u007f";
            case KeyEvent.KEYCODE_FORWARD_DEL: return "\u001b[3~";
            case KeyEvent.KEYCODE_TAB: return shift ? "\u001b[Z" : "\t";
            case KeyEvent.KEYCODE_ESCAPE: return "\u001b";
            case KeyEvent.KEYCODE_DPAD_UP: return arrow('A', mod, app);
            case KeyEvent.KEYCODE_DPAD_DOWN: return arrow('B', mod, app);
            case KeyEvent.KEYCODE_DPAD_RIGHT: return arrow('C', mod, app);
            case KeyEvent.KEYCODE_DPAD_LEFT: return arrow('D', mod, app);
            case KeyEvent.KEYCODE_MOVE_HOME: return arrow('H', mod, app);
            case KeyEvent.KEYCODE_MOVE_END: return arrow('F', mod, app);
            case KeyEvent.KEYCODE_PAGE_UP: return "\u001b[5~";
            case KeyEvent.KEYCODE_PAGE_DOWN: return "\u001b[6~";
            case KeyEvent.KEYCODE_INSERT: return "\u001b[2~";
            case KeyEvent.KEYCODE_F1: return "\u001bOP";
            case KeyEvent.KEYCODE_F2: return "\u001bOQ";
            case KeyEvent.KEYCODE_F3: return "\u001bOR";
            case KeyEvent.KEYCODE_F4: return "\u001bOS";
            case KeyEvent.KEYCODE_F5: return "\u001b[15~";
            case KeyEvent.KEYCODE_F6: return "\u001b[17~";
            case KeyEvent.KEYCODE_F7: return "\u001b[18~";
            case KeyEvent.KEYCODE_F8: return "\u001b[19~";
            case KeyEvent.KEYCODE_F9: return "\u001b[20~";
            case KeyEvent.KEYCODE_F10: return "\u001b[21~";
            case KeyEvent.KEYCODE_F11: return "\u001b[23~";
            case KeyEvent.KEYCODE_F12: return "\u001b[24~";
            default: return null;
        }
    }

    private static String arrow(char letter, int mod, boolean app) {
        if (mod > 1) return "\u001b[1;" + mod + letter;
        return (app ? "\u001bO" : "\u001b[") + letter;
    }

    /** Used by the on-screen special keys (arrows, Home, End, PageUp...). */
    void sendKeyCode(int code) {
        String seq = keySequence(code, false, ctrl, alt);
        clearModifiers();
        if (seq != null) {
            offset = 0;
            rawSend(seq);
        }
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (session == null) return super.onKeyDown(code, e);
        boolean ctrlOn = e.isCtrlPressed() || ctrl;
        boolean altOn = e.isAltPressed() || alt;
        String seq = keySequence(code, e.isShiftPressed(), ctrlOn, altOn);
        if (seq != null) {
            offset = 0;
            selA = selB = -1;
            clearModifiers();
            rawSend(seq);
            return true;
        }
        int u = e.getUnicodeChar(e.getMetaState() & ~(KeyEvent.META_CTRL_MASK | KeyEvent.META_ALT_MASK));
        if (u > 0) {
            boolean wasCtrl = ctrl, wasAlt = alt;
            ctrl = ctrlOn;
            alt = altOn;
            send(new String(Character.toChars(u)));
            if (!wasCtrl && !wasAlt) clearModifiers();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    // ---- soft keyboard ----

    @Override public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo out) {
        out.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        return new Conn(this);
    }

    private void replaceComposing(String text, boolean stillComposing) {
        if (composing > 0) {
            StringBuilder dels = new StringBuilder();
            for (int i = 0; i < composing; i++) dels.append('\u007f');
            rawSend(dels.toString());
        }
        composing = 0;
        if (text.isEmpty()) return;
        if (text.indexOf('\n') >= 0) text = text.replace('\n', '\r');
        send(text);
        if (stillComposing && text.indexOf('\r') < 0) composing = text.codePointCount(0, text.length());
    }

    private static final class Conn extends BaseInputConnection {
        private final TerminalView v;

        Conn(TerminalView v) {
            super(v, false);
            this.v = v;
        }

        @Override public boolean commitText(CharSequence t, int newCursor) {
            v.replaceComposing(t.toString(), false);
            return true;
        }

        @Override public boolean setComposingText(CharSequence t, int newCursor) {
            v.replaceComposing(t.toString(), true);
            return true;
        }

        @Override public boolean finishComposingText() {
            v.composing = 0;
            return true;
        }

        @Override public boolean deleteSurroundingText(int before, int after) {
            v.composing = 0;
            StringBuilder dels = new StringBuilder();
            for (int i = 0; i < before; i++) dels.append('\u007f');
            v.rawSend(dels.toString());
            return true;
        }

        @Override public boolean deleteSurroundingTextInCodePoints(int before, int after) {
            return deleteSurroundingText(before, after);
        }

        @Override public boolean sendKeyEvent(KeyEvent e) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) v.onKeyDown(e.getKeyCode(), e);
            return true;
        }

        @Override public boolean performEditorAction(int action) {
            v.rawSend("\r");
            return true;
        }
    }
}
