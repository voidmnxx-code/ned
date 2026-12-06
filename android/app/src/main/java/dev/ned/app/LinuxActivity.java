package dev.ned.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Build;
import android.os.Bundle;
import android.system.Os;
import android.system.OsConstants;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Feasibility screen for the Linux environment: downloads Alpine's mini root filesystem,
 * unpacks it and runs a few commands inside it through proot (shipped as libproot.so).
 */
public final class LinuxActivity extends Activity {
    private static final String ALPINE_INDEX = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/";
    private static final String PATH_ENV = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    private TextView logView;
    private ScrollView scroll;
    private Button installBtn, runBtn, diagBtn, linksBtn, deleteBtn;
    private volatile boolean busy;

    private File base() { return Linux.base(this); }
    private File rootfs() { return Linux.rootfs(this); }
    private File tmpDir() { return Linux.tmp(this); }
    private File proot() { return Linux.proot(this); }
    private boolean installed() { return Linux.installed(this); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(0xFF181825);
        getWindow().setNavigationBarColor(0xFF181825);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF1E1E2E);

        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        bar.setBackgroundColor(0xFF181825);
        installBtn = button(bar, "Install Alpine", v -> chooseVersion());
        runBtn = button(bar, "Run test", v -> start(this::runTest));
        diagBtn = button(bar, "Diagnose", v -> start(this::diagnose));
        linksBtn = button(bar, "", v -> {
            Linux.setLink2symlink(this, !Linux.link2symlink(this));
            updateLinksLabel();
            log("\nHard links: " + (Linux.link2symlink(this) ? "emulated by proot" : "native")
                    + ". Applies to new terminal tabs and commands.");
        });
        updateLinksLabel();
        button(bar, "Terminal", v -> startActivity(new android.content.Intent(this, TerminalActivity.class)));
        deleteBtn = button(bar, "Delete", v -> confirmDelete());
        HorizontalScrollView barScroll = new HorizontalScrollView(this);
        barScroll.setHorizontalScrollBarEnabled(false);
        barScroll.setBackgroundColor(0xFF181825);
        barScroll.addView(bar);
        root.addView(barScroll);

        logView = new TextView(this);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextSize(12);
        logView.setTextColor(0xFFCDD6F4);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(10), dp(8), dp(10), dp(8));
        scroll = new ScrollView(this);
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        log("Device: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + "), ABI " + Build.SUPPORTED_ABIS[0]);
        log("targetSdk " + getApplicationInfo().targetSdkVersion);
        File p = proot();
        log("proot: " + p + (p.exists() ? " (" + p.length() + " bytes, exec=" + p.canExecute() + ")" : " MISSING"));
        if (!"arm64-v8a".equals(Build.SUPPORTED_ABIS[0])) log("WARNING: this device is not arm64; proot cannot run here.");
        log(installed() ? "Alpine is installed. Press 'Run test'." : "Press 'Install Alpine' (about 3 MB download).");
    }

    // ---- small UI helpers ----

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private Button button(LinearLayout row, String label, View.OnClickListener l) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextColor(0xFFCDD6F4);
        btn.setBackgroundColor(0xFF313244);
        btn.setGravity(Gravity.CENTER);
        btn.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(3), 0, dp(3), 0);
        row.addView(btn, lp);
        return btn;
    }

    private void log(String s) {
        runOnUiThread(() -> {
            logView.append(s + "\n");
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void setBusy(boolean v) {
        busy = v;
        runOnUiThread(() -> {
            installBtn.setEnabled(!v);
            runBtn.setEnabled(!v);
            diagBtn.setEnabled(!v);
            linksBtn.setEnabled(!v);
            deleteBtn.setEnabled(!v);
        });
    }

    private void start(Runnable task) {
        if (busy) return;
        setBusy(true);
        new Thread(() -> {
            try {
                task.run();
            } catch (Throwable t) {
                log("ERROR: " + t);
            } finally {
                setBusy(false);
            }
        }).start();
    }

    // ---- install ----

    private void updateLinksLabel() {
        linksBtn.setText(Linux.link2symlink(this) ? "Links: emulated" : "Links: native");
    }

    private void chooseVersion() {
        new AlertDialog.Builder(this)
                .setTitle("Alpine release")
                .setItems(new String[]{"3.22 - apk 2 (recommended with proot)", "Latest stable (newest apk)"}, (d, which) ->
                        start(() -> install(which == 0 ? "v3.22" : "latest-stable")))
                .show();
    }

    private void install(String branch) {
        try {
            log("\n== Install (" + branch + ") ==");
            final String idx = "https://dl-cdn.alpinelinux.org/alpine/" + branch + "/releases/aarch64/";
            String yaml = new String(fetch(idx + "latest-releases.yaml"), StandardCharsets.UTF_8);
            String[] rel = parseMinirootfs(yaml);
            if (rel == null) {
                log("Could not find alpine-minirootfs in the release index.");
                return;
            }
            log("Latest: " + rel[0]);
            base().mkdirs();
            File archive = new File(base(), rel[0]);
            download(idx + rel[0], archive, rel[1]);
            log("Checksum OK. Unpacking...");
            deleteRecursive(rootfs());
            String r = Native.untar(archive.getAbsolutePath(), rootfs().getAbsolutePath());
            log(r);
            if (!r.startsWith("OK")) return;
            archive.delete();
            new File(rootfs(), "root").mkdirs();
            new File(rootfs(), "tmp").mkdirs();
            Linux.prepare(this);
            new File(base(), ".installed").createNewFile();
            log("Installed. Press 'Run test'.");
        } catch (Exception e) {
            log("Install failed: " + e);
        }
    }

    /** Picks the alpine-minirootfs block out of latest-releases.yaml: {file, sha256}. */
    static String[] parseMinirootfs(String yaml) {
        String file = null, sha = null, flavor = null;
        for (String raw : yaml.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("#")) continue;
            if (line.startsWith("-")) {
                if ("alpine-minirootfs".equals(flavor) && file != null && sha != null) return new String[]{file, sha};
                file = null;
                sha = null;
                flavor = null;
                line = line.substring(1).trim();
            }
            int c = line.indexOf(':');
            if (c < 0) continue;
            String k = line.substring(0, c).trim();
            String v = line.substring(c + 1).trim();
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
            if (k.equals("flavor")) flavor = v;
            else if (k.equals("file")) file = v;
            else if (k.equals("sha256")) sha = v;
        }
        return ("alpine-minirootfs".equals(flavor) && file != null && sha != null) ? new String[]{file, sha} : null;
    }

    private byte[] fetch(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode() + " for " + url);
        return c;
    }

    private void download(String url, File out, String expectedSha256) throws Exception {
        log("Downloading " + url);
        HttpURLConnection c = open(url);
        long total = c.getContentLengthLong();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long done = 0, lastLog = 0;
        try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                md.update(buf, 0, n);
                done += n;
                if (done - lastLog >= 1024 * 1024) {
                    lastLog = done;
                    log("  " + (done / 1024) + " / " + (total > 0 ? total / 1024 : "?") + " KB");
                }
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte x : md.digest()) hex.append(String.format("%02x", x));
        if (!hex.toString().equalsIgnoreCase(expectedSha256)) {
            out.delete();
            throw new IOException("checksum mismatch: " + hex);
        }
    }

    private void writeText(File f, String s) throws IOException {
        f.getParentFile().mkdirs();
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    // ---- run ----

    private List<String> prootCommand(String script) {
        return Linux.command(this, "/bin/sh", "-c", script);
    }

    private int exec(List<String> cmd, boolean noSeccomp) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("PROOT_TMP_DIR", tmpDir().getAbsolutePath());
        if (noSeccomp) env.put("PROOT_NO_SECCOMP", "1");
        final Process p = pb.start();
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(90_000);
                p.destroy();
                log("(timed out after 90 s, process killed)");
            } catch (InterruptedException ignored) {
                // finished in time
            }
        });
        watchdog.start();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) log("  " + line);
        }
        int code = p.waitFor();
        watchdog.interrupt();
        return code;
    }

    private void runTest() {
        log("\n== Run test ==");
        if (!installed()) {
            log("Install Alpine first.");
            return;
        }
        tmpDir().mkdirs();
        String script = "uname -a; echo; head -3 /etc/os-release; echo; id; echo; apk --version; "
                + "echo hello-from-alpine > /tmp/t && cat /tmp/t; ls /";
        try {
            int code = exec(prootCommand(script), Linux.noSeccomp(this));
            log("exit code " + code);
            if (code == 0 && !Linux.noSeccomp(this)) {
                log("SUCCESS: Linux userland runs inside the app.");
            } else if (code == 0) {
                log("SUCCESS (without seccomp acceleration).");
            } else {
                log("\nRetrying without seccomp acceleration (PROOT_NO_SECCOMP=1)...");
                code = exec(prootCommand(script), true);
                log("exit code " + code);
                if (code == 0) {
                    Linux.setNoSeccomp(this, true);
                    log("Works only without seccomp: slower, but usable. The terminal will use this mode.");
                }
            }
        } catch (Exception e) {
            log("Run failed: " + e);
        }
    }

    /** Filesystem probes run in a fresh directory; apk needs link/rename to behave. */
    private static final String FS_PROBE =
            "D=$(mktemp -d /tmp/diag.XXXXXX) && cd $D && { "
            + "(echo x > a && echo write-ok) || echo write-FAILED; "
            + "(ln a b && echo hardlink-ok) || echo hardlink-FAILED; "
            + "(mv a c && echo rename-ok) || echo rename-FAILED; "
            + "(echo y > h1 && ln h1 h2 && mv h2 h3 && echo hardlink-then-rename-ok) || echo hardlink-then-rename-FAILED; "
            + "(ln h1 h4 && mv h1 h5 && cat h4 > /dev/null && echo rename-linked-original-ok) || echo rename-linked-original-FAILED; "
            + "(chmod 755 c && echo chmod-ok) || echo chmod-FAILED; "
            + "(chown 0:0 c && echo chown-ok) || echo chown-FAILED; "
            + "(touch -d @0 c && echo utimes-ok) || echo utimes-FAILED; "
            + "(ln -s c s && echo symlink-ok) || echo symlink-FAILED; "
            + "(mkfifo f && echo fifo-ok) || echo fifo-FAILED; "
            + "ls -la; }";

    private void diagnose() {
        log("\n== Diagnose ==");
        if (!installed()) {
            log("Install Alpine first.");
            return;
        }
        // leftovers of earlier runs may be unreadable inside proot, so clean them from outside
        File old = new File(Linux.rootfs(this), "tmp");
        File[] junk = old.listFiles((d, n) -> n.equals("d") || n.startsWith("diag."));
        if (junk != null) for (File f : junk) deleteTree(f);
        boolean saved = Linux.link2symlink(this);
        try {
            String general = "echo '-- apk'; apk --version; cat /etc/alpine-release; "
                    + "echo '-- network'; (wget -q -T 15 -O /dev/null https://dl-cdn.alpinelinux.org/alpine/ && echo net-ok) || echo net-FAILED; "
                    + "echo '-- apk update'; apk update 2>&1 | tail -3; echo \"apk exit: $?\"";
            log("exit code " + exec(prootCommand(general), Linux.noSeccomp(this)));
            for (boolean l2s : new boolean[]{true, false}) {
                Linux.setLink2symlink(this, l2s);
                log("\n-- filesystem, hard links " + (l2s ? "emulated" : "native"));
                log("exit code " + exec(prootCommand(FS_PROBE), Linux.noSeccomp(this)));
            }
        } catch (Exception e) {
            log("Diagnose failed: " + e);
        } finally {
            Linux.setLink2symlink(this, saved);
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    // ---- delete ----

    private void confirmDelete() {
        new AlertDialog.Builder(this)
                .setMessage("Delete the installed Alpine system and all its files?")
                .setPositiveButton("Delete", (d, w) -> start(() -> {
                    deleteRecursive(base());
                    log("Deleted.");
                }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Recursive delete that never follows symlinks. */
    private static void deleteRecursive(File f) {
        try {
            if (OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode)) {
                f.delete();
                return;
            }
        } catch (Exception e) {
            return; // does not exist
        }
        File[] kids = f.listFiles();
        if (kids != null) {
            f.setWritable(true, true);
            f.setExecutable(true, true);
            for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }
}
