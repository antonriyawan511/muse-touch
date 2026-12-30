package id.muse.touch;

import android.content.Context;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import android.provider.Settings;

/**
 * Server HTTP kecil (raw socket, tanpa library).
 * Hanya untuk jaringan privat/Tailscale. Semua endpoint selain GET /health
 * wajib memakai header Authorization: Bearer <token>.
 *
 * v1.1: HTTP keep-alive (beberapa request dalam satu koneksi — penting
 * karena handshake lewat Tailscale adalah bottleneck latency), thread pool
 * kecil, TCP_NODELAY, dan POST /screenshot/raw yang mengembalikan bytes
 * WebP langsung tanpa overhead base64.
 */
final class HttpServer {
    private final Context context;
    private final TouchAccessibilityService service;
    private final ExecutorService pool = Executors.newFixedThreadPool(4, new ThreadFactory() {
        private int n = 0;
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "muse-touch-conn-" + (++n));
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((th, e) -> CrashLog.record(context, th, e));
            return t;
        }
    });
    private ServerSocket socket;
    private Thread thread;
    private volatile boolean running;

    HttpServer(Context context, TouchAccessibilityService service) {
        this.context = context;
        this.service = service;
    }

    void start() throws Exception {
        socket = new ServerSocket(Bridge.PORT);
        running = true;
        thread = new Thread(this::acceptLoop, "muse-touch-server");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        pool.shutdownNow();
    }

    boolean isRunning() {
        return running && socket != null && !socket.isClosed();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = socket.accept();
                pool.execute(() -> handle(client));
            } catch (Throwable e) {
                if (!running) return;
                // Satu kegagalan accept tidak boleh membunuh loop/proses.
                try { Thread.sleep(50); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void handle(Socket client) {
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(client.getInputStream(), 65536);
            OutputStream out = new BufferedOutputStream(client.getOutputStream(), 65536);
            // Keep-alive: layani request berurutan dalam koneksi yang sama
            // sampai klien minta tutup, timeout, atau error protokol.
            while (running && handleOne(in, out)) {
                // lanjut ke request berikutnya
            }
        } catch (Throwable ignored) {
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    /** @return true bila koneksi boleh dipakai lagi (keep-alive). */
    private boolean handleOne(InputStream in, OutputStream out) {
        try {
            ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
            int matched = 0;
            int b;
            byte[] end = {'\r', '\n', '\r', '\n'};
            while ((b = in.read()) != -1) {
                headBuf.write(b);
                if (headBuf.size() > 16384) {
                    respond(out, 413, err("header terlalu besar"), false);
                    return false;
                }
                matched = (b == end[matched]) ? matched + 1 : (b == '\r' ? 1 : 0);
                if (matched == 4) break;
            }
            if (headBuf.size() == 0) return false; // klien menutup koneksi
            String head = new String(headBuf.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = head.split("\r\n");
            if (lines.length == 0) { respond(out, 400, err("permintaan kosong"), false); return false; }
            String[] first = lines[0].split(" ");
            if (first.length < 2) { respond(out, 400, err("baris permintaan tidak valid"), false); return false; }
            String method = first[0];
            String path = normalizePath(first[1]);
            String version = first.length >= 3 ? first[2] : "HTTP/1.1";

            String auth = null;
            String connection = "";
            boolean expectContinue = false;
            int contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon < 0) continue;
                String name = lines[i].substring(0, colon).trim().toLowerCase();
                String value = lines[i].substring(colon + 1).trim();
                switch (name) {
                    case "authorization": auth = value; break;
                    case "connection":
                    case "proxy-connection": connection = value.toLowerCase(); break;
                    case "expect": expectContinue = value.toLowerCase().contains("100-continue"); break;
                    case "content-length":
                        try { contentLength = Integer.parseInt(value); } catch (Exception ignored) {}
                        break;
                }
            }
            boolean keepAlive = version.equals("HTTP/1.1")
                    ? !connection.contains("close")
                    : connection.contains("keep-alive");

            if (method.equals("GET") && path.equals("/health")) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("app", "Muse Touch");
                o.put("version", 6);
                o.put("app_version", "1.5");
                o.put("service_active", Bridge.service != null);
                boolean overlayPerm = false;
                try { overlayPerm = Settings.canDrawOverlays(context); } catch (Throwable ignored) {}
                o.put("overlay_permission", overlayPerm);
                o.put("overlay_enabled", Bridge.overlayEnabled(context));
                o.put("overlay_position", Bridge.overlayPosition(context));
                o.put("overlay_mode", Bridge.overlayMode(context));
                o.put("relay_configured", Bridge.relayConfigured(context));
                o.put("relay_enabled", Bridge.relayEnabled(context));
                o.put("relay_connected", Bridge.relayConnected());
                TouchAccessibilityService svc = Bridge.service;
                o.put("running", svc != null && svc.isRunning());
                o.put("cancelled", svc != null && svc.isCancelledFlag());
                o.put("generation", svc != null ? svc.generation() : 0);
                respond(out, 200, o, keepAlive);
                return keepAlive;
            }

            if (!authorized(auth)) {
                // Body belum dibaca; tutup koneksi agar tidak desinkron.
                respond(out, 401, err("token salah atau tidak ada"), false);
                return false;
            }

            boolean isCmd = method.equals("POST") && path.equals("/cmd");
            boolean isRaw = method.equals("POST") && path.equals("/screenshot/raw");
            if (!isCmd && !isRaw) {
                respond(out, 404, err("endpoint tidak dikenal"), false);
                return false;
            }
            if (contentLength < 0 || contentLength > 1024 * 1024) {
                respond(out, 413, err("body terlalu besar"), false);
                return false;
            }
            if (expectContinue) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            byte[] body = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(body, read, contentLength - read);
                if (n < 0) break;
                read += n;
            }
            JSONObject cmd;
            try {
                cmd = new JSONObject(new String(body, 0, read, StandardCharsets.UTF_8));
            } catch (Exception e) {
                respond(out, 400, err("body bukan JSON valid"), keepAlive);
                return keepAlive;
            }

            if (isRaw) {
                service.overlay().actionStarted(
                        cmd.optString("label", "Mengambil screenshot"),
                        cmd.has("step") ? cmd.optInt("step", -1) : -1);
                TouchAccessibilityService.RawScreenshot raw = service.screenshotRaw(cmd);
                service.overlay().actionFinished(
                        cmd.optString("label", "Mengambil screenshot"),
                        cmd.has("step") ? cmd.optInt("step", -1) : -1,
                        raw.error == null);
                if (raw.error != null) {
                    respond(out, 400, err(raw.error), keepAlive);
                } else {
                    respondRaw(out, raw, keepAlive);
                }
                return keepAlive;
            }

            JSONObject result = service.execute(cmd, service.generation());
            respond(out, result.optBoolean("ok", false) ? 200 : 400, result, keepAlive);
            return keepAlive;
        } catch (Throwable e) {
            try { respond(out, 500, err("kesalahan server: " + e.getClass().getSimpleName()), false); }
            catch (Exception ignored) {}
            return false;
        }
    }

    /**
     * Client lewat HTTP proxy mengirim request-line absolute-URI
     * (GET http://100.x.x.x:8765/health HTTP/1.1), sedangkan koneksi
     * langsung memakai origin-form (/health). Terima keduanya dan buang
     * query string. Ini akar bug v1.1: path absolut tidak pernah sama
     * dengan "/health" atau "/cmd" sehingga semua request ditolak.
     */
    static String normalizePath(String raw) {
        if (raw == null) return "/";
        String p = raw.trim();
        if (p.equals("*")) return "/";
        int scheme = p.indexOf("://");
        if (scheme >= 0) {
            int slash = p.indexOf('/', scheme + 3);
            p = slash >= 0 ? p.substring(slash) : "/";
        }
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        int frag = p.indexOf('#');
        if (frag >= 0) p = p.substring(0, frag);
        if (p.isEmpty()) p = "/";
        if (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    private boolean authorized(String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) return false;
        String given = auth.substring(7).trim();
        String expected = Bridge.token(context);
        return MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject err(String message) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false); o.put("error", message); } catch (Exception ignored) {}
        return o;
    }

    private void respond(OutputStream out, int status, JSONObject json, boolean keepAlive)
            throws Exception {
        byte[] payload = json.toString().getBytes(StandardCharsets.UTF_8);
        String statusText = status == 200 ? "OK" : status == 400 ? "Bad Request"
                : status == 401 ? "Unauthorized" : status == 404 ? "Not Found"
                : status == 413 ? "Payload Too Large" : "Internal Server Error";
        String head = "HTTP/1.1 " + status + " " + statusText + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(payload);
        out.flush();
    }

    private void respondRaw(OutputStream out, TouchAccessibilityService.RawScreenshot raw,
                            boolean keepAlive) throws Exception {
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: image/webp\r\n"
                + "Content-Length: " + raw.bytes.length + "\r\n"
                + "X-Width: " + raw.width + "\r\n"
                + "X-Height: " + raw.height + "\r\n"
                + "X-Bytes: " + raw.bytes.length + "\r\n"
                + "X-Quality: " + raw.quality + "\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(raw.bytes);
        out.flush();
    }
}
