package dev.ned.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

/** Terminal tabs on top, the emulator in the middle, special keys at the bottom. */
public final class TerminalActivity extends Activity {
    private static final int PANEL = 0xFF181825, BTN = 0xFF313244, BTN_FG = 0xFFCDD6F4, ON = 0xFF7F5FB5;
    private static final int TAB_ON = 0xFF1E1E2E, TAB_OFF = 0xFF11111B;

    private TerminalView tv;
    private LinearLayout tabRow;
    private HorizontalScrollView tabScroll;
    private Button ctrlBtn, altBtn;
    private TerminalSession current;
    private float fontSp;
    private final Runnable observer = this::refreshTabs;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!Linux.installed(this)) {
            Toast.makeText(this, "Install the Linux system first", Toast.LENGTH_LONG).show();
            startActivity(new Intent(this, LinuxActivity.class));
            finish();
            return;
        }
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        getWindow().setStatusBarColor(PANEL);
        getWindow().setNavigationBarColor(PANEL);
        fontSp = getSharedPreferences("linux", Context.MODE_PRIVATE).getFloat("fontSp", 13f);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PANEL);

        tabRow = new LinearLayout(this);
        tabScroll = scroller(tabRow);
        root.addView(tabScroll);

        tv = new TerminalView(this);
        tv.setTextSizeSp(fontSp);
        tv.zoomListener = sp -> {
            fontSp = sp;
            getSharedPreferences("linux", Context.MODE_PRIVATE).edit().putFloat("fontSp", sp).apply();
        };
        tv.modifierListener = this::updateModifierButtons;
        root.addView(tv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout r1 = new LinearLayout(this);
        key(r1, "Esc", () -> tv.send("\u001b"));
        key(r1, "Tab", () -> tv.send("\t"));
        ctrlBtn = key(r1, "Ctrl", () -> {
            tv.ctrl = !tv.ctrl;
            updateModifierButtons();
        });
        altBtn = key(r1, "Alt", () -> {
            tv.alt = !tv.alt;
            updateModifierButtons();
        });
        key(r1, "◀", () -> tv.sendKeyCode(KeyEvent.KEYCODE_DPAD_LEFT));
        key(r1, "▲", () -> tv.sendKeyCode(KeyEvent.KEYCODE_DPAD_UP));
        key(r1, "▼", () -> tv.sendKeyCode(KeyEvent.KEYCODE_DPAD_DOWN));
        key(r1, "▶", () -> tv.sendKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT));
        key(r1, "Home", () -> tv.sendKeyCode(KeyEvent.KEYCODE_MOVE_HOME));
        key(r1, "End", () -> tv.sendKeyCode(KeyEvent.KEYCODE_MOVE_END));
        key(r1, "PgUp", () -> tv.sendKeyCode(KeyEvent.KEYCODE_PAGE_UP));
        key(r1, "PgDn", () -> tv.sendKeyCode(KeyEvent.KEYCODE_PAGE_DOWN));
        root.addView(scroller(r1));

        LinearLayout r2 = new LinearLayout(this);
        key(r2, "Copy", () -> tv.copySelection());
        key(r2, "Paste", () -> tv.paste());
        key(r2, "A-", () -> changeFont(-1));
        key(r2, "A+", () -> changeFont(1));
        String[] syms = {"-", "/", "|", "~", "\\", "_", "=", ":", ";", "\"", "'", "(", ")", "[", "]", "{", "}",
                "<", ">", "$", "&", "*", "#", "@", "!", "?", "`", "^", "%", "+", ".", ","};
        for (String s : syms) key(r2, s, () -> tv.send(s));
        root.addView(scroller(r2));

        setContentView(root);
        TerminalSession.observer = observer;
        if (TerminalSession.ALL.isEmpty()) {
            newSession();
        } else {
            current = TerminalSession.ALL.get(TerminalSession.ALL.size() - 1);
            refreshTabs();
        }
        runRequested(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        runRequested(i);
    }

    /** The editor's Run button: types the command into the current shell. */
    private void runRequested(Intent i) {
        String cmd = i == null ? null : i.getStringExtra("run");
        if (cmd == null || current == null) return;
        i.removeExtra("run");
        current.sendText(cmd + "\r");
    }

    @Override protected void onResume() {
        super.onResume();
        if (tv == null) return;
        TerminalSession.observer = observer;
        refreshTabs();
        tv.requestFocus();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (TerminalSession.observer == observer) TerminalSession.observer = null;
        if (tv != null) tv.setSession(null);     // sessions keep running in the background
    }

    // ---- UI helpers ----

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private HorizontalScrollView scroller(LinearLayout row) {
        row.setPadding(dp(4), dp(3), dp(4), dp(3));
        HorizontalScrollView sv = new HorizontalScrollView(this);
        sv.setHorizontalScrollBarEnabled(false);
        sv.setBackgroundColor(PANEL);
        sv.addView(row);
        return sv;
    }

    private Button key(LinearLayout row, String label, Runnable action) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(13);
        btn.setTextColor(BTN_FG);
        btn.setBackgroundColor(BTN);
        btn.setMinWidth(0);
        btn.setMinimumWidth(dp(40));
        btn.setMinHeight(0);
        btn.setMinimumHeight(dp(38));
        btn.setPadding(dp(10), 0, dp(10), 0);
        btn.setGravity(Gravity.CENTER);
        btn.setFocusable(false);                 // keep the keyboard attached to the terminal
        btn.setFocusableInTouchMode(false);
        btn.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        row.addView(btn, lp);
        return btn;
    }

    private void updateModifierButtons() {
        ctrlBtn.setBackgroundColor(tv.ctrl ? ON : BTN);
        altBtn.setBackgroundColor(tv.alt ? ON : BTN);
    }

    private void changeFont(int delta) {
        fontSp = Math.max(8f, Math.min(28f, fontSp + delta));
        getSharedPreferences("linux", Context.MODE_PRIVATE).edit().putFloat("fontSp", fontSp).apply();
        tv.setTextSizeSp(fontSp);
    }

    // ---- sessions ----

    private void newSession() {
        TerminalSession s = TerminalSession.create(this, tv.rows(), tv.cols());
        if (s == null) {
            Toast.makeText(this, "Cannot start shell: " + TerminalSession.lastError, Toast.LENGTH_LONG).show();
            if (TerminalSession.ALL.isEmpty()) finish();
            return;
        }
        current = s;
        refreshTabs();
    }

    private void closeSession(TerminalSession s) {
        s.close();      // the reader thread notices, removes the session and notifies the observer
    }

    private void refreshTabs() {
        if (tv == null) return;
        if (TerminalSession.ALL.isEmpty()) {
            finish();
            return;
        }
        if (current == null || !TerminalSession.ALL.contains(current)) {
            current = TerminalSession.ALL.get(TerminalSession.ALL.size() - 1);
        }
        tabRow.removeAllViews();
        for (TerminalSession s : new ArrayList<>(TerminalSession.ALL)) {
            LinearLayout tab = new LinearLayout(this);
            tab.setGravity(Gravity.CENTER_VERTICAL);
            tab.setBackgroundColor(s == current ? TAB_ON : TAB_OFF);
            TextView label = new TextView(this);
            label.setText(s.name);
            label.setTextSize(13);
            label.setTextColor(BTN_FG);
            label.setPadding(dp(12), dp(8), dp(6), dp(8));
            label.setOnClickListener(v -> {
                current = s;
                refreshTabs();
            });
            TextView close = new TextView(this);
            close.setText("✕");
            close.setTextSize(12);
            close.setTextColor(0xFF9399B2);
            close.setPadding(dp(6), dp(8), dp(12), dp(8));
            close.setOnClickListener(v -> closeSession(s));
            tab.addView(label);
            tab.addView(close);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(2), 0, dp(2), 0);
            tabRow.addView(tab, lp);
        }
        Button plus = new Button(this);
        plus.setText("+");
        plus.setAllCaps(false);
        plus.setTextColor(BTN_FG);
        plus.setBackgroundColor(BTN);
        plus.setMinWidth(0);
        plus.setMinimumWidth(dp(40));
        plus.setMinHeight(0);
        plus.setMinimumHeight(dp(36));
        plus.setFocusable(false);
        plus.setOnClickListener(v -> newSession());
        tabRow.addView(plus);
        if (tv.getTag() != current) {
            tv.setTag(current);
            tv.setSession(current);
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            tv.requestFocus();
            if (imm != null) imm.showSoftInput(tv, 0);
        }
    }
}
