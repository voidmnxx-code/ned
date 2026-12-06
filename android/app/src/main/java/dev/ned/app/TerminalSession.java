package dev.ned.app;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One shell inside the Linux system: a PTY, the Rust terminal emulator that parses its output,
 * and a reader thread. Sessions live in {@link #ALL} for the life of the process.
 */
final class TerminalSession {
    interface Listener {
        void onScreenChanged();
    }

    static final List<TerminalSession> ALL = new ArrayList<>();   // UI thread only
    /** Called on the UI thread whenever {@link #ALL} changes. */
    static Runnable observer;
    static String lastError = "";

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static int counter;

    final String name;
    volatile Listener listener;

    private final Object lock = new Object();           // guards the emulator handle and the pty handle swap
    private volatile long pty;
    private volatile long term;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();   // every pty write/resize/free
    private final AtomicBoolean updatePosted = new AtomicBoolean();
    private volatile int exitCode = -1;

    private TerminalSession(String name, long pty, long term) {
        this.name = name;
        this.pty = pty;
        this.term = term;
    }

    static TerminalSession create(Context ctx, int rows, int cols) {
        Context app = ctx.getApplicationContext();
        List<String> argv = Linux.command(app, "/bin/sh", "-l");
        List<String> env = Linux.env(app);
        long p = Native.ptyOpen(argv.toArray(new String[0]), env.toArray(new String[0]), "", rows, cols);
        if (p == 0) {
            lastError = Native.ptyError();
            return null;
        }
        TerminalSession s = new TerminalSession("Shell " + (++counter), p, Native.termNew(rows, cols));
        ALL.add(s);
        s.startReader(app);
        updateService(app);
        notifyObserver();
        return s;
    }

    private static void notifyObserver() {
        if (observer != null) observer.run();
    }

    private static void updateService(Context app) {
        Intent i = new Intent(app, KeepAliveService.class);
        if (ALL.isEmpty()) {
            app.stopService(i);
        } else if (Build.VERSION.SDK_INT >= 26) {
            app.startForegroundService(i);
        } else {
            app.startService(i);
        }
    }

    private void startReader(Context app) {
        final long p = pty;
        Thread t = new Thread(() -> {
            byte[] buf = new byte[16 * 1024];
            while (true) {
                int n = Native.ptyRead(p, buf);
                if (n < 0) break;
                byte[] reply;
                synchronized (lock) {
                    if (term == 0) break;
                    Native.termFeed(term, buf, n);
                    reply = Native.termReply(term);
                }
                if (reply != null && reply.length > 0) write(reply);
                postUpdate();
            }
            exitCode = Native.ptyWait(p);
            synchronized (lock) {
                pty = 0;                                  // no new task may touch the handle from here on
            }
            writer.execute(() -> Native.ptyFree(p));      // runs after any queued write
            writer.shutdown();
            UI.post(() -> {
                ALL.remove(this);
                synchronized (lock) {
                    if (term != 0) {
                        Native.termFree(term);
                        term = 0;
                    }
                }
                updateService(app);
                notifyObserver();
            });
        }, "pty-reader");
        t.setDaemon(true);
        t.start();
    }

    private void postUpdate() {
        if (updatePosted.compareAndSet(false, true)) {
            UI.postDelayed(() -> {
                updatePosted.set(false);
                Listener l = listener;
                if (l != null) l.onScreenChanged();
            }, 16);
        }
    }

    // ---- input ----

    void write(byte[] data) {
        try {
            writer.execute(() -> {
                long p = pty;
                if (p != 0) Native.ptyWrite(p, data, data.length);
            });
        } catch (RejectedExecutionException ignored) {
            // session already ended
        }
    }

    void sendText(String s) {
        write(s.getBytes(StandardCharsets.UTF_8));
    }

    /** Paste: bracketed when the program asked for it, and newlines become carriage returns. */
    void paste(String s) {
        String t = s.replace("\r\n", "\n").replace('\n', '\r');
        int[] st = state();
        if (st != null && st[5] == 1) t = "\u001b[200~" + t + "\u001b[201~";
        sendText(t);
    }

    void resize(int rows, int cols) {
        synchronized (lock) {
            if (term == 0) return;
            Native.termResize(term, rows, cols);
        }
        try {
            writer.execute(() -> {
                long p = pty;
                if (p != 0) Native.ptyResize(p, rows, cols);
            });
        } catch (RejectedExecutionException ignored) {
            // session already ended
        }
        postUpdate();
    }

    /** Ends the shell and everything it started. */
    void close() {
        synchronized (lock) {
            if (pty != 0) Native.ptyKill(pty);
        }
    }

    // ---- screen access ----

    /** Copies the visible cells into {@code cells}; returns Native.termState or null when closed. */
    int[] snapshot(int offset, int[] cells) {
        synchronized (lock) {
            if (term == 0) return null;
            Native.termDump(term, offset, cells);
            return Native.termState(term);
        }
    }

    int[] state() {
        synchronized (lock) {
            return term == 0 ? null : Native.termState(term);
        }
    }

    String title() {
        synchronized (lock) {
            return term == 0 ? "" : Native.termTitle(term);
        }
    }

    int exitCode() {
        return exitCode;
    }
}
