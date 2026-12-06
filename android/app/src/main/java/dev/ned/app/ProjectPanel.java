package dev.ned.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Folder tree over the Storage Access Framework (one folder grant covers the whole project). */
final class ProjectPanel extends LinearLayout {
    interface Host {
        void openFile(Uri uri);
        void pickFolder();
        void fileRenamed(Uri oldUri, Uri newUri, String newName);
        void fileDeleted(Uri uri);
    }

    private static final class Node {
        final String id;
        final String name;
        final boolean dir;
        Node parent;
        int depth;
        boolean expanded, loaded, loading;
        List<Node> kids = new ArrayList<>();

        Node(String id, String name, boolean dir) {
            this.id = id;
            this.name = name == null ? "?" : name;
            this.dir = dir;
        }
    }

    private final Activity act;
    private final Host host;
    private final float density;
    private final TextView title;
    private final ListView list;
    private final List<Node> visible = new ArrayList<>();
    private Uri tree;
    private File local;       // when set, the tree is a plain folder (the Linux /workspace)
    private Node root;

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return visible.size(); }
        @Override public Object getItem(int i) { return visible.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View cv, ViewGroup parent) {
            TextView t = cv instanceof TextView ? (TextView) cv : new TextView(getContext());
            Node n = visible.get(i);
            t.setTextSize(14);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setPadding(dp(8 + 14 * n.depth), dp(9), dp(8), dp(9));
            t.setText((n.dir ? (n.expanded ? "▾ " : "▸ ") : "    ") + n.name);
            t.setTextColor(n.dir ? 0xFF89B4FA : 0xFFCDD6F4);
            return t;
        }
    };

    ProjectPanel(Activity act, Host host) {
        super(act);
        this.act = act;
        this.host = host;
        this.density = act.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setBackgroundColor(0xFF181825);

        LinearLayout head = new LinearLayout(act);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(8), dp(4), dp(4), dp(4));
        title = new TextView(act);
        title.setTextColor(0xFFCDD6F4);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setText("No folder open");
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(smallButton("Folder", v -> host.pickFolder()));
        head.addView(smallButton("↻", v -> {
            if (root != null) refresh(root);
        }));
        addView(head);

        list = new ListView(act);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> click(visible.get(pos)));
        list.setOnItemLongClickListener((p, v, pos, id) -> {
            menu(visible.get(pos));
            return true;
        });
        addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private int dp(int v) {
        return Math.round(v * density);
    }

    private Button smallButton(String label, View.OnClickListener l) {
        Button b = new Button(act);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(0xFFCDD6F4);
        b.setBackgroundColor(0xFF313244);
        b.setMinWidth(0);
        b.setMinimumWidth(dp(36));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(34));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        b.setLayoutParams(lp);
        return b;
    }

    // ---- model ----

    Uri treeUri() {
        return tree;
    }

    private Uri docUri(Node n) {
        if (local != null) return Uri.fromFile(new File(n.id));
        return DocumentsContract.buildDocumentUriUsingTree(tree, n.id);
    }

    private String queryName(Uri docUri) {
        try (Cursor c = act.getContentResolver().query(docUri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) {
            // fall back to the id
        }
        return "Project";
    }

    void setLocal(File dir) {
        local = dir;
        tree = null;
        root = new Node(dir.getAbsolutePath(), "workspace", true);
        root.expanded = true;
        title.setText("workspace");
        loadLocal(root);
        rebuild();
    }

    private void loadLocal(Node n) {
        File[] fs = new File(n.id).listFiles();
        List<Node> out = new ArrayList<>();
        if (fs != null) for (File f : fs) out.add(new Node(f.getAbsolutePath(), f.getName(), f.isDirectory()));
        finishLoad(n, out);
    }

    void setTree(Uri t) {
        local = null;
        tree = t;
        String id = DocumentsContract.getTreeDocumentId(t);
        root = new Node(id, queryName(DocumentsContract.buildDocumentUriUsingTree(t, id)), true);
        root.expanded = true;
        title.setText(root.name);
        load(root);
        rebuild();
    }

    private void rebuild() {
        visible.clear();
        if (root != null) addVisible(root);
        adapter.notifyDataSetChanged();
    }

    private void addVisible(Node n) {
        visible.add(n);
        if (n.dir && n.expanded) {
            for (Node k : n.kids) addVisible(k);
        }
    }

    private void load(Node n) {
        if (local != null) {
            loadLocal(n);
            return;
        }
        if (n.loading || tree == null) return;
        n.loading = true;
        final Uri t = tree;
        final ContentResolver cr = act.getContentResolver();
        new Thread(() -> {
            List<Node> out = new ArrayList<>();
            String err = null;
            try (Cursor c = cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(t, n.id),
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
                while (c != null && c.moveToNext()) {
                    boolean dir = DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2));
                    out.add(new Node(c.getString(0), c.getString(1), dir));
                }
            } catch (Exception e) {
                err = String.valueOf(e.getMessage());
            }
            final String fe = err;
            act.runOnUiThread(() -> {
                n.loading = false;
                if (fe != null) {
                    Toast.makeText(act, "Cannot read folder: " + fe, Toast.LENGTH_LONG).show();
                    return;
                }
                finishLoad(n, out);
            });
        }).start();
    }

    private void finishLoad(Node n, List<Node> out) {
        Collections.sort(out, (a, b) -> {
            if (a.dir != b.dir) return a.dir ? -1 : 1;
            return a.name.toLowerCase(Locale.ROOT).compareTo(b.name.toLowerCase(Locale.ROOT));
        });
        Map<String, Node> old = new HashMap<>();
        for (Node o : n.kids) old.put(o.id, o);
        for (Node k : out) {
            k.parent = n;
            k.depth = n.depth + 1;
            Node o = old.get(k.id);
            if (o != null && o.dir && k.dir) {      // keep expansion state across refreshes
                k.expanded = o.expanded;
                k.loaded = o.loaded;
                k.kids = o.kids;
                for (Node kk : k.kids) kk.parent = k;
            }
        }
        n.kids = out;
        n.loaded = true;
        rebuild();
    }

    private void refresh(Node n) {
        n.expanded = true;
        load(n);
        rebuild();
    }

    private void click(Node n) {
        if (n.dir) {
            n.expanded = !n.expanded;
            if (n.expanded && !n.loaded) load(n);
            rebuild();
        } else {
            host.openFile(docUri(n));
        }
    }

    // ---- file operations ----

    private void prompt(String title, String initial, Consumer<String> ok) {
        EditText et = new EditText(act);
        et.setSingleLine(true);
        et.setText(initial);
        et.selectAll();
        new AlertDialog.Builder(act)
                .setTitle(title)
                .setView(et)
                .setPositiveButton("OK", (d, w) -> {
                    String s = et.getText().toString().trim();
                    if (!s.isEmpty() && s.indexOf('/') < 0) ok.accept(s);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static String mimeFor(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (m != null) return m;
        }
        return "application/octet-stream";
    }

    private static boolean deleteTree(File f) {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteTree(k);
        return f.delete();
    }

    private void fail(Exception e) {
        Toast.makeText(act, "Failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
    }

    private void menu(Node n) {
        List<String> items = new ArrayList<>();
        if (n.dir) {
            items.add("New file");
            items.add("New folder");
            items.add("Refresh");
        }
        if (n != root) {
            items.add("Rename");
            items.add("Delete");
        }
        new AlertDialog.Builder(act)
                .setTitle(n.name)
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    switch (items.get(which)) {
                        case "New file": create(n, false); break;
                        case "New folder": create(n, true); break;
                        case "Refresh": refresh(n); break;
                        case "Rename": rename(n); break;
                        case "Delete": delete(n); break;
                        default: break;
                    }
                })
                .show();
    }

    private void create(Node dir, boolean folder) {
        prompt(folder ? "New folder" : "New file", "", name -> {
            try {
                if (local != null) {
                    File f = new File(dir.id, name);
                    boolean ok = folder ? f.mkdir() : f.createNewFile();
                    if (!ok) throw new IllegalStateException("cannot create");
                    refresh(dir);
                    if (!folder) host.openFile(Uri.fromFile(f));
                    return;
                }
                String mime = folder ? DocumentsContract.Document.MIME_TYPE_DIR : mimeFor(name);
                Uri u = DocumentsContract.createDocument(act.getContentResolver(), docUri(dir), mime, name);
                if (u == null) throw new IllegalStateException("provider refused");
                refresh(dir);
                if (!folder) {
                    host.openFile(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(u)));
                }
            } catch (Exception e) {
                fail(e);
            }
        });
    }

    private void rename(Node n) {
        prompt("Rename", n.name, name -> {
            try {
                if (local != null) {
                    File f = new File(n.id);
                    File g = new File(f.getParentFile(), name);
                    if (g.exists() || !f.renameTo(g)) throw new IllegalStateException("cannot rename");
                    if (n.parent != null) refresh(n.parent);
                    host.fileRenamed(Uri.fromFile(f), Uri.fromFile(g), name);
                    return;
                }
                Uri old = docUri(n);
                Uri neu = DocumentsContract.renameDocument(act.getContentResolver(), old, name);
                if (neu == null) throw new IllegalStateException("provider refused");
                if (n.parent != null) refresh(n.parent);
                host.fileRenamed(old, DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(neu)), name);
            } catch (Exception e) {
                fail(e);
            }
        });
    }

    private void delete(Node n) {
        new AlertDialog.Builder(act)
                .setMessage("Delete " + n.name + (n.dir ? " and everything in it?" : "?"))
                .setPositiveButton("Delete", (d, w) -> {
                    try {
                        if (local != null) {
                            if (!deleteTree(new File(n.id))) throw new IllegalStateException("cannot delete");
                            if (n.parent != null) refresh(n.parent);
                            host.fileDeleted(Uri.fromFile(new File(n.id)));
                            return;
                        }
                        Uri u = docUri(n);
                        if (!DocumentsContract.deleteDocument(act.getContentResolver(), u)) {
                            throw new IllegalStateException("provider refused");
                        }
                        if (n.parent != null) refresh(n.parent);
                        host.fileDeleted(u);
                    } catch (Exception e) {
                        fail(e);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
