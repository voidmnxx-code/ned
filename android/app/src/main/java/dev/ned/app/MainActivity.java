package dev.ned.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.text.InputType;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public final class MainActivity extends Activity implements EditorView.Listener {
    private static final int REQ_OPEN = 1, REQ_SAVE = 2;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final int PANEL = 0xFF181825, BTN = 0xFF313244, BTN_FG = 0xFFCDD6F4;

    private long h;
    private EditorView ev;
    private TextView status;
    private Uri uri;
    private String name = "untitled.txt";
    private boolean crlf;
    private int savedVersion;
    private boolean discarded;
    private LinearLayout findBar;
    private EditText findField, replaceField;
    private CheckBox caseBox;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        h = Native.create();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        getWindow().setStatusBarColor(PANEL);
        getWindow().setNavigationBarColor(PANEL);

        ev = new EditorView(this);
        ev.setHandle(h);
        ev.listener = this;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PANEL);

        LinearLayout top = new LinearLayout(this);
        addButton(top, "New", v -> confirmDiscard(this::newDoc));
        addButton(top, "Open", v -> confirmDiscard(this::openDoc));
        addButton(top, "Save", v -> save());
        addButton(top, "Undo", v -> ev.doUndo());
        addButton(top, "Redo", v -> ev.doRedo());
        addButton(top, "Find", v -> toggleFind());
        addButton(top, "All", v -> ev.selectAll());
        addButton(top, "Copy", v -> ev.copy());
        addButton(top, "Cut", v -> ev.cut());
        addButton(top, "Paste", v -> ev.paste());
        root.addView(scroller(top));
        root.addView(buildFindBar());

        root.addView(ev, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout keys = new LinearLayout(this);
        addButton(keys, "◀", v -> ev.doMove(0));
        addButton(keys, "▶", v -> ev.doMove(1));
        addButton(keys, "▲", v -> ev.doMove(2));
        addButton(keys, "▼", v -> ev.doMove(3));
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
        restoreOrOpen();
        updateStatus();
    }

    // ---- find / replace ----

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
        addButton(r1, "\u25C0", v -> runFind(false));
        addButton(r1, "\u25B6", v -> runFind(true));
        caseBox = new CheckBox(this);
        caseBox.setText("Aa");
        caseBox.setTextColor(BTN_FG);
        r1.addView(caseBox);
        addButton(r1, "\u2715", v -> toggleFind());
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

    private void addButton(LinearLayout row, String label, View.OnClickListener l) {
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
    }

    // ---- document state ----

    private boolean dirty() {
        return Native.version(h) != savedVersion;
    }

    @Override public void onChanged() {
        updateStatus();
    }

    @Override public void onSaveRequested() {
        save();
    }

    private void updateStatus() {
        status.setText((dirty() ? "● " : "") + name + "    Ln " + (Native.cursorLine(h) + 1)
                + ", Col " + (Native.cursorCol(h) + 1) + "    " + Native.lineCount(h) + " lines");
    }

    private void confirmDiscard(Runnable action) {
        if (!dirty()) {
            action.run();
            return;
        }
        new AlertDialog.Builder(this)
                .setMessage("Discard unsaved changes?")
                .setPositiveButton("Discard", (d, w) -> action.run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void newDoc() {
        uri = null;
        name = "untitled.txt";
        crlf = false;
        Native.setText(h, "", "txt");
        savedVersion = Native.version(h);
        clearDraft();
        ev.resetView();
        updateStatus();
    }

    private void openDoc() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_OPEN);
    }

    private void save() {
        if (uri == null) {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TITLE, name);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_SAVE);
        } else {
            write(uri);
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
            load(u);
        } else if (req == REQ_SAVE) {
            uri = u;
            name = displayName(u);
            write(u);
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

    private static String extOf(String n) {
        int dot = n.lastIndexOf('.');
        return dot < 0 ? "" : n.substring(dot + 1);
    }

    private void load(Uri u) {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) throw new java.io.IOException("cannot open");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_BYTES) {
                    Toast.makeText(this, "File is larger than 8 MB", Toast.LENGTH_LONG).show();
                    return;
                }
            }
            String s = new String(out.toByteArray(), StandardCharsets.UTF_8);
            uri = u;
            name = displayName(u);
            crlf = s.contains("\r\n");
            Native.setText(h, s, extOf(name));
            savedVersion = Native.version(h);
            clearDraft();
            ev.resetView();
            updateStatus();
        } catch (Exception e) {
            Toast.makeText(this, "Open failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void write(Uri u) {
        try (OutputStream os = getContentResolver().openOutputStream(u, "wt")) {
            if (os == null) throw new java.io.IOException("cannot open");
            String s = Native.getText(h);
            if (crlf) s = s.replace("\n", "\r\n");
            os.write(s.getBytes(StandardCharsets.UTF_8));
            savedVersion = Native.version(h);
            clearDraft();
            updateStatus();
            Toast.makeText(this, "Saved " + name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ---- crash/kill safety: unsaved text is kept in a private draft ----

    private File draftFile() {
        return new File(getFilesDir(), "draft.txt");
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("ned", Context.MODE_PRIVATE);
    }

    private void clearDraft() {
        draftFile().delete();
        prefs().edit().clear().apply();
    }

    @Override protected void onStop() {
        super.onStop();
        if (!discarded && dirty()) {
            try (FileOutputStream f = new FileOutputStream(draftFile())) {
                f.write(Native.getText(h).getBytes(StandardCharsets.UTF_8));
                prefs().edit().putString("name", name).putString("uri", uri == null ? "" : uri.toString())
                        .putBoolean("crlf", crlf).apply();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    private void restoreOrOpen() {
        Intent in = getIntent();
        if (in != null && in.getData() != null
                && (Intent.ACTION_VIEW.equals(in.getAction()) || Intent.ACTION_EDIT.equals(in.getAction()))) {
            load(in.getData());
            return;
        }
        File f = draftFile();
        if (f.exists()) {
            try (FileInputStream fi = new FileInputStream(f)) {
                byte[] bytes = new byte[(int) Math.min(f.length(), MAX_BYTES)];
                int off = 0, n;
                while (off < bytes.length && (n = fi.read(bytes, off, bytes.length - off)) > 0) off += n;
                name = prefs().getString("name", "untitled.txt");
                String us = prefs().getString("uri", "");
                uri = (us == null || us.isEmpty()) ? null : Uri.parse(us);
                crlf = prefs().getBoolean("crlf", false);
                Native.setText(h, new String(bytes, 0, off, StandardCharsets.UTF_8), extOf(name));
                savedVersion = Native.version(h) - 1;   // restored text counts as unsaved
                Toast.makeText(this, "Restored unsaved draft", Toast.LENGTH_SHORT).show();
                return;
            } catch (Exception ignored) {
                // fall through to an empty document
            }
        }
        Native.setText(h, "", "txt");
        savedVersion = Native.version(h);
    }

    @Override public void onBackPressed() {
        if (dirty()) {
            confirmDiscard(() -> {
                discarded = true;
                clearDraft();
                finish();
            });
        } else {
            super.onBackPressed();
        }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (isFinishing()) {
            Native.free(h);
            h = 0;
            if (ev != null) ev.setHandle(0);
        }
    }
}
