package dev.ned.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Paths and the proot command line for the installed Linux system. */
final class Linux {
    static final String GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    private Linux() {}

    static File base(Context c) { return new File(c.getFilesDir(), "linux/alpine"); }
    static File rootfs(Context c) { return new File(base(c), "rootfs"); }
    static File tmp(Context c) { return new File(c.getFilesDir(), "tmp"); }
    static File proot(Context c) { return new File(c.getApplicationInfo().nativeLibraryDir, "libproot.so"); }
    static boolean installed(Context c) { return new File(base(c), ".installed").exists(); }

    /** Folder shared with the guest as /workspace (app-specific external storage: no permission needed). */
    static File workspace(Context c) {
        File d = c.getExternalFilesDir(null);
        if (d == null) return null;
        File w = new File(d, "workspace");
        w.mkdirs();
        return w.isDirectory() ? w : null;
    }

    static boolean noSeccomp(Context c) {
        return c.getSharedPreferences("linux", Context.MODE_PRIVATE).getBoolean("noSeccomp", false);
    }

    /** proot emulates hard links with symlinks (needed where the filesystem refuses real links). */
    static boolean link2symlink(Context c) {
        return c.getSharedPreferences("linux", Context.MODE_PRIVATE).getBoolean("l2s2", false);
    }

    static void setLink2symlink(Context c, boolean v) {
        c.getSharedPreferences("linux", Context.MODE_PRIVATE).edit().putBoolean("l2s2", v).apply();
    }

    static void setNoSeccomp(Context c, boolean v) {
        c.getSharedPreferences("linux", Context.MODE_PRIVATE).edit().putBoolean("noSeccomp", v).apply();
    }

    /** Creates the directories proot needs and a default resolv.conf. */
    static void prepare(Context c) {
        File r = rootfs(c);
        new File(r, "root").mkdirs();
        new File(r, "tmp").mkdirs();
        new File(r, "workspace").mkdirs();
        tmp(c).mkdirs();
        installShim(c, r);
        File resolv = new File(r, "etc/resolv.conf");
        if (!resolv.exists()) {
            resolv.getParentFile().mkdirs();
            try (FileOutputStream o = new FileOutputStream(resolv)) {
                o.write("nameserver 1.1.1.1\nnameserver 8.8.8.8\n".getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // DNS will not work, the shell still will
            }
        }
    }

    /** Copies the hard-link shim (see shim/ned_link.c) into the guest; Android refuses link(2) for apps. */
    private static void installShim(Context c, File rootfs) {
        File dst = new File(rootfs, "usr/lib/ned-link.so");
        try (java.io.InputStream in = c.getAssets().open("ned-link.so")) {
            byte[] data = new byte[in.available()];
            int n = 0;
            while (n < data.length) {
                int k = in.read(data, n, data.length - n);
                if (k < 0) break;
                n += k;
            }
            if (dst.exists() && dst.length() == n) return;
            dst.getParentFile().mkdirs();
            try (FileOutputStream o = new FileOutputStream(dst)) {
                o.write(data, 0, n);
            }
            dst.setReadable(true, false);
        } catch (IOException ignored) {
            // without the shim only hard links fail
        }
    }

    /** proot command running {@code guestArgs} inside the system, e.g. {"/bin/sh", "-l"}. */
    static List<String> command(Context c, String... guestArgs) {
        prepare(c);
        List<String> cmd = new ArrayList<>();
        cmd.add(proot(c).getAbsolutePath());
        cmd.add("--kill-on-exit");
        if (link2symlink(c)) cmd.add("--link2symlink");
        cmd.add("-0");
        cmd.add("-r");
        cmd.add(rootfs(c).getAbsolutePath());
        cmd.add("-b");
        cmd.add("/dev");
        cmd.add("-b");
        cmd.add("/proc");
        File ws = workspace(c);
        if (ws != null) {
            cmd.add("-b");
            cmd.add(ws.getAbsolutePath() + ":/workspace");
        }
        cmd.add("-w");
        cmd.add("/root");
        cmd.add("/usr/bin/env");
        cmd.add("-i");
        cmd.add("HOME=/root");
        cmd.add("PATH=" + GUEST_PATH);
        if (new File(rootfs(c), "usr/lib/ned-link.so").exists()) cmd.add("LD_PRELOAD=/usr/lib/ned-link.so");
        cmd.add("TERM=xterm-256color");
        cmd.add("COLORTERM=truecolor");
        cmd.add("LANG=C.UTF-8");
        for (String a : guestArgs) cmd.add(a);
        return cmd;
    }

    /** Environment (K=V) for the proot process itself. */
    static List<String> env(Context c) {
        List<String> e = new ArrayList<>();
        e.add("PROOT_TMP_DIR=" + tmp(c).getAbsolutePath());
        e.add("TMPDIR=" + tmp(c).getAbsolutePath());
        if (noSeccomp(c)) e.add("PROOT_NO_SECCOMP=1");
        return e;
    }
}
