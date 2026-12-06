package dev.ned.app;

import android.app.Activity;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bottom panel that runs a command in the Linux guest and shows its output; error locations are tappable. */
final class OutputPanel extends LinearLayout {
    interface Host {
        void openAt(File file, int line, int col);
        void runInTerminal();
    }

    private static final int MAX_LINES = 3000;
    private static final Pattern ANSI = Pattern.compile("\u001b\\[[0-9;?]*[A-Za-z]");
    private static final Pattern PY = Pattern.compile("File \"([^\"]+)\", line (\\d+)");
    private static final Pattern LOC = Pattern.compile("([A-Za-z0-9_./-]+\\.[A-Za-z0-9]+):(\\d+)(?::(\\d+))?");

    private final Activity act;
    private final Host host;
    private final float density;
    private final TextView title;
    private final Button stopBtn;
    private final List<String> lines = new ArrayList<>();
    private final BaseAdapter adapter;
    private final ListView list;
    private volatile Process proc;
    private int generation;
    private File baseDir;          // host folder that relative paths in messages refer to

    OutputPanel(Activity act, Host host) {
        super(act);
        this.act = act;
        this.host = host;
        this.density = act.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setBackgroundColor(0xFF11111B);

        LinearLayout head = new LinearLayout(act);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackgroundColor(0xFF181825);
        head.setPadding(dp(8), dp(2), dp(4), dp(2));
        title = new TextView(act);
        title.setTextColor(0xFFCDD6F4);
        title.setSingleLine(true);
        title.setText("Output");
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stopBtn = small("Stop", v -> stop());
        head.addView(stopBtn);
        head.addView(small("Terminal", v -> host.runInTerminal()));
        head.addView(small("Clear", v -> {
            lines.clear();
            this.adapter.notifyDataSetChanged();
        }));
        head.addView(small("✕", v -> {
            stop();
            setVisibility(GONE);
        }));
        addView(head);

        adapter = new BaseAdapter() {
            @Override public int getCount() { return lines.size(); }
            @Override public Object getItem(int i) { return lines.get(i); }
            @Override public long getItemId(int i) { return i; }

            @Override public View getView(int i, View cv, ViewGroup parent) {
                TextView t = cv instanceof TextView ? (TextView) cv : new TextView(act);
                String s = lines.get(i);
                t.setTypeface(Fonts.mono(act));
                t.setTextSize(12);
                t.setPadding(dp(8), dp(1), dp(8), dp(1));
                boolean hit = locate(s) != null;
                t.setTextColor(s.startsWith("$ ") ? 0xFF89B4FA : hit ? 0xFFF38BA8 : 0xFFCDD6F4);
                t.setText(s);
                return t;
            }
        };
        list = new ListView(act);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setTranscriptMode(ListView.TRANSCRIPT_MODE_ALWAYS_SCROLL);
        list.setOnItemClickListener((p, v, pos, id) -> {
            Object[] hit = locate(lines.get(pos));
            if (hit != null) host.openAt((File) hit[0], (Integer) hit[1], (Integer) hit[2]);
        });
        addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setBackgroundColor(Color.TRANSPARENT);
        setBackgroundColor(0xFF11111B);
    }

    private int dp(int v) {
        return Math.round(v * density);
    }

    private Button small(String label, OnClickListener l) {
        Button b = new Button(act);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(0xFFCDD6F4);
        b.setBackgroundColor(0xFF313244);
        b.setMinWidth(0);
        b.setMinimumWidth(dp(36));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(30));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        b.setLayoutParams(lp);
        return b;
    }

    /** {file, line, col} when the line names an existing workspace file, else null. */
    private Object[] locate(String s) {
        String path = null;
        int line = 0, col = 1;
        Matcher m = PY.matcher(s);
        if (m.find()) {
            path = m.group(1);
            line = Integer.parseInt(m.group(2));
        } else {
            m = LOC.matcher(s);
            while (m.find()) {
                String cand = m.group(1);
                if (resolve(cand) != null) {
                    path = cand;
                    line = Integer.parseInt(m.group(2));
                    if (m.group(3) != null) col = Integer.parseInt(m.group(3));
                    break;
                }
            }
        }
        if (path == null) return null;
        File f = resolve(path);
        return f == null ? null : new Object[]{f, Math.max(1, line), Math.max(1, col)};
    }

    private File resolve(String path) {
        File ws = Linux.workspace(act);
        if (ws == null) return null;
        File f;
        if (path.startsWith("/workspace/")) f = new File(ws, path.substring("/workspace/".length()));
        else if (path.startsWith("/")) return null;
        else f = new File(baseDir != null ? baseDir : ws, path.startsWith("./") ? path.substring(2) : path);
        try {
            String c = f.getCanonicalPath();
            if (!c.startsWith(ws.getCanonicalPath() + "/")) return null;
        } catch (Exception e) {
            return null;
        }
        return f.isFile() ? f : null;
    }

    private void add(String s) {
        lines.add(s);
        if (lines.size() > MAX_LINES) lines.subList(0, lines.size() - MAX_LINES).clear();
        adapter.notifyDataSetChanged();
    }

    void stop() {
        Process p = proc;
        if (p != null) p.destroyForcibly();
    }

    /** @param workDir host folder of the file being run, used to resolve relative paths in error messages */
    void run(String label, String command, File workDir) {
        stop();
        generation++;
        final int gen = generation;
        baseDir = workDir;
        lines.clear();
        add("$ " + label);
        title.setText("Running " + label);
        stopBtn.setEnabled(true);
        setVisibility(VISIBLE);
        new Thread(() -> {
            int code = -1;
            try {
                ProcessBuilder pb = new ProcessBuilder(Linux.command(act, "/bin/sh", "-c", command));
                pb.redirectErrorStream(true);
                pb.environment().put("PROOT_TMP_DIR", Linux.tmp(act).getAbsolutePath());
                if (Linux.noSeccomp(act)) pb.environment().put("PROOT_NO_SECCOMP", "1");
                Process p = pb.start();
                proc = p;
                p.getOutputStream().close();           // no stdin: programs reading input see end of file
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        final String clean = ANSI.matcher(line).replaceAll("");
                        act.runOnUiThread(() -> {
                            if (gen == generation) add(clean);
                        });
                    }
                }
                code = p.waitFor();
            } catch (Exception e) {
                final String msg = String.valueOf(e);
                act.runOnUiThread(() -> {
                    if (gen == generation) add("error: " + msg);
                });
            }
            final int fc = code;
            act.runOnUiThread(() -> {
                if (gen != generation) return;
                add(fc == 0 ? "[finished]" : "[exit code " + fc + "]");
                title.setText(fc == 0 ? "Done" : "Failed (" + fc + ")");
                stopBtn.setEnabled(false);
            });
        }).start();
    }
}
