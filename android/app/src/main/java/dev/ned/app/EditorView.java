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
import android.widget.OverScroller;

/** Text view that draws straight from the Rust buffer; no TextView/EditText involved. */
final class EditorView extends View {
    interface Listener {
        void onChanged();
        void onSaveRequested();
        void onFindRequested();
    }

    private static final int SEL = 0xFF45475A, BG = 0xFF1E1E2E, FG = 0xFFCDD6F4, CURLINE = 0xFF262637, CURSOR = 0xFFF5E0DC;
    private static final int GUTTER_BG = 0xFF181825, GUTTER_FG = 0xFF6C7086;
    // index = span kind (0 = plain)
    private static final int[] KIND_COLORS = {
        FG, 0xFFCBA6F7, 0xFFA6E3A1, 0xFF6C7086, 0xFFFAB387, 0xFFF9E2AF, 0xFF89B4FA
    };

    Listener listener;
    private long h;
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint();
    private final float lineH, baseOff, density;
    private float gutterW, offX, offY, maxLineW;
    private int composing;
    private boolean selecting;
    private SelMenu menu;
    private int dragging = -1;                  // 0: start handle, 1: end handle
    private int[] fixed = new int[2];           // the end that stays put while a handle moves
    private final float handleR;
    /** Toggled by the on-screen Shift button: arrow keys extend the selection while true. */
    boolean shiftSticky;
    private final GestureDetector gestures;
    private final OverScroller scroller;

    EditorView(Context ctx) {
        super(ctx);
        density = ctx.getResources().getDisplayMetrics().density;
        setFocusable(true);
        setFocusableInTouchMode(true);
        text.setTypeface(Fonts.mono(ctx));
        text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14, ctx.getResources().getDisplayMetrics()));
        Paint.FontMetrics fm = text.getFontMetrics();
        lineH = fm.descent - fm.ascent + dp(3);
        baseOff = -fm.ascent + dp(1.5f);
        handleR = dp(9);
        menu = new SelMenu(this, new String[]{"Cut", "Copy", "Paste", "Select all", "Undo"}, new SelMenu.Host() {
            @Override public void rect(android.graphics.Rect out) { selectionRect(out); }
            @Override public void item(int i) { menuItem(i); }
        });
        scroller = new OverScroller(ctx);
        gestures = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) {
                scroller.forceFinished(true);
                return true;
            }
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                offX += dx;
                offY += dy;
                clampScroll();
                invalidate();
                menu.moved();
                return true;
            }
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                scroller.fling((int) offX, (int) offY, (int) -vx, (int) -vy, 0, (int) maxX(), 0, (int) maxY());
                postInvalidateOnAnimation();
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                if (h == 0) return;
                int[] hit = hit(e.getX(), e.getY());
                Native.selectWord(h, hit[0], hit[1]);
                selecting = true;
                composing = 0;
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                changed();
                menu.show();
            }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                requestFocus();
                placeCursor(e.getX(), e.getY());
                InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(EditorView.this, 0);
                return true;
            }
        });
    }

    private float dp(float v) {
        return v * density;
    }

    void setHandle(long handle) {
        h = handle;
        composing = 0;
        selecting = false;
        maxLineW = 0;
        scroller.forceFinished(true);
        invalidate();
    }

    float offX() { return offX; }
    float offY() { return offY; }

    void setOffsets(float x, float y) {
        offX = x;
        offY = y;
        invalidate();
    }

    // ---- public editing API (used by the activity and the soft keyboard) ----

    void resetView() {
        offX = 0;
        offY = 0;
        maxLineW = 0;
        composing = 0;
        invalidate();
    }

    void typeText(String s) {
        if (h == 0 || s.isEmpty()) return;
        if (s.codePointCount(0, s.length()) == 1 && s.charAt(0) != '\n' && s.charAt(0) != '\r') {
            Native.typeChar(h, s.codePointAt(0));       // brackets and quotes pair up, closers are typed over
            changed();
            return;
        }
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r') {
                if (run.length() > 0) { Native.insert(h, run.toString()); run.setLength(0); }
                if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                Native.newline(h);
            } else {
                run.append(c);
            }
        }
        if (run.length() > 0) Native.insert(h, run.toString());
        changed();
    }

    void doUndo() { if (h != 0) { Native.undo(h); composing = 0; changed(); } }
    void doRedo() { if (h != 0) { Native.redo(h); composing = 0; changed(); } }
    void doMove(int dir) { doMove(dir, shiftSticky); }
    void doMove(int dir, boolean extend) { if (h != 0) { composing = 0; Native.move(h, dir, extend); changed(); } }
    void gotoLine(int line, int col) {
        if (h == 0) return;
        composing = 0;
        Native.setCursor(h, line, col, false);
        changed();
    }
    void doBackspace() { if (h != 0) { Native.backspace(h); changed(); } }
    void doDelete() { if (h != 0) { Native.deleteFwd(h); changed(); } }

    /** Pixel position of a {line, col} point: x of the caret, y of the bottom of the line. */
    private float[] pointOf(int line, int col) {
        String s = Native.line(h, line);
        if (s == null) s = "";
        float x = gutterW + dp(6) - offX + text.measureText(s, 0, cpToIndex(s, 0, col));
        return new float[]{x, (line + 1) * lineH - offY};
    }

    private void selectionRect(android.graphics.Rect out) {
        int[] sel = h == 0 ? null : Native.selection(h);
        if (sel == null || sel.length != 4) {
            out.set(0, 0, 1, 1);
            return;
        }
        float[] a = pointOf(sel[0], sel[1]), b = pointOf(sel[2], sel[3]);
        float left = sel[0] == sel[2] ? Math.min(a[0], b[0]) : gutterW;
        float right = sel[0] == sel[2] ? Math.max(a[0], b[0]) : getWidth();
        out.set((int) left, (int) (a[1] - lineH), (int) right, (int) (b[1] + handleR * 3));
        out.intersect(0, 0, getWidth(), getHeight());
    }

    private void menuItem(int i) {
        switch (i) {
            case 0: cut(); menu.finish(); break;
            case 1:
                copy();
                if (h != 0) Native.setCursor(h, Native.cursorLine(h), Native.cursorCol(h), false);
                menu.finish();
                changed();
                break;
            case 2: paste(); menu.finish(); break;
            case 3: selectAll(); menu.show(); break;
            default: doUndo(); menu.finish(); break;
        }
    }

    private void changed() {
        if (menu.active()) {
            if (hasSelection()) menu.moved(); else menu.finish();
        }
        ensureCursorVisible();
        invalidate();
        if (listener != null) listener.onChanged();
    }

    private void dropComposing() {
        for (; composing > 0; composing--) Native.backspace(h);
    }

    // ---- scrolling ----

    private float maxY() {
        return Math.max(0, Native.lineCount(h) * lineH + lineH * 2 - getHeight());
    }

    private float maxX() {
        return Math.max(0, maxLineW - (getWidth() - gutterW - dp(6)) + dp(48));
    }

    private void clampScroll() {
        offX = Math.max(0, Math.min(offX, maxX()));
        offY = Math.max(0, Math.min(offY, maxY()));
    }

    @Override public void computeScroll() {
        if (scroller.computeScrollOffset()) {
            offX = scroller.getCurrX();
            offY = scroller.getCurrY();
            clampScroll();
            postInvalidateOnAnimation();
        }
    }

    private void ensureCursorVisible() {
        if (h == 0 || getHeight() == 0) return;
        int line = Native.cursorLine(h);
        float top = line * lineH;
        if (top < offY) offY = top;
        else if (top + lineH > offY + getHeight()) offY = top + lineH - getHeight();
        String s = Native.line(h, line);
        float cx = text.measureText(s, 0, cpToIndex(s, 0, Native.cursorCol(h)));
        float view = getWidth() - gutterW - dp(6);
        if (cx < offX) offX = Math.max(0, cx - dp(24));
        else if (cx + dp(8) > offX + view) offX = cx + dp(8) - view;
        maxLineW = Math.max(maxLineW, text.measureText(s));
        clampScroll();
    }

    /** Maps a touch point to {line, column in code points}. */
    private int[] hit(float x, float y) {
        int n = Native.lineCount(h);
        int line = Math.max(0, Math.min(n - 1, (int) ((y + offY) / lineH)));
        String s = Native.line(h, line);
        float tx = x - (gutterW + dp(6)) + offX;
        int idx = 0;
        if (tx > 0) {
            idx = text.breakText(s, true, tx, null);
            if (idx < s.length()) {
                int next = idx + Character.charCount(s.codePointAt(idx));
                float w0 = text.measureText(s, 0, idx), w1 = text.measureText(s, 0, next);
                if (tx - w0 > w1 - tx) idx = next;
            }
        }
        return new int[]{line, s.codePointCount(0, idx)};
    }

    private void placeCursor(float x, float y) {
        if (h == 0) return;
        composing = 0;
        int[] p = hit(x, y);
        Native.setCursor(h, p[0], p[1], false);
        changed();
    }

    // ---- clipboard / selection / search ----

    boolean hasSelection() {
        return h != 0 && Native.selection(h).length == 4;
    }

    String selectedText() {
        return h == 0 ? "" : Native.selectedText(h);
    }

    void selectAll() {
        if (h != 0) { composing = 0; Native.selectAll(h); changed(); }
    }

    void copy() {
        String t = selectedText();
        if (t.isEmpty()) return;
        ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("ned", t));
    }

    void cut() {
        if (!hasSelection()) return;
        copy();
        doBackspace();
    }

    void paste() {
        ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return;
        CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(getContext());
        if (t != null) { composing = 0; typeText(t.toString()); }
    }

    boolean find(String q, boolean forward, boolean matchCase) {
        if (h == 0) return false;
        composing = 0;
        boolean ok = Native.find(h, q, forward, matchCase);
        changed();
        return ok;
    }

    boolean replaceCurrent(String q, String r, boolean matchCase) {
        if (h == 0) return false;
        boolean ok = Native.replaceCurrent(h, q, r, matchCase);
        changed();
        return ok;
    }

    int replaceAll(String q, String r, boolean matchCase) {
        if (h == 0) return 0;
        int n = Native.replaceAll(h, q, r, matchCase);
        changed();
        return n;
    }

    // ---- drawing ----

    /** UTF-16 index reached by advancing `cps` code points from `idx`. */
    private static int cpToIndex(String s, int idx, int cps) {
        int len = s.length();
        while (cps > 0 && idx < len) {
            idx += Character.charCount(s.codePointAt(idx));
            cps--;
        }
        return idx;
    }

    private void drawStyledLine(Canvas c, String s, int[] sp, float x, float y) {
        int len = s.length();
        if (sp == null || sp.length < 3) {
            text.setColor(FG);
            c.drawText(s, 0, len, x, y, text);
            return;
        }
        int pos = 0, cpPos = 0;
        float cx = x;
        for (int t = 0; t + 2 < sp.length; t += 3) {
            int a = sp[t], b = sp[t + 1], kind = sp[t + 2];
            if (a < cpPos) continue;
            int ua = cpToIndex(s, pos, a - cpPos);
            if (ua > pos) {
                text.setColor(FG);
                c.drawText(s, pos, ua, cx, y, text);
                cx += text.measureText(s, pos, ua);
            }
            int ub = cpToIndex(s, ua, b - a);
            text.setColor(KIND_COLORS[Math.max(0, Math.min(kind, KIND_COLORS.length - 1))]);
            c.drawText(s, ua, ub, cx, y, text);
            cx += text.measureText(s, ua, ub);
            pos = ub;
            cpPos = b;
        }
        if (pos < len) {
            text.setColor(FG);
            c.drawText(s, pos, len, cx, y, text);
        }
    }

    @Override protected void onDraw(Canvas c) {
        c.drawColor(BG);
        if (h == 0) return;
        int n = Native.lineCount(h);
        text.setTextAlign(Paint.Align.LEFT);
        gutterW = text.measureText("0") * Math.max(3, Integer.toString(n).length()) + dp(16);
        int first = Math.max(0, (int) (offY / lineH));
        int last = Math.min(n - 1, (int) ((offY + getHeight()) / lineH));
        int curLine = Native.cursorLine(h), curCol = Native.cursorCol(h);
        float left = gutterW + dp(6);

        c.save();
        c.clipRect(gutterW, 0, getWidth(), getHeight());
        float cy = curLine * lineH - offY;
        fill.setColor(CURLINE);
        c.drawRect(gutterW, cy, getWidth(), cy + lineH, fill);
        int[] sel = Native.selection(h);
        for (int i = first; i <= last; i++) {
            String s = Native.line(h, i);
            if (s == null) s = "";
            float top = i * lineH - offY;
            if (sel != null && sel.length == 4 && i >= sel[0] && i <= sel[2]) {
                int ia = i == sel[0] ? cpToIndex(s, 0, sel[1]) : 0;
                int ib = i == sel[2] ? cpToIndex(s, 0, sel[3]) : s.length();
                float x0 = left - offX + text.measureText(s, 0, ia);
                float x1 = left - offX + text.measureText(s, 0, ib) + (i < sel[2] ? dp(6) : 0);
                fill.setColor(SEL);
                c.drawRect(x0, top, x1, top + lineH, fill);
            }
            drawStyledLine(c, s, Native.spans(h, i), left - offX, top + baseOff);
            if (i == curLine) {
                float cx = left - offX + text.measureText(s, 0, cpToIndex(s, 0, curCol));
                fill.setColor(CURSOR);
                c.drawRect(cx, top + dp(1), cx + dp(2), top + lineH - dp(1), fill);
            }
        }
        c.restore();

        if (sel != null && sel.length == 4) {
            float[] a = pointOf(sel[0], sel[1]), b = pointOf(sel[2], sel[3]);
            if (a[0] >= gutterW - 1) SelMenu.drawHandle(c, fill, a[0], a[1], handleR);
            if (b[0] >= gutterW - 1) SelMenu.drawHandle(c, fill, b[0], b[1], handleR);
        }

        fill.setColor(GUTTER_BG);
        c.drawRect(0, 0, gutterW, getHeight(), fill);
        text.setTextAlign(Paint.Align.RIGHT);
        for (int i = first; i <= last; i++) {
            text.setColor(i == curLine ? FG : GUTTER_FG);
            c.drawText(Integer.toString(i + 1), gutterW - dp(8), i * lineH - offY + baseOff, text);
        }
        text.setTextAlign(Paint.Align.LEFT);
    }

    @Override protected void onSizeChanged(int w, int hh, int ow, int oh) {
        super.onSizeChanged(w, hh, ow, oh);
        ensureCursorVisible();
    }

    /** 0 / 1 when the touch is on the start / end handle of the current selection, else -1. */
    private int handleAt(float x, float y) {
        int[] sel = h == 0 ? null : Native.selection(h);
        if (sel == null || sel.length != 4) return -1;
        float[] a = pointOf(sel[0], sel[1]), b = pointOf(sel[2], sel[3]);
        float reach = dp(26);
        float da = dist(x, y, a[0], a[1] + handleR * 1.5f), db = dist(x, y, b[0], b[1] + handleR * 1.5f);
        if (Math.min(da, db) > reach) return -1;
        if (da == db) return 1;
        if (da < db) {
            fixed[0] = sel[2];
            fixed[1] = sel[3];
            return 0;
        }
        fixed[0] = sel[0];
        fixed[1] = sel[1];
        return 1;
    }

    private static float dist(float x0, float y0, float x1, float y1) {
        return (float) Math.hypot(x0 - x1, y0 - y1);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN && h != 0) {
            dragging = handleAt(e.getX(), e.getY());
            if (dragging == 1 && hasSelection()) {
                int[] sel = Native.selection(h);
                fixed[0] = sel[0];
                fixed[1] = sel[1];
            }
            if (dragging >= 0) menu.hideWhileDragging();
        }
        if (dragging >= 0 && h != 0) {
            if (act == MotionEvent.ACTION_MOVE) {
                // the finger sits below the handle, so aim a little above it
                int[] p = hit(e.getX(), e.getY() - handleR * 2.5f);
                Native.setCursor(h, fixed[0], fixed[1], false);
                Native.setCursor(h, p[0], p[1], true);
                changed();
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                dragging = -1;
                menu.unhide();
            }
            return true;
        }
        gestures.onTouchEvent(e);
        if (selecting && h != 0) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_MOVE) {
                if (e.getY() < lineH) offY -= dp(10);
                else if (e.getY() > getHeight() - lineH) offY += dp(10);
                clampScroll();
                int[] p = hit(e.getX(), e.getY());
                Native.setCursor(h, p[0], p[1], true);
                changed();
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                selecting = false;
            }
        }
        return true;
    }

    // ---- keyboards ----

    @Override public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override public InputConnection onCreateInputConnection(EditorInfo out) {
        out.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        return new Conn(this);
    }

    private static final class Conn extends BaseInputConnection {
        private final EditorView v;

        Conn(EditorView v) {
            super(v, false);
            this.v = v;
        }

        @Override public boolean commitText(CharSequence t, int newCursor) {
            v.dropComposing();
            v.typeText(t.toString());
            return true;
        }

        @Override public boolean setComposingText(CharSequence t, int newCursor) {
            v.dropComposing();
            String s = t.toString();
            v.typeText(s);
            v.composing = s.indexOf('\n') >= 0 ? 0 : s.codePointCount(0, s.length());
            return true;
        }

        @Override public boolean finishComposingText() {
            v.composing = 0;
            return true;
        }

        @Override public boolean deleteSurroundingText(int before, int after) {
            v.composing = 0;
            for (int i = 0; i < before; i++) Native.backspace(v.h);
            for (int i = 0; i < after; i++) Native.deleteFwd(v.h);
            v.changed();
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
            v.typeText("\n");
            return true;
        }
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (h == 0) return super.onKeyDown(code, e);
        if (e.isCtrlPressed()) {
            switch (code) {
                case KeyEvent.KEYCODE_Z:
                    if (e.isShiftPressed()) doRedo(); else doUndo();
                    return true;
                case KeyEvent.KEYCODE_Y: doRedo(); return true;
                case KeyEvent.KEYCODE_A: selectAll(); return true;
                case KeyEvent.KEYCODE_C: copy(); return true;
                case KeyEvent.KEYCODE_X: cut(); return true;
                case KeyEvent.KEYCODE_V: paste(); return true;
                case KeyEvent.KEYCODE_F:
                    if (listener != null) listener.onFindRequested();
                    return true;
                case KeyEvent.KEYCODE_S:
                    if (listener != null) listener.onSaveRequested();
                    return true;
                case KeyEvent.KEYCODE_MOVE_HOME: doMove(6); return true;
                case KeyEvent.KEYCODE_MOVE_END: doMove(7); return true;
                default: break;
            }
        }
        switch (code) {
            case KeyEvent.KEYCODE_DEL: composing = 0; doBackspace(); return true;
            case KeyEvent.KEYCODE_FORWARD_DEL: doDelete(); return true;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: composing = 0; typeText("\n"); return true;
            case KeyEvent.KEYCODE_TAB: typeText("    "); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: doMove(0, e.isShiftPressed() || shiftSticky); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: doMove(1, e.isShiftPressed() || shiftSticky); return true;
            case KeyEvent.KEYCODE_DPAD_UP: doMove(2, e.isShiftPressed() || shiftSticky); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: doMove(3, e.isShiftPressed() || shiftSticky); return true;
            case KeyEvent.KEYCODE_MOVE_HOME: doMove(4, e.isShiftPressed() || shiftSticky); return true;
            case KeyEvent.KEYCODE_MOVE_END: doMove(5, e.isShiftPressed() || shiftSticky); return true;
            default: break;
        }
        if (!e.isCtrlPressed() && !e.isAltPressed()) {
            int u = e.getUnicodeChar();
            if (u > 0) {
                composing = 0;
                typeText(new String(Character.toChars(u)));
                return true;
            }
        }
        return super.onKeyDown(code, e);
    }
}
