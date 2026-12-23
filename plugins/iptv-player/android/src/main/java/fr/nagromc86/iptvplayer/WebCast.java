package fr.nagromc86.iptvplayer;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * « Navigateur web (ce Wi-Fi) »: the phone serves a web page on the home network (http://192.168.x.y:8080).
 * Any browser on the same Wi-Fi opens it and plays what the app sends there.
 * - live channels in MPEG-TS: ONE connection to the provider, shared by every browser watching;
 * - live channels in HLS: playlists and segments relayed by the phone;
 * - films and episodes: the file relayed with seeking (Range), each browser on its own.
 * A 4-digit code, shown in the app, is asked by the page before anything plays (the QR code fills it in).
 */
final class WebCast {

    private static final int[] PORTS = {8080, 8090, 8765, 18080, 28080};
    private static ServerSocket server;
    private static final ExecutorService pool = Executors.newCachedThreadPool();
    static volatile int port;
    static volatile String code = "";
    private static Context app;

    /* what plays now: kind "" = nothing, "ts", "hls" or "file" */
    static volatile int gen;
    static volatile String kind = "";
    static volatile String url = "";
    static volatile String alt = "";
    static volatile String mime = "video/mp4";
    static volatile String title = "";
    static volatile String sub = "";
    static volatile String image = "";
    static volatile String ua = "";
    static volatile long startMs;

    /* phone → browsers */
    static volatile boolean paused;
    static volatile int seekSeq;
    static volatile long seekMs;

    /* browsers → phone: id → {last report time, position ms, duration ms, state 0 buffering 1 playing 2 paused 3 ended} */
    static final Map<String, long[]> viewers = new ConcurrentHashMap<>();

    private WebCast() {}

    /** Starts the server (once) and returns its address on the Wi-Fi, or null when the phone has no local address. */
    static synchronized String start(Context ctx) throws IOException {
        if (app == null) {
            app = ctx.getApplicationContext();
        }
        if (code.isEmpty()) {
            SharedPreferences p = app.getSharedPreferences("tvs_webcast", Context.MODE_PRIVATE);
            code = p.getString("code", "");
            if (code.length() != 4) {
                code = String.format(Locale.ROOT, "%04d", new java.security.SecureRandom().nextInt(10000));
                p.edit().putString("code", code).apply();
            }
        }
        if (server == null || server.isClosed()) {
            IOException last = null;
            for (int p : PORTS) {
                try {
                    ServerSocket s = new ServerSocket();
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress(p));
                    server = s;
                    port = p;
                    last = null;
                    break;
                } catch (IOException e) {
                    last = e;
                }
            }
            if (last != null) {
                throw last;
            }
            final ServerSocket s = server;
            Thread t = new Thread(() -> {
                while (!s.isClosed()) {
                    try {
                        Socket c = s.accept();
                        pool.execute(() -> handle(c));
                    } catch (IOException e) {
                        break;
                    }
                }
            }, "webcast");
            t.setDaemon(true);
            t.start();
        }
        return address();
    }

    static String address() {
        String ip = SubServer.lanIp();
        return ip == null || port == 0 ? null : "http://" + ip + ":" + port;
    }

    static synchronized void play(String u, String a, String m, boolean live, String t, String s, String img, String agent, long start) {
        url = u == null ? "" : u;
        alt = a == null ? "" : a;
        mime = m == null || m.isEmpty() ? "video/mp4" : m;
        title = t == null ? "" : t;
        sub = s == null ? "" : s;
        image = img == null ? "" : img;
        ua = agent == null ? "" : agent;
        startMs = live ? 0 : Math.max(0, start);
        String ext = ext(url);
        kind = !live ? "file" : "m3u8".equals(ext) ? "hls" : "ts";
        paused = false;
        viewers.clear();
        gen++;
        stopHub();
        locks(true);
    }

    static synchronized void stopMedia() {
        kind = "";
        url = "";
        alt = "";
        title = "";
        sub = "";
        image = "";
        paused = false;
        gen++;
        stopHub();
        locks(false);
    }

    private static android.os.PowerManager.WakeLock wake;
    private static android.net.wifi.WifiManager.WifiLock wifi;
    private static android.net.wifi.WifiManager.WifiLock wifiFast;

    /**
     * While something plays, the phone keeps its Wi-Fi at full speed and its processor awake, also with the screen
     * off: without this Android puts the Wi-Fi in power saving after a few seconds and the browser's video stutters.
     */
    private static void locks(boolean on) {
        try {
            if (on && app != null) {
                if (wake == null) {
                    android.os.PowerManager pm = (android.os.PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    wake = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "tvstreamy:webcast");
                    wake.setReferenceCounted(false);
                }
                wake.acquire(6 * 3600 * 1000L);
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) app.getSystemService(Context.WIFI_SERVICE);
                if (wifi == null) {
                    wifi = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tvstreamy:webcast");
                    wifi.setReferenceCounted(false);
                }
                wifi.acquire();
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    if (wifiFast == null) {
                        wifiFast = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "tvstreamy:webcast-ll");
                        wifiFast.setReferenceCounted(false);
                    }
                    wifiFast.acquire();
                }
            } else {
                if (wake != null && wake.isHeld()) {
                    wake.release();
                }
                if (wifi != null && wifi.isHeld()) {
                    wifi.release();
                }
                if (wifiFast != null && wifiFast.isHeld()) {
                    wifiFast.release();
                }
            }
        } catch (Exception ignored) {
            // locks are a comfort, not a requirement
        }
    }

    static void control(String action, long ms) {
        switch (action) {
            case "pause":
                paused = true;
                break;
            case "play":
                paused = false;
                break;
            case "seek":
                seekMs = ms;
                seekSeq++;
                break;
            default:
                break;
        }
    }

    /** For the app: [state, position, duration, viewers]. Nobody watching yet = still "buffering" (waiting for a browser). */
    static Object[] status() {
        long now = System.currentTimeMillis();
        long[] best = null;
        int n = 0;
        for (long[] v : viewers.values()) {
            if (now - v[0] > 7000) {
                continue;
            }
            n++;
            if (best == null || v[0] > best[0]) {
                best = v;
            }
        }
        if (kind.isEmpty()) {
            return new Object[] {"idle", 0L, 0L, n};
        }
        if (best == null) {
            return new Object[] {"buffering", startMs, 0L, 0};
        }
        String st = best[3] == 1 ? "playing" : best[3] == 2 ? "paused" : best[3] == 3 ? "finished" : "buffering";
        return new Object[] {st, best[1], best[2], n};
    }

    /* ---------------- HTTP ---------------- */

    private static void handle(Socket s) {
        try {
            s.setSoTimeout(30000);
            try {
                // a big send window: the Wi-Fi's short hiccups are absorbed instead of stalling the video
                s.setSendBufferSize(1 << 20);
                s.setTcpNoDelay(true);
            } catch (IOException ignored) {
                // system default
            }
            InputStream in = s.getInputStream();
            String line = readLine(in);
            if (line == null) {
                s.close();
                return;
            }
            String range = null;
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int c = h.indexOf(':');
                if (c > 0 && h.substring(0, c).trim().equalsIgnoreCase("Range")) {
                    range = h.substring(c + 1).trim();
                }
            }
            String[] parts = line.split(" ");
            String target = parts.length > 1 ? parts[1] : "/";
            String method = parts[0];
            String path = target;
            Map<String, String> q = new HashMap<>();
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                for (String kv : target.substring(qi + 1).split("&")) {
                    int e = kv.indexOf('=');
                    try {
                        if (e > 0) {
                            q.put(kv.substring(0, e), URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
                        }
                    } catch (Exception ignored) {
                        // bad query value
                    }
                }
            }
            OutputStream o = s.getOutputStream();
            if (path.equals("/") || path.equals("/index.html")) {
                asset(o, "webcast/index.html", "text/html; charset=utf-8");
            } else if (path.equals("/p/mpegts.js") || path.equals("/p/hls.js")) {
                asset(o, "webcast" + path.substring(2), "application/javascript");
            } else if (!code.equals(q.get("k"))) {
                simple(o, 403, "text/plain", "code");
            } else if (path.equals("/state")) {
                simple(o, 200, "application/json", state());
            } else if (path.equals("/report")) {
                report(q);
                simple(o, 204, "text/plain", "");
            } else if (path.equals("/live.ts")) {
                liveTs(o);
            } else if (path.equals("/hls.m3u8")) {
                String u = q.get("u");
                if (u == null || u.isEmpty()) {
                    u = "hls".equals(kind) ? url : alt;
                }
                playlist(o, u, q.get("k"));
            } else if (path.equals("/seg")) {
                proxy(o, q.get("u"), null, null, method);
            } else if (path.equals("/file")) {
                if (LocalFile.is(url)) {
                    s.setSoTimeout(0);
                    LocalFile.serve(o, url, range, mime, method, "Cache-Control: no-store\r\n");
                } else {
                    proxy(o, url, range, mime, method);
                }
            } else {
                simple(o, 404, "text/plain", "");
            }
        } catch (Exception ignored) {
            // the browser went away
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
                // closed
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                b.write(c);
            }
            if (b.size() > 8192) {
                break;
            }
        }
        if (c == -1 && b.size() == 0) {
            return null;
        }
        return b.toString("UTF-8");
    }

    private static String json(String v) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : v.toCharArray()) {
            if (ch == '"' || ch == '\\') {
                b.append('\\').append(ch);
            } else if (ch < 0x20) {
                b.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
            } else {
                b.append(ch);
            }
        }
        return b.append('"').toString();
    }

    private static String state() {
        return "{\"gen\":" + gen + ",\"kind\":" + json(kind) + ",\"title\":" + json(title) + ",\"sub\":" + json(sub)
                + ",\"image\":" + json(image) + ",\"mime\":" + json(mime) + ",\"startMs\":" + startMs
                + ",\"alt\":" + (!alt.isEmpty() && "m3u8".equals(ext(alt))) + ",\"paused\":" + paused
                + ",\"seekSeq\":" + seekSeq + ",\"seekMs\":" + seekMs + ",\"local\":" + LocalFile.is(url) + "}";
    }

    private static void report(Map<String, String> q) {
        String id = q.get("id");
        if (id == null || id.isEmpty() || id.length() > 40) {
            return;
        }
        try {
            if (Integer.parseInt(q.getOrDefault("g", "-1")) != gen) {
                return;
            }
        } catch (NumberFormatException e) {
            return;
        }
        String st = q.getOrDefault("st", "");
        long[] v = new long[] {System.currentTimeMillis(), num(q.get("pos")), num(q.get("dur")),
                "playing".equals(st) ? 1 : "paused".equals(st) ? 2 : "ended".equals(st) ? 3 : 0};
        if (viewers.size() < 50 || viewers.containsKey(id)) {
            viewers.put(id, v);
        }
    }

    private static long num(String s) {
        try {
            return s == null ? 0 : (long) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void head(OutputStream o, int status, String type, long len, String extra) throws IOException {
        String reason = status == 200 ? "OK" : status == 206 ? "Partial Content" : status == 204 ? "No Content" : status == 403 ? "Forbidden" : status == 404 ? "Not Found" : "Error";
        StringBuilder b = new StringBuilder("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        if (type != null) {
            b.append("Content-Type: ").append(type).append("\r\n");
        }
        if (len >= 0) {
            b.append("Content-Length: ").append(len).append("\r\n");
        }
        if (extra != null) {
            b.append(extra);
        }
        b.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
        o.write(b.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static void simple(OutputStream o, int status, String type, String body) throws IOException {
        byte[] d = body.getBytes(StandardCharsets.UTF_8);
        head(o, status, type, d.length, null);
        o.write(d);
        o.flush();
    }

    private static void asset(OutputStream o, String name, String type) throws IOException {
        if (app == null) {
            simple(o, 404, "text/plain", "");
            return;
        }
        try (InputStream a = app.getAssets().open(name)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = a.read(buf)) > 0) {
                b.write(buf, 0, n);
            }
            head(o, 200, type, b.size(), null);
            b.writeTo(o);
            o.flush();
        }
    }

    /** Opens the provider's address, following redirections (also http ↔ https, which Java does not do by itself). */
    private static HttpURLConnection open(String u, String range) throws IOException {
        for (int i = 0; i < 6; i++) {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(12000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", ua.isEmpty() ? "Mozilla/5.0 (Linux; Android) LecteurIPTV/1.0" : ua);
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                u = new URL(new URL(u), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            return c;
        }
        throw new IOException("trop de redirections");
    }

    /** Films, episodes and HLS segments: the browser's request is passed on, with its Range for seeking. */
    private static void proxy(OutputStream o, String u, String range, String type, String method) throws IOException {
        if (u == null || u.isEmpty()) {
            simple(o, 404, "text/plain", "");
            return;
        }
        HttpURLConnection c = open(u, range);
        try {
            int st = c.getResponseCode();
            if (st != 200 && st != 206) {
                simple(o, st == 404 ? 404 : 502, "text/plain", "upstream " + st);
                return;
            }
            StringBuilder extra = new StringBuilder();
            String cr = c.getHeaderField("Content-Range");
            if (cr != null && st == 206) {
                extra.append("Content-Range: ").append(cr).append("\r\n");
            }
            extra.append("Accept-Ranges: bytes\r\n");
            String ct = type != null ? type : c.getContentType();
            head(o, st, ct == null ? "application/octet-stream" : ct, c.getContentLengthLong(), extra.toString());
            if ("HEAD".equals(method)) {
                return;
            }
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    o.write(buf, 0, n);
                }
                o.flush();
            }
        } finally {
            c.disconnect();
        }
    }

    /** HLS: the playlist with every address rewritten to go through the phone. */
    private static void playlist(OutputStream o, String u, String k) throws IOException {
        if (u == null || u.isEmpty()) {
            simple(o, 404, "text/plain", "");
            return;
        }
        HttpURLConnection c = open(u, null);
        String text;
        URL base;
        try {
            if (c.getResponseCode() != 200) {
                simple(o, 502, "text/plain", "upstream " + c.getResponseCode());
                return;
            }
            base = c.getURL();
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0 && b.size() < 4_000_000) {
                    b.write(buf, 0, n);
                }
                text = b.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
        StringBuilder out = new StringBuilder();
        java.util.regex.Pattern uri = java.util.regex.Pattern.compile("URI=\"([^\"]+)\"");
        for (String line : text.split("\r?\n")) {
            String t = line.trim();
            if (t.isEmpty()) {
                out.append('\n');
            } else if (t.startsWith("#")) {
                java.util.regex.Matcher m = uri.matcher(t);
                StringBuffer sb = new StringBuffer();
                while (m.find()) {
                    String abs = new URL(base, m.group(1)).toString();
                    m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement("URI=\"" + local(abs, k) + "\""));
                }
                m.appendTail(sb);
                out.append(sb).append('\n');
            } else {
                out.append(local(new URL(base, t).toString(), k)).append('\n');
            }
        }
        simple(o, 200, "application/vnd.apple.mpegurl", out.toString());
    }

    private static String local(String abs, String k) throws IOException {
        String e = URLEncoder.encode(abs, "UTF-8");
        String kk = URLEncoder.encode(k == null ? "" : k, "UTF-8");
        return (abs.toLowerCase(Locale.ROOT).contains(".m3u8") ? "/hls.m3u8?k=" : "/seg?k=") + kk + "&u=" + e;
    }

    private static String ext(String u) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\.([a-z0-9]{2,4})(?:\\?|$)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(u == null ? "" : u);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : "";
    }

    /* ---------------- live MPEG-TS: one connection to the provider, shared ---------------- */

    private static Hub hub;
    private static final byte[] END = new byte[0];

    private static synchronized Hub hub() {
        if (hub == null || hub.stopped || hub.gen != gen) {
            if (hub != null) {
                hub.stop();
            }
            hub = new Hub(url, gen);
            Thread t = new Thread(hub, "webcast-live");
            t.setDaemon(true);
            t.start();
        }
        return hub;
    }

    private static synchronized void stopHub() {
        if (hub != null) {
            hub.stop();
            hub = null;
        }
    }

    private static void liveTs(OutputStream o) throws IOException {
        if (!"ts".equals(kind)) {
            simple(o, 404, "text/plain", "");
            return;
        }
        Hub h = hub();
        Out q = new Out();
        h.outs.add(q);
        try {
            head(o, 200, "video/mp2t", -1, null);
            o.flush();
            while (true) {
                byte[] b;
                try {
                    b = q.poll(25);
                } catch (InterruptedException e) {
                    break;
                }
                if (b == null || b == END) {
                    break;
                }
                o.write(b);
                if (q.isEmpty()) {
                    o.flush();
                }
            }
        } finally {
            h.outs.remove(q);
            h.lastClient = System.currentTimeMillis();
        }
    }

    /**
     * What is waiting for one browser. Counted in bytes, not in pieces: up to 24 MB (about 30 s to a minute of an HD
     * channel) so that a Wi-Fi hiccup is caught up afterwards instead of cutting the browser off.
     */
    static final class Out {
        static final long MAX = 24L * 1024 * 1024;
        private final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>();
        private final java.util.concurrent.atomic.AtomicLong bytes = new java.util.concurrent.atomic.AtomicLong();

        boolean offer(byte[] b) {
            if (b != END && bytes.get() + b.length > MAX) {
                return false;
            }
            bytes.addAndGet(b.length);
            return q.offer(b);
        }

        byte[] poll(int seconds) throws InterruptedException {
            byte[] b = q.poll(seconds, TimeUnit.SECONDS);
            if (b != null) {
                bytes.addAndGet(-b.length);
            }
            return b;
        }

        boolean isEmpty() {
            return q.isEmpty();
        }

        void end() {
            q.clear();
            bytes.set(0);
            q.offer(END);
        }
    }

    static final class Hub implements Runnable {
        final String src;
        final int gen;
        final List<Out> outs = new CopyOnWriteArrayList<>();
        volatile boolean stopped;
        volatile long lastClient = System.currentTimeMillis();
        private volatile HttpURLConnection conn;

        Hub(String src, int gen) {
            this.src = src;
            this.gen = gen;
        }

        void stop() {
            stopped = true;
            HttpURLConnection c = conn;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignored) {
                    // already closed
                }
            }
            for (Out q : outs) {
                q.end();
            }
        }

        @Override
        public void run() {
            int fails = 0;
            byte[] buf = new byte[188 * 1400];
            long lastPush = System.currentTimeMillis();
            while (!stopped && fails < 8) {
                try {
                    HttpURLConnection c = open(src, null);
                    conn = c;
                    if (c.getResponseCode() != 200) {
                        throw new IOException("http " + c.getResponseCode());
                    }
                    InputStream in = c.getInputStream();
                    int have = 0;
                    boolean synced = false;
                    while (!stopped) {
                        int n = in.read(buf, have, buf.length - have);
                        if (n < 0) {
                            break;
                        }
                        have += n;
                        fails = 0;
                        int startAt = 0;
                        if (!synced) {
                            while (startAt < have && buf[startAt] != 0x47) {
                                startAt++;
                            }
                            if (startAt >= have) {
                                have = 0;
                                continue;
                            }
                            synced = true;
                        }
                        int whole = ((have - startAt) / 188) * 188;
                        // pieces of at least 32 KB (or every 120 ms): fewer, bigger writes on the Wi-Fi
                        boolean push = whole >= 188 * 175 || (whole > 0 && System.currentTimeMillis() - lastPush > 120)
                                || buf.length - have < 188 * 8;
                        if (whole > 0 && push) {
                            lastPush = System.currentTimeMillis();
                            byte[] chunk = new byte[whole];
                            System.arraycopy(buf, startAt, chunk, 0, whole);
                            for (Out q : outs) {
                                if (!q.offer(chunk)) {
                                    // this browser is far behind: it reconnects and starts again from now
                                    outs.remove(q);
                                    q.end();
                                }
                            }
                            int rest = have - startAt - whole;
                            System.arraycopy(buf, startAt + whole, buf, 0, rest);
                            have = rest;
                        } else if (startAt > 0) {
                            System.arraycopy(buf, startAt, buf, 0, have - startAt);
                            have -= startAt;
                        }
                        if (outs.isEmpty() && System.currentTimeMillis() - lastClient > 15000) {
                            stopped = true;
                        }
                    }
                } catch (Exception e) {
                    fails++;
                }
                HttpURLConnection c = conn;
                if (c != null) {
                    c.disconnect();
                }
                if (outs.isEmpty() && System.currentTimeMillis() - lastClient > 15000) {
                    break;
                }
                try {
                    Thread.sleep(800);
                } catch (InterruptedException e) {
                    break;
                }
            }
            stopped = true;
            for (Out q : outs) {
                q.end();
            }
        }
    }
}
