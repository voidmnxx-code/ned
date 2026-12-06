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
    static native int lineCount(long h);
    static native String line(long h, int i);
    static native void insert(long h, String s);
    static native void newline(long h);
    static native void backspace(long h);
    static native void deleteFwd(long h);
    /** 0 left, 1 right, 2 up, 3 down, 4 home, 5 end, 6 doc start, 7 doc end. */
    static native void move(long h, int dir, boolean extend);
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
}
