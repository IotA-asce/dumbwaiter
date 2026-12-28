package com.iota.phonedrop;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.*;
import java.util.*;
import javax.net.ssl.*;
import org.json.*;

/** Talks to the Mac. Has no Android code, so app/test runs it against the real receiver. */
final class Sender {
    interface Opener { URLConnection open(URL url) throws IOException; }
    interface Progress { void at(long sent, long total); boolean stopped(); }

    /** The Mac answered and said no. Trying again soon will not help. */
    static final class Refused extends IOException { Refused(String why) { super(why); } }

    private final String token;
    private final SSLSocketFactory tls;
    private final Opener opener;

    Sender(String token, InputStream macCertificate, Opener opener) throws Exception {
        this.token = token;
        this.opener = opener;
        final X509Certificate mac = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(macCertificate);
        SSLContext c = SSLContext.getInstance("TLS");
        // Trust exactly one certificate: the one made on this Mac. Nothing is sent to anyone else.
        c.init(null, new TrustManager[] { new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException { throw new CertificateException(); }
            public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
                if (chain == null || chain.length == 0 || !Arrays.equals(chain[0].getEncoded(), mac.getEncoded())) throw new CertificateException("Not your Mac");
            }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        } }, null);
        tls = c.getSocketFactory();
    }

    private HttpsURLConnection open(String host, int port, String path, int readMs) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) opener.open(new URL("https", host, port, path));
        c.setSSLSocketFactory(tls);
        c.setHostnameVerifier((name, session) -> true); // the address changes; the certificate is the identity
        c.setConnectTimeout(3000);
        c.setReadTimeout(readMs);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("X-Drop-Token", token);
        c.setRequestProperty("Connection", "close");
        return c;
    }

    boolean isMac(String host, int port) {
        try {
            HttpsURLConnection c = open(host, port, "/hello", 4000);
            try { return c.getResponseCode() == 200; } finally { c.disconnect(); }
        } catch (IOException e) { return false; }
    }

    /** Sends one batch folder: send.json plus the files it names. Safe to repeat after any failure. */
    void send(String host, int port, File dir, JSONObject batch, Progress progress) throws IOException, JSONException {
        String base = "/batch/" + batch.getString("id");
        JSONArray files = batch.getJSONArray("files"), wire = new JSONArray();
        long total = 0, sent = 0;
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.getJSONObject(i);
            total += f.getLong("size");
            wire.put(new JSONObject().put("name", f.getString("name")).put("size", f.getLong("size")));
        }
        byte[] plan = new JSONObject().put("note", batch.optString("note")).put("sentAt", batch.getLong("sentAt")).put("files", wire)
                .toString().getBytes(StandardCharsets.UTF_8);
        JSONObject reply = post(host, port, base + "/start", new ByteArrayInputStream(plan), plan.length, null, 0, 0);
        if (reply.getBoolean("done")) return;
        Set<Integer> have = new HashSet<>();
        JSONArray h = reply.getJSONArray("have");
        for (int i = 0; i < h.length(); i++) have.add(h.getInt(i));
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.getJSONObject(i);
            long size = f.getLong("size");
            if (!have.contains(i))
                try (InputStream in = new FileInputStream(new File(dir, f.getString("file")))) {
                    post(host, port, base + "/file/" + i, in, size, progress, sent, total);
                }
            sent += size;
            progress.at(sent, total);
        }
        post(host, port, base + "/finish", new ByteArrayInputStream(new byte[0]), 0, null, 0, 0);
    }

    private JSONObject post(String host, int port, String path, InputStream in, long size, Progress p, long before, long total) throws IOException, JSONException {
        HttpsURLConnection c = open(host, port, path, 60000);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(size);
            try (OutputStream out = c.getOutputStream()) {
                byte[] b = new byte[1 << 16];
                long done = 0;
                for (int n; (n = in.read(b)) > 0; ) {
                    if (p != null && p.stopped()) throw new InterruptedIOException("Stopped");
                    out.write(b, 0, n);
                    done += n;
                    if (p != null) p.at(before + done, total);
                }
            }
            int code = c.getResponseCode();
            String text = read(code < 400 ? c.getInputStream() : c.getErrorStream());
            if (code == 200) return new JSONObject(text);
            String why;
            try { why = new JSONObject(text).getString("error"); } catch (JSONException e) { why = "The Mac answered " + code; }
            throw new Refused(why);
        } finally { c.disconnect(); }
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
