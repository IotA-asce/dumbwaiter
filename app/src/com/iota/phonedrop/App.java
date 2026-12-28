package com.iota.phonedrop;

import android.app.Application;
import android.app.job.*;
import android.content.*;
import android.net.*;
import android.net.nsd.*;
import android.util.Log;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Shared state: the outbox, finding the Mac, and one sending run at a time. */
public final class App extends Application {
    static final int SEND_NOW = 1, KEEP_TRYING = 2;
    private static final String SERVICE = "_phonedrop._tcp";

    final ExecutorService copies = Executors.newSingleThreadExecutor(), work = Executors.newCachedThreadPool();
    Outbox box;
    volatile int copying;
    volatile String problem = "", last = "";
    volatile long sent, total;
    private boolean sending, again;
    private volatile int owner;
    private volatile boolean stop;

    @Override public void onCreate() {
        super.onCreate();
        box = new Outbox(getFilesDir());
        box.tidy();
    }

    String asset(String name) throws IOException {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        }
    }

    Sender sender(Network wifi) throws Exception {
        try (InputStream cert = getAssets().open("mac.pem")) { return new Sender(asset("token"), cert, wifi::openConnection); }
    }

    @SuppressWarnings("deprecation")
    Network wifi() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return n;
        }
        return null;
    }

    /** The address that worked last time, then whoever announces the service. Null if the Mac is not here. */
    InetSocketAddress find(Network wifi, Sender sender) throws Exception {
        SharedPreferences p = getSharedPreferences("mac", MODE_PRIVATE);
        String[] first = asset("address").split(" ");
        String host = p.getString("host", first[0]);
        int port = p.getInt("port", Integer.parseInt(first[1]));
        if (sender.isMac(host, port)) return InetSocketAddress.createUnresolved(host, port);

        BlockingQueue<InetSocketAddress> found = new LinkedBlockingQueue<>();
        NsdManager nsd = getSystemService(NsdManager.class);
        List<NsdManager.ServiceInfoCallback> watching = Collections.synchronizedList(new ArrayList<>());
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            public void onServiceFound(NsdServiceInfo s) {
                NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
                    public void onServiceUpdated(NsdServiceInfo i) {
                        for (InetAddress a : i.getHostAddresses())
                            if (a instanceof Inet4Address) found.add(InetSocketAddress.createUnresolved(a.getHostAddress(), i.getPort()));
                    }
                    public void onServiceLost() {}
                    public void onServiceInfoCallbackRegistrationFailed(int e) { watching.remove(this); }
                    public void onServiceInfoCallbackUnregistered() {}
                };
                watching.add(cb);
                try { nsd.registerServiceInfoCallback(s, Runnable::run, cb); } catch (RuntimeException e) { watching.remove(cb); }
            }
            public void onServiceLost(NsdServiceInfo s) {}
            public void onDiscoveryStarted(String t) {}
            public void onDiscoveryStopped(String t) {}
            public void onStartDiscoveryFailed(String t, int e) { Log.w("PhoneDrop", "discovery failed " + e); }
            public void onStopDiscoveryFailed(String t, int e) {}
        };
        nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, wifi, Runnable::run, listener);
        try {
            Set<InetSocketAddress> tried = new HashSet<>();
            long end = System.nanoTime() + 8_000_000_000L;
            for (long left; (left = end - System.nanoTime()) > 0; ) {
                InetSocketAddress a = found.poll(left, TimeUnit.NANOSECONDS);
                if (a == null) break;
                if (tried.add(a) && sender.isMac(a.getHostString(), a.getPort())) {
                    p.edit().putString("host", a.getHostString()).putInt("port", a.getPort()).apply();
                    return a;
                }
            }
            return null;
        } finally {
            try { nsd.stopServiceDiscovery(listener); } catch (RuntimeException e) { /* it never started */ }
            for (NsdManager.ServiceInfoCallback cb : new ArrayList<>(watching))
                try { nsd.unregisterServiceInfoCallback(cb); } catch (RuntimeException e) { /* already gone */ }
        }
    }

    /** Sends now if the phone is on Wi-Fi, and leaves a repeating job behind for as long as something is waiting. */
    void kick() {
        if (box.waiting().isEmpty()) return;
        JobScheduler js = getSystemService(JobScheduler.class);
        ComponentName service = new ComponentName(this, SendJob.class);
        NetworkRequest onWifi = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
        if (js.getPendingJob(KEEP_TRYING) == null)
            js.schedule(new JobInfo.Builder(KEEP_TRYING, service).setRequiredNetwork(onWifi).setPeriodic(15 * 60_000L).setPersisted(true).build());
        synchronized (this) { if (sending) { again = true; return; } }
        js.schedule(new JobInfo.Builder(SEND_NOW, service).setRequiredNetwork(onWifi).setUserInitiated(true).build());
    }

    synchronized boolean sending() { return sending; }

    void stop(int job) { if (owner == job) stop = true; }

    void run(int job, Network wifi) {
        synchronized (this) {
            if (sending) { again = true; return; }
            sending = true; again = false; stop = false; owner = job;
        }
        while (true) {
            boolean ok = false;
            try { ok = drain(wifi != null ? wifi : wifi()); }
            catch (Exception e) { Log.w("PhoneDrop", "send", e); problem = "The connection dropped. It will carry on by itself."; }
            synchronized (this) {
                if (again && ok && !stop) { again = false; continue; }
                sending = false; sent = total = 0;
                break;
            }
        }
        if (box.waiting().isEmpty()) getSystemService(JobScheduler.class).cancel(KEEP_TRYING);
    }

    private boolean drain(Network wifi) throws Exception {
        if (wifi == null) return false;
        Sender sender = sender(wifi);
        InetSocketAddress mac = find(wifi, sender);
        if (mac == null) { problem = "Your Mac isn't on this Wi-Fi, or it's asleep."; return false; }
        problem = "";
        Set<File> tried = new HashSet<>();
        while (true) {
            File next = null;
            for (File f : box.waiting()) if (!tried.contains(f)) { next = f; break; }
            if (next == null) return true;
            tried.add(next);
            JSONObject batch = Outbox.load(next);
            if (batch == null) continue;
            try {
                sender.send(mac.getHostString(), mac.getPort(), next, batch, new Sender.Progress() {
                    public void at(long s, long t) { sent = s; total = t; }
                    public boolean stopped() { return stop; }
                });
                box.delete(next);
                int n = batch.getJSONArray("files").length();
                last = "On your Mac at " + android.text.format.DateFormat.getTimeFormat(this).format(new Date())
                        + ": " + (n == 0 ? "note" : n == 1 ? "1 file" : n + " files");
            } catch (Sender.Refused e) { box.refused(next, e.getMessage()); }
            catch (FileNotFoundException e) { box.refused(next, "A file is missing on the phone. Delete this and send it again."); }
        }
    }
}
