package com.iota.phonedrop;

import java.io.*;
import java.net.URL;
import java.nio.file.*;
import java.util.*;
import org.json.*;

/** The app's own outbox and sender against a real receiver. Args: port, private dir, impostor port, inbox. */
public class ClientTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); System.out.println("ok  " + what); }
    static final class Quiet implements Sender.Progress {
        long stopAt = Long.MAX_VALUE, seen;
        public void at(long s, long t) { seen = s; }
        public boolean stopped() { return seen >= stopAt; }
    }
    static File only(String inbox, String id) throws Exception {
        File hit = null;
        for (File d : new File(inbox).listFiles()) if (!d.getName().startsWith(".") && Outbox.load(d).getString("id").equals(id)) { if (hit != null) throw new AssertionError("two copies"); hit = d; }
        return hit;
    }
    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]), fake = Integer.parseInt(a[2]);
        String token = new String(Files.readAllBytes(Paths.get(a[1], "token"))).trim();
        Sender s = new Sender(token, new FileInputStream(a[1] + "/mac.pem"), URL::openConnection);
        check(s.isMac("127.0.0.1", port), "finds the Mac");
        check(!s.isMac("127.0.0.1", fake), "refuses another machine with its own certificate");
        check(!s.isMac("127.0.0.1", 1), "nobody there is not the Mac");
        check(!new Sender("wrong", new FileInputStream(a[1] + "/mac.pem"), URL::openConnection).isMac("127.0.0.1", port), "an unpaired phone is refused");

        File home = Files.createTempDirectory("drop").toFile();
        Outbox box = new Outbox(home);
        check(!box.queue(1), "an empty draft is not sent");
        byte[] big = new byte[40_000_000]; new Random(1).nextBytes(big);
        box.add("one.txt", new ByteArrayInputStream("one".getBytes()));
        box.add("video é.mp4", new ByteArrayInputStream(big));
        box.add("gone.txt", new ByteArrayInputStream("x".getBytes()));
        box.remove(box.draft().getJSONArray("files").getJSONObject(2).getString("file"));
        box.note("cut this to ten seconds");
        new File(home, "draft/leftover").createNewFile();
        box = new Outbox(home); box.tidy(); // the app was closed and opened again
        check(box.draft().getJSONArray("files").length() == 2 && !new File(home, "draft/leftover").exists(), "the draft survives a restart");
        check(box.queue(System.currentTimeMillis()) && box.waiting().size() == 1 && box.draft().getJSONArray("files").length() == 0, "queued, with a new empty draft");

        File dir = box.waiting().get(0); JSONObject batch = Outbox.load(dir); String id = batch.getString("id");
        try { s.send("127.0.0.1", fake, dir, batch, new Quiet()); check(false, "sent to an impostor"); } catch (IOException e) { check(true, "sends nothing to an impostor"); }
        Quiet cut = new Quiet(); cut.stopAt = 10_000_000;
        try { s.send("127.0.0.1", port, dir, batch, cut); check(false, "was not cut"); } catch (InterruptedIOException e) { check(only(a[3], id) == null, "a cut send does not appear on the Mac"); }
        long t = System.nanoTime();
        s.send("127.0.0.1", port, dir, batch, new Quiet());
        System.out.printf("    40 MB in %.2f s%n", (System.nanoTime() - t) / 1e9);
        File got = only(a[3], id);
        check(Arrays.equals(Files.readAllBytes(new File(got, "video é.mp4").toPath()), big) && new String(Files.readAllBytes(new File(got, "note.txt").toPath())).equals("cut this to ten seconds"), "the rest arrives intact with the note");
        s.send("127.0.0.1", port, dir, batch, new Quiet()); check(only(a[3], id) != null, "sending again makes no copy");
        box.delete(dir); check(box.waiting().isEmpty() && !dir.exists(), "the phone's copy is cleared");

        box.note("just words"); box.queue(System.currentTimeMillis()); dir = box.waiting().get(0);
        s.send("127.0.0.1", port, dir, Outbox.load(dir), new Quiet()); check(only(a[3], Outbox.load(dir).getString("id")) != null, "a note alone arrives");
        JSONObject huge = new JSONObject().put("id", "ab".repeat(16)).put("sentAt", 1).put("files", new JSONArray().put(new JSONObject().put("file", "x").put("name", "x").put("size", 1L << 50)));
        try { s.send("127.0.0.1", port, dir, huge, new Quiet()); check(false, "took it"); } catch (Sender.Refused e) { check(e.getMessage().equals("Your Mac is nearly full"), "the phone is told why it was refused"); }
    }
}
