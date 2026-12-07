package dev.ned.app;

/** JNI bridge to the Rust core (libned_core.so). */
final class Native {
    static {
        System.loadLibrary("ned_core");
    }

    private Native() {}

    static native long create();
    static native void free(long h);
    static native void setText(long h, String text, String ext);
    static native String getText(long h);
    static native String outline(String text, String ext);
    static native int lineCount(long h);
    static native String line(long h, int i);
    static native void insert(long h, String s);
    static native void newline(long h);
    static native void backspace(long h);
    static native void deleteFwd(long h);
    /** 0 left, 1 right, 2 up, 3 down, 4 home, 5 end, 6 doc start, 7 doc end. */
    static native void move(long h, int dir, boolean extend);
    static native void typeChar(long h, int codePoint);
    static native void setCursor(long h, int line, int col, boolean extend);
    static native int cursorLine(long h);
    static native int cursorCol(long h);
    static native boolean undo(long h);
    static native boolean redo(long h);
    /** Triples (startCp, endCp, kind) in code-point indices. */
    static native int[] spans(long h, int line);
    static native int version(long h);
    /** {startLine, startCol, endLine, endCol} (code points) or empty. */
    static native int[] selection(long h);
    static native String selectedText(long h);
    static native void selectAll(long h);
    static native void selectWord(long h, int line, int col);
    static native boolean find(long h, String q, boolean forward, boolean matchCase);
    static native boolean replaceCurrent(long h, String q, String r, boolean matchCase);
    static native int replaceAll(long h, String q, String r, boolean matchCase);
    /** Extracts a .tar.gz; returns "OK entries=N ..." or "ERR ...". Blocking: call off the UI thread. */
    static native String untar(String archive, String dest);

    // ---- PTY (blocking calls: use a background thread) ----
    static native long ptyOpen(String[] argv, String[] env, String cwd, int rows, int cols);
    static native String ptyError();
    /** Bytes read, or -1 when the session ended. */
    static native int ptyRead(long h, byte[] buf);
    static native boolean ptyWrite(long h, byte[] data, int len);
    static native void ptyResize(long h, int rows, int cols);
    static native void ptyKill(long h);
    static native int ptyWait(long h);
    static native void ptyFree(long h);

    // ---- terminal emulator ----
    static native long termNew(int rows, int cols);
    static native void termFree(long h);
    static native void termFeed(long h, byte[] data, int len);
    static native void termResize(long h, int rows, int cols);
    /** 4 ints per cell: code point, fg, bg, attrs (colors are tagged: 0 default, 1<<24|idx, 2<<24|rgb). */
    static native void termDump(long h, int offset, int[] out);
    /** {row, col, cursorVisible, scrollbackLines, appCursor, bracketedPaste, altScreen} */
    static native int[] termState(long h);
    static native byte[] termReply(long h);
    static native String termTitle(long h);
}
