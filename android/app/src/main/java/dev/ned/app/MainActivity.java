package dev.ned.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity implements EditorView.Listener, ProjectPanel.Host {
    private static final int REQ_OPEN = 1, REQ_SAVE = 2, REQ_TREE = 3;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int PANEL = 0xFF181825, BTN = 0xFF313244, BTN_FG = 0xFFCDD6F4;
    private static final int TAB_ON = 0xFF1E1E2E, TAB_OFF = 0xFF11111B, SHIFT_ON = 0xFF7F5FB5;

    /** One open file = one Rust editor instance. */
    private static final class Doc {
        long h;
        Uri uri;
        String name;
        boolean crlf;
        int savedVersion;
        float sx, sy;
        java.util.Set<String> words;
        int wordsVersion = -1;
        LinearLayout tab;
        TextView label;

        boolean dirty() {
            return Native.version(h) != savedVersion;
        }
    }

    private final List<Doc> docs = new ArrayList<>();
    private Doc cur;
    private Doc pendingSave;
    private EditorView ev;
    private TextView status;
    private LinearLayout tabRow;
    private HorizontalScrollView tabScroll;
    private ProjectPanel panel;
    private OutputPanel output;
    private LinearLayout sugRow;
    private HorizontalScrollView sugScroll;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable sugTask = this::refreshSuggestions;
    private String lastRun;
    private LinearLayout findBar;
    private EditText findField, replaceField;
    private CheckBox caseBox;
    private Button shiftBtn;
    private boolean discarded;

    // ---------------------------------------------------------------- lifecycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        getWindow().setStatusBarColor(PANEL);
        getWindow().setNavigationBarColor(PANEL);

        ev = new EditorView(this);
        ev.listener = this;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PANEL);

        LinearLayout top = new LinearLayout(this);
        addButton(top, "New", v -> newDocument("untitled.txt", null, "", false, false));
        addButton(top, "Open", v -> openDoc());
        addButton(top, "Files", v -> togglePanel());
        addButton(top, "Workspace", v -> {
            File w = Linux.workspace(this);
            if (w == null) {
                Toast.makeText(this, "Workspace folder unavailable", Toast.LENGTH_LONG).show();
                return;
            }
            panel.setLocal(w);
            panel.setVisibility(View.VISIBLE);
        });
        addButton(top, "Run", v -> run());
        addButton(top, "Git", v -> gitMenu());
        addButton(top, "Symbols", v -> showSymbols());
        addButton(top, "Def", v -> goToDefinition());
        addButton(top, "Terminal", v -> startActivity(new Intent(this, TerminalActivity.class)));
        addButton(top, "Linux", v -> startActivity(new Intent(this, LinuxActivity.class)));
        addButton(top, "Save", v -> save());
        addButton(top, "Undo", v -> ev.doUndo());
        addButton(top, "Redo", v -> ev.doRedo());
        addButton(top, "Find", v -> toggleFind());
        addButton(top, "All", v -> ev.selectAll());
        addButton(top, "Copy", v -> ev.copy());
        addButton(top, "Cut", v -> ev.cut());
        addButton(top, "Paste", v -> ev.paste());
        root.addView(scroller(top));

        tabRow = new LinearLayout(this);
        tabScroll = scroller(tabRow);
        root.addView(tabScroll);

        root.addView(buildFindBar());

        FrameLayout body = new FrameLayout(this);
        body.addView(ev, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        panel = new ProjectPanel(this, this);
        panel.setVisibility(View.GONE);
        panel.setElevation(dp(8));
        body.addView(panel, new FrameLayout.LayoutParams(dp(290), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));
        sugRow = new LinearLayout(this);
        sugScroll = scroller(sugRow);
        sugScroll.setVisibility(View.GONE);
        sugScroll.setElevation(dp(6));
        body.addView(sugScroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        output = new OutputPanel(this, new OutputPanel.Host() {
            @Override public void openAt(File file, int line, int col) {
                openUri(Uri.fromFile(file));
                if (cur != null && Uri.fromFile(file).equals(cur.uri)) ev.gotoLine(line - 1, col - 1);
            }

            @Override public void runInTerminal() {
                if (lastRun == null) return;
                Intent i = new Intent(MainActivity.this, TerminalActivity.class);
                i.putExtra("run", "clear; " + lastRun);
                startActivity(i);
            }
        });
        output.setVisibility(View.GONE);
        root.addView(output, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));

        LinearLayout keys = new LinearLayout(this);
        addButton(keys, "◀", v -> ev.doMove(0));
        addButton(keys, "▶", v -> ev.doMove(1));
        addButton(keys, "▲", v -> ev.doMove(2));
        addButton(keys, "▼", v -> ev.doMove(3));
        shiftBtn = addButton(keys, "Shift", v -> {
            ev.shiftSticky = !ev.shiftSticky;
            shiftBtn.setBackgroundColor(ev.shiftSticky ? SHIFT_ON : BTN);
        });
        addButton(keys, "Home", v -> ev.doMove(4));
        addButton(keys, "End", v -> ev.doMove(5));
        addButton(keys, "Tab", v -> ev.typeText("    "));
        String[] syms = {"{", "}", "(", ")", "[", "]", ";", ":", "\"", "'", "=", "<", ">", "/", "\\", "|",
                "&", "!", "#", "_", "-", "+", "*", "$", "%", "?", "~", "`", "@", "^", ".", ","};
        for (String s : syms) addButton(keys, s, v -> ev.typeText(s));
        root.addView(scroller(keys));

        status = new TextView(this);
        status.setTextColor(0xFF9399B2);
        status.setTextSize(12);
        status.setSingleLine(true);
        status.setPadding(dp(10), dp(4), dp(10), dp(6));
        root.addView(status);

        setContentView(root);

        restoreSession();
        Intent in = getIntent();
        if (in != null && in.getData() != null
                && (Intent.ACTION_VIEW.equals(in.getAction()) || Intent.ACTION_EDIT.equals(in.getAction()))) {
            openUri(in.getData());
        }
        if (docs.isEmpty()) newDocument("untitled.txt", null, "", false, false);
    }

    @Override protected void onStop() {
        super.onStop();
        if (!discarded) saveSession();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (isFinishing()) {
            ev.setHandle(0);
            for (Doc d : docs) Native.free(d.h);
            docs.clear();
        }
    }

    @Override public void onBackPressed() {
        if (panel.getVisibility() == View.VISIBLE) {
            panel.setVisibility(View.GONE);
            return;
        }
        int dirty = 0;
        for (Doc d : docs) if (d.dirty()) dirty++;
        if (dirty == 0) {
            super.onBackPressed();
            return;
        }
        new AlertDialog.Builder(this)
                .setMessage("Discard unsaved changes in " + dirty + " file(s)?")
                .setPositiveButton("Discard", (d, w) -> {
                    discarded = true;
                    clearSession();
                    finish();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------------------------------------------------------- UI helpers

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

    private Button addButton(LinearLayout row, String label, View.OnClickListener l) {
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
        btn.setPadding(dp(12), 0, dp(12), 0);
        btn.setGravity(Gravity.CENTER);
        btn.setFocusable(false);                 // keep the keyboard attached to the editor
        btn.setFocusableInTouchMode(false);
        btn.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        row.addView(btn, lp);
        return btn;
    }

    private void togglePanel() {
        panel.setVisibility(panel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
    }

    // ---------------------------------------------------------------- find / replace

    private EditText field(String hint) {
        EditText t = new EditText(this);
        t.setHint(hint);
        t.setHintTextColor(0xFF6C7086);
        t.setTextColor(BTN_FG);
        t.setTextSize(14);
        t.setSingleLine(true);
        t.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        t.setBackgroundColor(0xFF11111B);
        t.setPadding(dp(8), dp(6), dp(8), dp(6));
        return t;
    }

    private View buildFindBar() {
        findBar = new LinearLayout(this);
        findBar.setOrientation(LinearLayout.VERTICAL);
        findBar.setPadding(dp(4), dp(3), dp(4), dp(3));
        findBar.setBackgroundColor(PANEL);
        findBar.setVisibility(View.GONE);

        LinearLayout r1 = new LinearLayout(this);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        findField = field("Find");
        r1.addView(findField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        addButton(r1, "◀", v -> runFind(false));
        addButton(r1, "▶", v -> runFind(true));
        caseBox = new CheckBox(this);
        caseBox.setText("Aa");
        caseBox.setTextColor(BTN_FG);
        r1.addView(caseBox);
        addButton(r1, "✕", v -> toggleFind());
        findBar.addView(r1);

        LinearLayout r2 = new LinearLayout(this);
        r2.setGravity(Gravity.CENTER_VERTICAL);
        replaceField = field("Replace with");
        r2.addView(replaceField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        addButton(r2, "Replace", v -> {
            String q = findField.getText().toString();
            if (!q.isEmpty() && ev.replaceCurrent(q, replaceField.getText().toString(), caseBox.isChecked())) updateStatus();
        });
        addButton(r2, "All", v -> {
            String q = findField.getText().toString();
            if (q.isEmpty()) return;
            int n = ev.replaceAll(q, replaceField.getText().toString(), caseBox.isChecked());
            Toast.makeText(this, n + " replaced", Toast.LENGTH_SHORT).show();
        });
        findBar.addView(r2);
        return findBar;
    }

    private void runFind(boolean forward) {
        String q = findField.getText().toString();
        if (q.isEmpty()) return;
        if (!ev.find(q, forward, caseBox.isChecked())) {
            Toast.makeText(this, "Not found", Toast.LENGTH_SHORT).show();
        }
    }

    private void toggleFind() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (findBar.getVisibility() == View.VISIBLE) {
            findBar.setVisibility(View.GONE);
            ev.requestFocus();
            return;
        }
        findBar.setVisibility(View.VISIBLE);
        String sel = ev.selectedText();
        if (!sel.isEmpty() && sel.indexOf('\n') < 0) findField.setText(sel);
        findField.requestFocus();
        findField.selectAll();
        if (imm != null) imm.showSoftInput(findField, 0);
    }

    @Override public void onFindRequested() {
        if (findBar.getVisibility() != View.VISIBLE) toggleFind();
    }

    // ---------------------------------------------------------------- documents and tabs

    private static String extOf(String n) {
        int dot = n.lastIndexOf('.');
        return dot < 0 ? "" : n.substring(dot + 1);
    }

    private String tabText(Doc d) {
        return (d.dirty() ? "● " : "") + d.name;
    }

    private void newDocument(String name, Uri uri, String text, boolean crlf, boolean unsaved) {
        Doc d = new Doc();
        d.h = Native.create();
        d.uri = uri;
        d.name = name;
        d.crlf = crlf;
        Native.setText(d.h, text, extOf(name));
        d.savedVersion = unsaved ? Native.version(d.h) - 1 : Native.version(d.h);
        d.tab = new LinearLayout(this);
        d.tab.setGravity(Gravity.CENTER_VERTICAL);
        d.label = new TextView(this);
        d.label.setTextSize(13);
        d.label.setTextColor(BTN_FG);
        d.label.setSingleLine(true);
        d.label.setPadding(dp(12), dp(8), dp(6), dp(8));
        d.label.setText(tabText(d));
        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextSize(12);
        close.setTextColor(0xFF9399B2);
        close.setPadding(dp(6), dp(8), dp(12), dp(8));
        d.tab.addView(d.label);
        d.tab.addView(close);
        d.label.setOnClickListener(v -> switchTo(d));
        close.setOnClickListener(v -> closeDoc(d));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        tabRow.addView(d.tab, lp);
        docs.add(d);
        switchTo(d);
    }

    private void switchTo(Doc d) {
        if (cur != null) {
            cur.sx = ev.offX();
            cur.sy = ev.offY();
        }
        cur = d;
        ev.setHandle(d.h);
        ev.setOffsets(d.sx, d.sy);
        for (Doc x : docs) x.tab.setBackgroundColor(x == d ? TAB_ON : TAB_OFF);
        tabScroll.post(() -> tabScroll.smoothScrollTo(Math.max(0, d.tab.getLeft() - dp(40)), 0));
        updateStatus();
    }

    private void closeDoc(Doc d) {
        if (d.dirty()) {
            new AlertDialog.Builder(this)
                    .setMessage("Discard unsaved changes in " + d.name + "?")
                    .setPositiveButton("Discard", (x, w) -> removeDoc(d))
                    .setNegativeButton("Cancel", null)
                    .show();
        } else {
            removeDoc(d);
        }
    }

    private void removeDoc(Doc d) {
        int i = docs.indexOf(d);
        if (i < 0) return;
        docs.remove(i);
        tabRow.removeView(d.tab);
        if (docs.isEmpty()) {
            cur = null;
            ev.setHandle(0);
            Native.free(d.h);
            newDocument("untitled.txt", null, "", false, false);
            return;
        }
        if (d == cur) {
            cur = null;
            switchTo(docs.get(Math.min(i, docs.size() - 1)));
        }
        Native.free(d.h);
    }

    private void updateLabel(Doc d) {
        d.label.setText(tabText(d));
    }

    private void updateStatus() {
        if (cur == null) return;
        updateLabel(cur);
        status.setText(cur.name + "    Ln " + (Native.cursorLine(cur.h) + 1) + ", Col " + (Native.cursorCol(cur.h) + 1)
                + "    " + Native.lineCount(cur.h) + " lines");
    }

    @Override public void onChanged() {
        updateStatus();
        ui.removeCallbacks(sugTask);
        ui.postDelayed(sugTask, 120);
    }

    // ---------------------------------------------------------------- word completion

    private static final java.util.regex.Pattern WORD = java.util.regex.Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]{2,}");

    private java.util.Set<String> wordsOf(Doc d) {
        int v = Native.version(d.h);
        if (d.words == null || d.wordsVersion != v) {
            java.util.Set<String> set = new java.util.HashSet<>();
            String t = Native.getText(d.h);
            if (t != null && t.length() < 400_000) {
                java.util.regex.Matcher m = WORD.matcher(t);
                while (m.find() && set.size() < 20_000) set.add(m.group());
            }
            d.words = set;
            d.wordsVersion = v;
        }
        return d.words;
    }

    private void refreshSuggestions() {
        sugRow.removeAllViews();
        sugScroll.setVisibility(View.GONE);
        if (cur == null) return;
        String line = Native.line(cur.h, Native.cursorLine(cur.h));
        int col = Math.min(Native.cursorCol(cur.h), line.length());
        if (col < line.length() && isIdent(line.charAt(col))) return;      // cursor is inside a word
        int a = col;
        while (a > 0 && isIdent(line.charAt(a - 1))) a--;
        final String prefix = line.substring(a, col);
        if (prefix.length() < 2) return;
        java.util.Set<String> all = new java.util.HashSet<>();
        for (Doc d : docs) all.addAll(wordsOf(d));
        List<String> found = new ArrayList<>();
        String low = prefix.toLowerCase(java.util.Locale.ROOT);
        for (String w : all) {
            if (!w.equals(prefix) && w.regionMatches(true, 0, prefix, 0, prefix.length()) && w.length() > prefix.length()) found.add(w);
        }
        java.util.Collections.sort(found, (x, y) -> {
            boolean xs = x.startsWith(prefix), ys = y.startsWith(prefix);
            if (xs != ys) return xs ? -1 : 1;
            if (x.length() != y.length()) return x.length() - y.length();
            return x.compareTo(y);
        });
        for (int i = 0; i < Math.min(found.size(), 10); i++) {
            final String w = found.get(i);
            addButton(sugRow, w, v -> {
                ev.typeText(w.substring(prefix.length()));
                ev.requestFocus();
            });
        }
        sugScroll.setVisibility(found.isEmpty() ? View.GONE : View.VISIBLE);
        sugScroll.scrollTo(0, 0);
    }

    @Override public void onSaveRequested() {
        save();
    }

    // ---------------------------------------------------------------- file IO

    private void openDoc() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_OPEN);
    }

    @Override public void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_TREE);
    }

    // ---------------------------------------------------------------- symbols and go to definition

    /** Each entry: {line, kind, name}. */
    private static List<String[]> outline(String text, String name) {
        List<String[]> out = new ArrayList<>();
        String s = Native.outline(text, extOf(name));
        if (s == null) return out;
        for (String l : s.split("\n")) {
            String[] p = l.split("\t", 3);
            if (p.length == 3) out.add(p);
        }
        return out;
    }

    private void showSymbols() {
        if (cur == null) return;
        final List<String[]> syms = outline(Native.getText(cur.h), cur.name);
        if (syms.isEmpty()) {
            Toast.makeText(this, "No symbols found in " + cur.name, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[syms.size()];
        for (int i = 0; i < labels.length; i++) {
            String[] s = syms.get(i);
            labels[i] = s[1] + "  " + s[2] + "   :" + (Integer.parseInt(s[0]) + 1);
        }
        new AlertDialog.Builder(this).setTitle("Symbols in " + cur.name).setItems(labels, (d, i) ->
                ev.gotoLine(Integer.parseInt(syms.get(i)[0]), 0)).show();
    }

    private String wordAtCursor() {
        if (cur == null) return "";
        String line = Native.line(cur.h, Native.cursorLine(cur.h));
        int col = Math.min(Native.cursorCol(cur.h), line.length());
        int a = col, b = col;
        while (a > 0 && isIdent(line.charAt(a - 1))) a--;
        while (b < line.length() && isIdent(line.charAt(b))) b++;
        return line.substring(a, b);
    }

    private static boolean isIdent(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /** A place a symbol is defined: either an open tab or a workspace file. */
    private static final class Hit {
        Doc doc;
        File file;
        int line;
        String label;
    }

    private void goToDefinition() {
        final String word = wordAtCursor();
        if (word.isEmpty()) {
            Toast.makeText(this, "Put the cursor on a name first", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<Hit> hits = new ArrayList<>();
        final java.util.Set<String> seen = new java.util.HashSet<>();
        for (Doc d : docs) {
            for (String[] s : outline(Native.getText(d.h), d.name)) {
                if (s[2].equals(word)) {
                    Hit h = new Hit();
                    h.doc = d;
                    h.line = Integer.parseInt(s[0]);
                    h.label = s[1] + "  " + d.name + ":" + (h.line + 1);
                    hits.add(h);
                }
            }
            if (d.uri != null && "file".equals(d.uri.getScheme())) seen.add(d.uri.getPath());
        }
        final File ws = Linux.workspace(this);
        new Thread(() -> {
            if (ws != null) scanWorkspace(ws, ws, word, seen, hits, new int[]{0});
            runOnUiThread(() -> showHits(word, hits));
        }).start();
    }

    private void scanWorkspace(File root, File dir, String word, java.util.Set<String> skip, List<Hit> hits, int[] budget) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (budget[0] > 1500) return;
            String n = f.getName();
            if (f.isDirectory()) {
                if (n.startsWith(".") || n.equals("node_modules") || n.equals("target") || n.equals("build")) continue;
                scanWorkspace(root, f, word, skip, hits, budget);
            } else if (!skip.contains(f.getAbsolutePath()) && f.length() < 512 * 1024 && !extOf(n).isEmpty()) {
                budget[0]++;
                try {
                    byte[] b = new byte[(int) f.length()];
                    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                        int off = 0;
                        while (off < b.length) {
                            int k = in.read(b, off, b.length - off);
                            if (k < 0) break;
                            off += k;
                        }
                    }
                    String text = new String(b, StandardCharsets.UTF_8);
                    if (!text.contains(word)) continue;
                    for (String[] s : outline(text, n)) {
                        if (s[2].equals(word)) {
                            Hit h = new Hit();
                            h.file = f;
                            h.line = Integer.parseInt(s[0]);
                            h.label = s[1] + "  " + f.getAbsolutePath().substring(root.getAbsolutePath().length() + 1) + ":" + (h.line + 1);
                            synchronized (hits) { hits.add(h); }
                        }
                    }
                } catch (IOException ignored) {
                    // unreadable file: skip
                }
            }
        }
    }

    private void jump(Hit h) {
        if (h.doc != null) {
            switchTo(h.doc);
        } else {
            openUri(Uri.fromFile(h.file));
        }
        ev.gotoLine(h.line, 0);
    }

    private void showHits(String word, List<Hit> hits) {
        if (hits.isEmpty()) {
            Toast.makeText(this, "No definition of " + word + " found", Toast.LENGTH_SHORT).show();
        } else if (hits.size() == 1) {
            jump(hits.get(0));
        } else {
            String[] labels = new String[hits.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = hits.get(i).label;
            new AlertDialog.Builder(this).setTitle("Definitions of " + word).setItems(labels, (d, i) -> jump(hits.get(i))).show();
        }
    }

    // ---------------------------------------------------------------- Git (runs in the output panel)

    private static final String NEED_GIT = "{ command -v git >/dev/null || apk add git; }";

    private File gitDir() {
        File w = Linux.workspace(this);
        if (cur != null && cur.uri != null && "file".equals(cur.uri.getScheme()) && w != null
                && cur.uri.getPath().startsWith(w.getAbsolutePath() + "/")) {
            return new File(cur.uri.getPath()).getParentFile();
        }
        return w;
    }

    private void gitRun(String label, String args) {
        File dir = gitDir();
        File w = Linux.workspace(this);
        if (dir == null || w == null) return;
        if (!Linux.installed(this)) {
            startActivity(new Intent(this, LinuxActivity.class));
            return;
        }
        for (Doc d : docs) if (d.uri != null && d.dirty() && "file".equals(d.uri.getScheme())) write(d, d.uri);
        String guest = "/workspace" + dir.getAbsolutePath().substring(w.getAbsolutePath().length());
        lastRun = "cd " + RunCommand.q(guest) + " && " + args;
        output.run(label, NEED_GIT + " && " + lastRun, dir);
    }

    private void ask(String title, String hint, boolean secret, java.util.function.Consumer<String> ok) {
        EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setHint(hint);
        if (secret) et.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(this).setTitle(title).setView(et)
                .setPositiveButton("OK", (d, w) -> {
                    String s = et.getText().toString().trim();
                    if (!s.isEmpty()) ok.accept(s);
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void gitMenu() {
        String[] items = {"Status", "Diff", "Log", "Commit all...", "Pull", "Push", "Clone...", "Init",
                "Name, email and token..."};
        new AlertDialog.Builder(this).setTitle("Git").setItems(items, (d, which) -> {
            switch (which) {
                case 0: gitRun("git status", "git status"); break;
                case 1: gitRun("git diff", "git --no-pager diff"); break;
                case 2: gitRun("git log", "git --no-pager log --oneline -n 30"); break;
                case 3:
                    ask("Commit message", "message", false, m -> gitRun("git commit",
                            "git add -A && git commit -m " + RunCommand.q(m)));
                    break;
                case 4: gitRun("git pull", "git pull"); break;
                case 5: gitRun("git push", "git push"); break;
                case 6:
                    ask("Repository URL", "https://github.com/user/repo", false, u -> gitRun("git clone",
                            "git clone " + RunCommand.q(u)));
                    break;
                case 7: gitRun("git init", "git init"); break;
                default: gitIdentity(); break;
            }
        }).show();
    }

    /** Stores name, email and a GitHub token (https credentials) inside the Linux home. */
    private void gitIdentity() {
        ask("Your name", "Jane Doe", false, name -> ask("Your email", "you@example.com", false, mail ->
                ask("GitHub user name", "user", false, user -> ask("GitHub token (leave a letter to skip)", "ghp_...", true, tok -> {
                    String script = "git config --global user.name " + RunCommand.q(name)
                            + " && git config --global user.email " + RunCommand.q(mail);
                    if (tok.length() > 3) {
                        script += " && git config --global credential.helper store"
                                + " && printf 'https://%s:%s@github.com\\n' " + RunCommand.q(user) + " " + RunCommand.q(tok)
                                + " > ~/.git-credentials && chmod 600 ~/.git-credentials";
                    }
                    script += " && git config --global --list | grep -v password";
                    lastRun = null;
                    output.run("git identity", NEED_GIT + " && " + script, Linux.workspace(this));
                }))));
    }

    /** Saves the current file and runs it in a Linux terminal (the file must live in the workspace). */
    private void run() {
        if (cur == null) return;
        File w = Linux.workspace(this);
        if (cur.uri == null || w == null || !"file".equals(cur.uri.getScheme())
                || !cur.uri.getPath().startsWith(w.getAbsolutePath() + "/")) {
            Toast.makeText(this, "Open or create the file from Workspace to run it", Toast.LENGTH_LONG).show();
            return;
        }
        if (!Linux.installed(this)) {
            startActivity(new Intent(this, LinuxActivity.class));
            return;
        }
        write(cur, cur.uri);
        String rel = cur.uri.getPath().substring(w.getAbsolutePath().length());
        String cmd = RunCommand.build("/workspace" + rel);
        if (cmd == null) {
            Toast.makeText(this, "No runner for this file type", Toast.LENGTH_LONG).show();
            return;
        }
        lastRun = cmd;
        output.run(cur.name, cmd, new File(cur.uri.getPath()).getParentFile());
    }

    private void save() {
        if (cur == null) return;
        if (cur.uri == null) {
            pendingSave = cur;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TITLE, cur.name);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_SAVE);
        } else {
            write(cur, cur.uri);
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(u,
                    data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        } catch (Exception ignored) {
            // not every provider supports persistable grants
        }
        if (req == REQ_OPEN) {
            openUri(u);
        } else if (req == REQ_TREE) {
            panel.setTree(u);
            panel.setVisibility(View.VISIBLE);
        } else if (req == REQ_SAVE && pendingSave != null && docs.contains(pendingSave)) {
            pendingSave.uri = u;
            pendingSave.name = displayName(u);
            write(pendingSave, u);
            pendingSave = null;
        }
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {
            // fall through
        }
        String seg = u.getLastPathSegment();
        return seg == null ? "untitled.txt" : seg;
    }

    private byte[] readAll(Uri u) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) throw new IOException("cannot open");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_BYTES) throw new IOException("file is larger than 8 MB");
            }
            return out.toByteArray();
        }
    }

    /** Opens a file in a tab (or switches to it when it is already open). */
    private void openUri(Uri u) {
        for (Doc d : docs) {
            if (u.equals(d.uri)) {
                switchTo(d);
                panel.setVisibility(View.GONE);
                return;
            }
        }
        try {
            byte[] bytes = readAll(u);
            for (int i = 0; i < Math.min(bytes.length, 8000); i++) {
                if (bytes[i] == 0) {
                    Toast.makeText(this, "Binary file - not opened", Toast.LENGTH_LONG).show();
                    return;
                }
            }
            String s = new String(bytes, StandardCharsets.UTF_8);
            // the empty untitled tab we start with is replaced by the first real file
            Doc empty = null;
            if (docs.size() == 1 && docs.get(0).uri == null && !docs.get(0).dirty()
                    && Native.lineCount(docs.get(0).h) == 1 && Native.line(docs.get(0).h, 0).isEmpty()) {
                empty = docs.get(0);
            }
            newDocument(displayName(u), u, s, s.contains("\r\n"), false);
            if (empty != null) removeDoc(empty);
            panel.setVisibility(View.GONE);
        } catch (Exception e) {
            Toast.makeText(this, "Open failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void write(Doc d, Uri u) {
        try (OutputStream os = getContentResolver().openOutputStream(u, "wt")) {
            if (os == null) throw new IOException("cannot open");
            String s = Native.getText(d.h);
            if (d.crlf) s = s.replace("\n", "\r\n");
            os.write(s.getBytes(StandardCharsets.UTF_8));
            d.savedVersion = Native.version(d.h);
            updateLabel(d);
            if (d == cur) updateStatus();
            Toast.makeText(this, "Saved " + d.name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------- ProjectPanel.Host

    @Override public void openFile(Uri uri) {
        openUri(uri);
    }

    @Override public void fileRenamed(Uri oldUri, Uri newUri, String newName) {
        for (Doc d : docs) {
            if (oldUri.equals(d.uri)) {
                d.uri = newUri;
                d.name = newName;
                updateLabel(d);
            }
        }
        updateStatus();
    }

    @Override public void fileDeleted(Uri uri) {
        for (Doc d : new ArrayList<>(docs)) {
            if (uri.equals(d.uri)) removeDoc(d);
        }
    }

    // ---------------------------------------------------------------- session (survives the process being killed)

    private File draftFile(int i) {
        return new File(getFilesDir(), "draft_" + i + ".txt");
    }

    private void clearSession() {
        File[] old = getFilesDir().listFiles((dir, n) -> n.startsWith("draft_"));
        if (old != null) for (File f : old) f.delete();
        getSharedPreferences("ned", Context.MODE_PRIVATE).edit().clear().apply();
    }

    private void saveSession() {
        try {
            clearSession();
            JSONArray arr = new JSONArray();
            for (int i = 0; i < docs.size(); i++) {
                Doc d = docs.get(i);
                boolean dirty = d.dirty();
                if (!dirty && d.uri == null) continue;      // empty untitled: nothing worth keeping
                JSONObject o = new JSONObject();
                o.put("uri", d.uri == null ? "" : d.uri.toString());
                o.put("name", d.name);
                o.put("crlf", d.crlf);
                o.put("dirty", dirty);
                o.put("draft", i);
                if (dirty) {
                    try (FileOutputStream f = new FileOutputStream(draftFile(i))) {
                        f.write(Native.getText(d.h).getBytes(StandardCharsets.UTF_8));
                    }
                }
                o.put("active", d == cur);
                arr.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("docs", arr);
            root.put("tree", panel.treeUri() == null ? "" : panel.treeUri().toString());
            getSharedPreferences("ned", Context.MODE_PRIVATE).edit().putString("session", root.toString()).apply();
        } catch (Exception ignored) {
            // best effort
        }
    }

    private void restoreSession() {
        String json = getSharedPreferences("ned", Context.MODE_PRIVATE).getString("session", null);
        if (json == null) return;
        try {
            JSONObject root = new JSONObject(json);
            String tree = root.optString("tree", "");
            if (!tree.isEmpty()) {
                try {
                    panel.setTree(Uri.parse(tree));
                } catch (Exception ignored) {
                    // folder permission may be gone
                }
            }
            JSONArray arr = root.getJSONArray("docs");
            Doc active = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String us = o.optString("uri", "");
                Uri u = us.isEmpty() ? null : Uri.parse(us);
                String name = o.optString("name", "untitled.txt");
                boolean crlf = o.optBoolean("crlf", false);
                String text;
                boolean unsaved = o.optBoolean("dirty", false);
                if (unsaved) {
                    File f = draftFile(o.optInt("draft", i));
                    if (!f.exists()) continue;
                    byte[] raw = new byte[(int) Math.min(f.length(), MAX_BYTES)];
                    try (FileInputStream fi = new FileInputStream(f)) {
                        int off = 0, n;
                        while (off < raw.length && (n = fi.read(raw, off, raw.length - off)) > 0) off += n;
                        text = new String(raw, 0, off, StandardCharsets.UTF_8);
                    }
                } else {
                    try {
                        text = new String(readAll(u), StandardCharsets.UTF_8);
                    } catch (Exception e) {
                        continue;   // file moved or permission lost
                    }
                }
                newDocument(name, u, text, crlf, unsaved);
                if (o.optBoolean("active", false)) active = cur;
            }
            if (active != null) switchTo(active);
            if (docs.stream().anyMatch(Doc::dirty)) {
                Toast.makeText(this, "Restored unsaved changes", Toast.LENGTH_SHORT).show();
            }
        } catch (Exception ignored) {
            // a corrupt session must never block startup
        }
    }
}
