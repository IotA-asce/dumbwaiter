package com.iota.phonedrop;

import android.app.Activity;
import android.content.*;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.ThumbnailUtils;
import android.net.*;
import android.os.*;
import android.provider.*;
import android.text.format.DateFormat;
import android.util.Size;
import android.view.*;
import android.webkit.MimeTypeMap;
import android.widget.*;
import java.io.*;
import java.util.*;
import org.json.*;

public final class MainActivity extends Activity {
    private App app;
    private EditText note;
    private TextView link;
    private LinearLayout list, waiting;
    private Button send;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Bitmap> thumbs = new HashMap<>();
    private String listShown = "", waitingShown = "", reach = "Looking for your Mac";
    private volatile boolean looking;
    private long lookedAt;
    private Network lookedOn;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        app = (App) getApplication();
        setContentView(R.layout.main);
        note = findViewById(R.id.note);
        link = findViewById(R.id.link);
        list = findViewById(R.id.list);
        waiting = findViewById(R.id.waiting);
        send = findViewById(R.id.send);
        note.setSaveEnabled(false); // the draft on disk is the only copy
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        findViewById(R.id.photos).setOnClickListener(v -> pick(new Intent(MediaStore.ACTION_PICK_IMAGES)
                .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, Math.min(100, MediaStore.getPickImagesMaxLimit()))));
        findViewById(R.id.files).setOnClickListener(v -> pick(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)));
        send.setOnClickListener(v -> send());
        note.setText(app.box.draft().optString("note"));
        if (state == null && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) shared(getIntent());
    }

    @Override protected void onResume() {
        super.onResume();
        lookedAt = 0;
        app.kick();
        tick.run();
    }

    @Override protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
        saveNote();
    }

    private void saveNote() {
        try { app.box.note(note.getText().toString()); } catch (IOException | JSONException e) { toast("The note could not be saved. Is the phone full?"); }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private void pick(Intent i) {
        try { startActivityForResult(i, 1); } catch (ActivityNotFoundException e) { toast("This phone has no file picker"); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (result == RESULT_OK && data != null) add(uris(data.getClipData(), data.getData()));
    }

    private static List<Uri> uris(ClipData clip, Uri one) {
        LinkedHashSet<Uri> all = new LinkedHashSet<>();
        if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) if (clip.getItemAt(i).getUri() != null) all.add(clip.getItemAt(i).getUri());
        if (one != null) all.add(one);
        return new ArrayList<>(all);
    }

    private void shared(Intent i) {
        String action = i.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;
        LinkedHashSet<Uri> all = new LinkedHashSet<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (u != null) all.add(u);
        } else {
            List<Uri> us = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (us != null) all.addAll(us);
        }
        if (all.isEmpty()) all.addAll(uris(i.getClipData(), null));
        CharSequence text = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text != null && text.length() > 0) {
            String now = note.getText().toString();
            note.setText(now.isEmpty() ? text : now + "\n" + text);
            saveNote();
        }
        add(new ArrayList<>(all));
    }

    private void add(List<Uri> uris) {
        ContentResolver from = getContentResolver();
        for (Uri u : uris) {
            // Another app could hand over a path to this app's own private files; only take real shared content.
            if (!ContentResolver.SCHEME_CONTENT.equals(u.getScheme())) { toast("One item could not be read"); continue; }
            synchronized (app) { app.copying++; }
            app.copies.execute(() -> {
                String failed = null, name = "file";
                try {
                    name = name(from, u);
                    try (InputStream in = from.openInputStream(u)) {
                        if (in == null) throw new FileNotFoundException();
                        app.box.add(name, in);
                    }
                } catch (Exception e) { failed = name; }
                synchronized (app) { app.copying--; }
                String f = failed;
                if (f != null) ui.post(() -> toast("Could not add " + f));
            });
        }
    }

    private static String name(ContentResolver from, Uri u) {
        String name = null;
        try (Cursor c = from.query(u, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (RuntimeException e) { /* some apps give no name */ }
        if (name == null || name.trim().isEmpty()) name = "file";
        String type = from.getType(u), ext = type == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
        return name.contains(".") || ext == null ? name : name + "." + ext;
    }

    private void send() {
        if (app.copying > 0) return; // files still coming in would miss this send
        saveNote();
        try {
            if (!app.box.queue(System.currentTimeMillis())) return;
        } catch (IOException | JSONException e) { toast("Could not send. Is the phone full?"); return; }
        note.setText("");
        note.clearFocus();
        getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(note.getWindowToken(), 0);
        app.last = "";
        app.kick();
        show();
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            ui.removeCallbacks(this);
            look();
            show();
            ui.postDelayed(this, 400);
        }
    };

    /** Checks for the Mac when the screen opens, when the Wi-Fi changes, and every 20 seconds after that. */
    private void look() {
        Network wifi = app.wifi();
        long now = SystemClock.elapsedRealtime();
        if (looking || app.sending() || (lookedAt != 0 && Objects.equals(wifi, lookedOn) && now - lookedAt < 20_000)) return;
        lookedAt = now;
        lookedOn = wifi;
        if (wifi == null) { reach = "You're not on Wi-Fi. Anything you send will wait."; return; }
        looking = true;
        app.work.execute(() -> {
            boolean here = false;
            try { here = app.find(wifi, app.sender(wifi)) != null; } catch (Exception e) { android.util.Log.w("PhoneDrop", "look", e); }
            boolean h = here;
            ui.post(() -> {
                reach = h ? "Your Mac is ready" : "Can't reach your Mac. Anything you send will wait.";
                looking = false;
                if (h && !isFinishing() && untried()) app.kick();
            });
        });
    }

    private boolean untried() {
        for (File f : app.box.waiting()) { JSONObject o = Outbox.load(f); if (o != null && o.optString("refused").isEmpty()) return true; }
        return false;
    }

    private void show() {
        if (!link.getText().toString().equals(reach)) link.setText(reach);
        JSONArray files = app.box.draft().optJSONArray("files");
        int n = files.length();
        boolean copying = app.copying > 0, something = n > 0 || note.getText().toString().trim().length() > 0;
        send.setEnabled(!copying && something);
        send.setAlpha(send.isEnabled() ? 1f : .45f);
        String label = copying ? "Adding files" : n == 0 ? something ? "Send note" : "Send" : n == 1 ? "Send 1 file" : "Send " + n + " files";
        if (!send.getText().toString().equals(label)) send.setText(label);
        if (!files.toString().equals(listShown)) {
            listShown = files.toString();
            list.removeAllViews();
            for (int i = 0; i < n; i++) list.addView(row(files.optJSONObject(i)));
        }
        showWaiting();
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(getColor(color));
        return t;
    }

    private Button small(String label, String spoken) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(getColor(R.color.accent));
        b.setContentDescription(spoken);
        b.setMinHeight(dp(48));
        return b;
    }

    private View row(JSONObject f) {
        String file = f.optString("file"), name = f.optString("name");
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(6), 0, dp(6));
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
        if (type != null && (type.startsWith("image/") || type.startsWith("video/"))) {
            ImageView v = new ImageView(this);
            v.setScaleType(ImageView.ScaleType.CENTER_CROP);
            v.setImageBitmap(thumbs.get(file));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(52), dp(52));
            p.setMarginEnd(dp(12));
            r.addView(v, p);
            if (!thumbs.containsKey(file)) app.work.execute(() -> {
                try {
                    File at = app.box.draftFile(file);
                    Size s = new Size(dp(52), dp(52));
                    Bitmap b = type.startsWith("image/") ? ThumbnailUtils.createImageThumbnail(at, s, null) : ThumbnailUtils.createVideoThumbnail(at, s, null);
                    ui.post(() -> { thumbs.put(file, b); v.setImageBitmap(b); });
                } catch (IOException | RuntimeException e) { /* the name is enough */ }
            });
        }
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(name, 16, R.color.ink);
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        words.addView(t);
        words.addView(text(android.text.format.Formatter.formatShortFileSize(this, f.optLong("size")), 14, R.color.soft));
        r.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        Button x = small("Remove", "Remove " + name);
        x.setOnClickListener(v -> {
            try { app.box.remove(file); } catch (IOException | JSONException e) { toast("Could not remove it"); }
            show();
        });
        r.addView(x);
        return r;
    }

    private void showWaiting() {
        List<File> all = app.box.waiting();
        boolean sending = app.sending();
        long total = app.total;
        String top = sending && total > 0 ? "Sending, " + 100 * app.sent / total + "%" : sending ? "Connecting to your Mac"
                : !all.isEmpty() && !app.problem.isEmpty() ? app.problem : all.isEmpty() ? app.last : "";
        StringBuilder key = new StringBuilder(top).append(sending);
        for (File f : all) key.append('|').append(f.getName()).append(Outbox.load(f) == null ? "" : Outbox.load(f).optString("refused"));
        if (key.toString().equals(waitingShown)) return;
        waitingShown = key.toString();
        waiting.removeAllViews();
        if (!top.isEmpty()) waiting.addView(text(top, 17, R.color.ink));
        boolean first = true;
        for (File dir : all) {
            JSONObject o = Outbox.load(dir);
            if (o == null) continue;
            int n = o.optJSONArray("files").length();
            String why = o.optString("refused");
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            String what = (n == 0 ? "Note" : n == 1 ? "1 file" : n + " files") + " from " + DateFormat.getTimeFormat(this).format(new Date(o.optLong("sentAt")));
            r.addView(text(what + (why.isEmpty() ? sending && first ? "" : ", waiting" : ". " + why), 16, why.isEmpty() ? R.color.soft : R.color.warn), new LinearLayout.LayoutParams(0, -2, 1));
            if (!sending) {
                Button x = small("Delete", "Delete " + what);
                x.setOnClickListener(v -> { if (!app.sending()) app.box.delete(dir); show(); });
                r.addView(x);
            }
            waiting.addView(r);
            first = false;
        }
    }
}
