package com.iota.phonedrop;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.*;

/**
 * Files on the phone. draft/ is what is being prepared; outbox/ holds one folder per send until the Mac has it.
 * Shared files are copied in at once, because permission to read them ends when the screen closes.
 * No Android code here either.
 */
final class Outbox {
    private final File draft, out;

    Outbox(File home) {
        draft = new File(home, "draft");
        out = new File(home, "outbox");
        draft.mkdirs();
        out.mkdirs();
    }

    static JSONObject load(File dir) {
        try {
            return new JSONObject(new String(Files.readAllBytes(new File(dir, "send.json").toPath()), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) { return null; }
    }

    private static void store(File dir, JSONObject o) throws IOException {
        File tmp = new File(dir, "send.tmp");
        try (FileOutputStream f = new FileOutputStream(tmp)) {
            f.write(o.toString().getBytes(StandardCharsets.UTF_8));
            f.getFD().sync();
        }
        Files.move(tmp.toPath(), new File(dir, "send.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    synchronized JSONObject draft() {
        JSONObject d = load(draft);
        try { return d != null ? d : new JSONObject().put("note", "").put("files", new JSONArray()); }
        catch (JSONException e) { throw new IllegalStateException(e); }
    }

    File draftFile(String file) { return new File(draft, file); }

    /** Copies without holding the lock, so the screen stays quick while a long video comes in. */
    void add(String name, InputStream in) throws IOException, JSONException {
        String file = UUID.randomUUID().toString();
        File to = new File(draft, file);
        try (OutputStream o = new FileOutputStream(to)) {
            byte[] b = new byte[1 << 16];
            for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
        } catch (IOException | RuntimeException e) { to.delete(); throw e; }
        synchronized (this) {
            JSONObject d = draft();
            d.getJSONArray("files").put(new JSONObject().put("file", file).put("name", name).put("size", to.length()));
            store(draft, d);
        }
    }

    synchronized void remove(String file) throws IOException, JSONException {
        JSONObject d = draft();
        JSONArray keep = new JSONArray(), all = d.getJSONArray("files");
        for (int i = 0; i < all.length(); i++) if (!all.getJSONObject(i).getString("file").equals(file)) keep.put(all.getJSONObject(i));
        store(draft, d.put("files", keep));
        new File(draft, file).delete();
    }

    synchronized void note(String text) throws IOException, JSONException {
        JSONObject d = draft();
        if (!d.optString("note").equals(text)) store(draft, d.put("note", text));
    }

    /** The draft becomes a waiting send in one rename, so it is never half in the outbox. */
    synchronized boolean queue(long now) throws IOException, JSONException {
        JSONObject d = draft();
        if (d.getJSONArray("files").length() == 0 && d.optString("note").trim().isEmpty()) return false;
        String id = UUID.randomUUID().toString().replace("-", "");
        store(draft, d.put("id", id).put("sentAt", now));
        Files.move(draft.toPath(), new File(out, now + "-" + id).toPath(), StandardCopyOption.ATOMIC_MOVE);
        draft.mkdirs();
        return true;
    }

    synchronized List<File> waiting() {
        File[] all = out.listFiles();
        List<File> r = new ArrayList<>();
        if (all != null) for (File f : all) if (load(f) != null) r.add(f);
        Collections.sort(r);
        return r;
    }

    synchronized void refused(File dir, String why) {
        JSONObject o = load(dir);
        try { if (o != null) store(dir, o.put("refused", why)); } catch (IOException | JSONException e) { /* shown next time */ }
    }

    synchronized void delete(File dir) {
        new File(dir, "send.json").delete(); // first, so a half-deleted send is never sent
        File[] all = dir.listFiles();
        if (all != null) for (File f : all) f.delete();
        dir.delete();
    }

    /** Copies cut off when the app was closed. Call once at start, before anything is added. */
    synchronized void tidy() {
        Set<String> keep = new HashSet<>();
        keep.add("send.json");
        JSONArray f = draft().optJSONArray("files");
        for (int i = 0; f != null && i < f.length(); i++) keep.add(f.optJSONObject(i).optString("file"));
        File[] all = draft.listFiles();
        if (all != null) for (File x : all) if (!keep.contains(x.getName())) x.delete();
        File[] sends = out.listFiles();
        if (sends != null) for (File s : sends) if (load(s) == null) delete(s);
    }
}
