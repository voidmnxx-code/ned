package dev.ned.app;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;

/** The system's floating selection toolbar (Copy, Select all...) plus the teardrop handles drawn under a selection. */
final class SelMenu extends ActionMode.Callback2 {
    interface Host {
        /** Selection bounds in the view's own coordinates. */
        void rect(Rect out);
        void item(int index);
    }

    static final int HANDLE_COLOR = 0xFF3D91FF;

    private final View view;
    private final String[] labels;
    private final Host host;
    private ActionMode mode;

    SelMenu(View view, String[] labels, Host host) {
        this.view = view;
        this.labels = labels;
        this.host = host;
    }

    boolean active() {
        return mode != null;
    }

    void show() {
        if (mode == null) {
            mode = view.startActionMode(this, ActionMode.TYPE_FLOATING);
        } else {
            mode.invalidateContentRect();
        }
    }

    void moved() {
        if (mode != null) mode.invalidateContentRect();
    }

    void hideWhileDragging() {
        if (mode != null) mode.hide(60_000);
    }

    void unhide() {
        if (mode != null) {
            mode.hide(0);
            mode.invalidateContentRect();
        }
    }

    void finish() {
        if (mode != null) mode.finish();
    }

    @Override public boolean onCreateActionMode(ActionMode m, Menu menu) {
        for (int i = 0; i < labels.length; i++) menu.add(0, i, i, labels[i]).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        return true;
    }

    @Override public boolean onPrepareActionMode(ActionMode m, Menu menu) {
        return false;
    }

    @Override public boolean onActionItemClicked(ActionMode m, MenuItem item) {
        host.item(item.getItemId());
        return true;
    }

    @Override public void onDestroyActionMode(ActionMode m) {
        mode = null;
    }

    @Override public void onGetContentRect(ActionMode m, View v, Rect outRect) {
        host.rect(outRect);
    }

    private static final Path P = new Path();

    /** Teardrop whose tip touches (x, y) from below. */
    static void drawHandle(Canvas c, Paint p, float x, float y, float r) {
        p.setColor(HANDLE_COLOR);
        c.drawCircle(x, y + r * 1.5f, r, p);
        P.reset();
        P.moveTo(x, y);
        P.lineTo(x - r * 0.75f, y + r * 1.1f);
        P.lineTo(x + r * 0.75f, y + r * 1.1f);
        P.close();
        c.drawPath(P, p);
    }
}
