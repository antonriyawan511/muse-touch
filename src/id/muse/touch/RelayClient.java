package id.muse.touch;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Klien relay Cloudflare: WebSocket RFC 6455 manual di atas SSLSocket
 * (tanpa library eksternal), perintah/hasil terenkripsi AES-GCM ujung ke
 * ujung (RelayCrypto). Relay hanya melihat envelope opak.
 * Semua kegagalan ditelan + reconnect backoff; tidak pernah menjatuhkan
 * proses.
 */
final class RelayClient {
    interface Listener {
        void onStateChanged(boolean connected);
    }

    private static final int MAX_MESSAGE = 1024 * 1024;
    private static final long HEARTBEAT_MS = 25_000;
    private static final long TS_WINDOW_MS = 5 * 60_000;

    private final Context context;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicLong lastPongAt = new AtomicLong(0);
    private final ExecutorService commandExecutor =
            Executors.newSingleThreadExecutor(r -> daemon(r, "muse-touch-relay-cmd"));
    // v1.5 force-stop: cancel/stop/state TIDAK boleh antre di belakang
    // batch panjang di commandExecutor, jadi jalur prioritas sendiri.
    private final ExecutorService controlExecutor =
            Executors.newSingleThreadExecutor(r -> daemon(r, "muse-touch-relay-ctl"));
    private final LinkedHashSet<String> seenIds = new LinkedHashSet<>();
    private volatile Thread thread;
    private volatile SSLSocket socket;
    private volatile OutputStream out;
    private final Object writeLock = new Object();

    RelayClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    boolean isConnected() { return connected.get(); }

    synchronized void start() {
        if (running.get()) return;
        running.set(true);
        thread = daemon(this::loop, "muse-touch-relay");
        thread.start();
    }

    synchronized void stop() {
        running.set(false);
        closeSocket();
        setConnected(false);
    }

    private void setConnected(boolean value) {
        if (connected.getAndSet(value) != value && listener != null) {
            try { listener.onStateChanged(value); } catch (Throwable ignored) {}
        }
    }

    private void loop() {
        long backoffMs = 1000;
        while (running.get()) {
            RelayStore.Config cfg = RelayStore.load(context);
            if (cfg == null || !cfg.enabled) {
                sleep(3000);
                continue;
            }
            long connectedAt = System.currentTimeMillis();
            try {
                connectAndServe(cfg);
                if (System.currentTimeMillis() - connectedAt > 30_000) backoffMs = 1000;
            } catch (Throwable e) {
                CrashLog.record(context, Thread.currentThread(), e);
            } finally {
                setConnected(false);
                closeSocket();
            }
            if (!running.get()) break;
            long jitter = (long) (Math.random() * 500);
            sleep(backoffMs + jitter);
            backoffMs = Math.min(60_000, backoffMs * 2);
        }
    }

    private void connectAndServe(RelayStore.Config cfg) throws Exception {
        URI base = URI.create(cfg.url);
        String host = base.getHost();
        int port = base.getPort() > 0 ? base.getPort() : 443;
        String path = "/ws?device=" + cfg.deviceId;

        SSLSocket ssl = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host, port);
        socket = ssl;
        ssl.setSoTimeout(70_000);
        ssl.startHandshake();
        InputStream in = new BufferedInputStream(ssl.getInputStream(), 65536);
        OutputStream output = ssl.getOutputStream();
        out = output;

        byte[] keyBytes = new byte[16];
        new SecureRandom().nextBytes(keyBytes);
        String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
        String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + (port == 443 ? "" : ":" + port) + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Authorization: Bearer " + cfg.deviceToken + "\r\n"
                + "\r\n";
        output.write(request.getBytes(StandardCharsets.UTF_8));
        output.flush();

        String head = readHttpHead(in);
        if (!head.startsWith("HTTP/1.1 101")) {
            throw new Exception("handshake relay ditolak: "
                    + head.split("\r\n")[0]);
        }
        String expected = Base64.encodeToString(
                MessageDigest.getInstance("SHA-1").digest(
                        (wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                .getBytes(StandardCharsets.UTF_8)),
                Base64.NO_WRAP);
        if (!head.toLowerCase().contains("sec-websocket-accept: " + expected.toLowerCase())) {
            throw new Exception("Sec-WebSocket-Accept tidak cocok");
        }

        RelayCrypto crypto = new RelayCrypto(cfg.pairingSecret);
        setConnected(true);
        lastPongAt.set(System.currentTimeMillis());

        Thread heartbeat = daemon(() -> heartbeatLoop(cfg), "muse-touch-relay-hb");
        heartbeat.start();
        try {
            readLoop(in, cfg, crypto);
        } finally {
            heartbeat.interrupt();
        }
    }

    private void heartbeatLoop(RelayStore.Config cfg) {
        while (running.get() && connected.get()) {
            sleep(HEARTBEAT_MS);
            if (!running.get() || !connected.get()) return;
            if (System.currentTimeMillis() - lastPongAt.get() > HEARTBEAT_MS * 2 + 10_000) {
                closeSocket(); // dua pong hilang: anggap mati, reconnect
                return;
            }
            try {
                sendFrame(0x1, "{\"type\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
            } catch (Throwable e) {
                closeSocket();
                return;
            }
        }
    }

    private void readLoop(InputStream in, RelayStore.Config cfg, RelayCrypto crypto)
            throws Exception {
        ByteArrayOutputStream fragments = null;
        int fragmentOpcode = -1;
        while (running.get()) {
            Frame frame = readFrame(in);
            if (frame == null) return;
            switch (frame.opcode) {
                case 0x8: // close
                    try { sendFrame(0x8, new byte[0]); } catch (Throwable ignored) {}
                    return;
                case 0x9: // ping protokol -> pong
                    sendFrame(0xA, frame.payload);
                    break;
                case 0xA:
                    lastPongAt.set(System.currentTimeMillis());
                    break;
                case 0x1:
                case 0x2:
                    if (frame.fin) {
                        handleMessage(frame.opcode, frame.payload, cfg, crypto);
                    } else {
                        fragments = new ByteArrayOutputStream();
                        fragments.write(frame.payload);
                        fragmentOpcode = frame.opcode;
                    }
                    break;
                case 0x0: // continuation
                    if (fragments != null) {
                        fragments.write(frame.payload);
                        if (fragments.size() > MAX_MESSAGE) throw new Exception("pesan terlalu besar");
                        if (frame.fin) {
                            handleMessage(fragmentOpcode, fragments.toByteArray(), cfg, crypto);
                            fragments = null;
                            fragmentOpcode = -1;
                        }
                    }
                    break;
                default:
                    break;
            }
        }
    }

    private void handleMessage(int opcode, byte[] payload, RelayStore.Config cfg,
                               RelayCrypto crypto) {
        if (opcode != 0x1) return;
        String id = "";
        try {
            String text = new String(payload, StandardCharsets.UTF_8);
            if (text.contains("\"pong\"")) {
                lastPongAt.set(System.currentTimeMillis());
                return;
            }
            JSONObject env = new JSONObject(text);
            if (!"enc".equals(env.optString("type"))) return;
            id = env.optString("id", "");
            String data = env.optString("payload", "");
            if (id.isEmpty() || data.isEmpty()) return;
            synchronized (seenIds) {
                if (seenIds.contains(id)) return; // anti-replay
                seenIds.add(id);
                while (seenIds.size() > 256) {
                    seenIds.remove(seenIds.iterator().next());
                }
            }
            // Dekripsi di thread pembaca (AES kecil) agar action terlihat:
            // cancel/stop/state lewat jalur prioritas, sisanya antre biasa
            // dengan generation saat diterima (antre sebelum cancel ikut
            // dibatalkan).
            byte[] sealed = Base64.decode(data, Base64.NO_WRAP);
            byte[] plain = crypto.decrypt(sealed,
                    RelayCrypto.aad(cfg.deviceId, "cmd", id));
            JSONObject envelope = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            long ts = envelope.optLong("ts", 0);
            if (Math.abs(System.currentTimeMillis() - ts) > TS_WINDOW_MS) {
                throw new Exception("timestamp perintah di luar jendela");
            }
            JSONObject cmd = envelope.optJSONObject("cmd");
            if (cmd == null) throw new Exception("cmd kosong");
            if (containsRelayConfig(cmd)) {
                throw new Exception("relay_config hanya lewat Tailscale");
            }
            TouchAccessibilityService svc = Bridge.service;
            long genAtEnqueue = svc != null ? svc.generation() : -1;
            String action = cmd.optString("action", "");
            boolean control = action.equals("cancel") || action.equals("stop")
                    || action.equals("force_stop") || action.equals("state");
            final String fid = id;
            (control ? controlExecutor : commandExecutor).execute(
                    () -> executeEnvelope(fid, cmd, genAtEnqueue, cfg, crypto));
        } catch (Throwable e) {
            CrashLog.record(context, Thread.currentThread(), e);
            if (!id.isEmpty()) {
                final String fid = id;
                commandExecutor.execute(() -> sendResult(fid,
                        jsonBytes(failJson(e.getClass().getSimpleName()
                                + ": " + e.getMessage())), cfg, crypto));
            }
        }
    }

    private void executeEnvelope(String id, JSONObject cmd, long genAtEnqueue,
                                 RelayStore.Config cfg, RelayCrypto crypto) {
        byte[] resultPlain;
        try {
            TouchAccessibilityService svc = Bridge.service;
            if (svc == null) throw new Exception("layanan aksesibilitas belum aktif");

            if ("__screenshot_raw".equals(cmd.optString("action"))) {
                String label = cmd.optString("label", "Mengambil screenshot");
                int step = cmd.has("step") ? cmd.optInt("step", -1) : -1;
                try { svc.overlay().actionStarted(label, step); } catch (Throwable ignored) {}
                TouchAccessibilityService.RawScreenshot raw = svc.screenshotRaw(cmd);
                try {
                    svc.overlay().actionFinished(label, step, raw.error == null);
                } catch (Throwable ignored) {}
                if (raw.error != null) {
                    resultPlain = jsonBytes(failJson(raw.error));
                } else {
                    JSONObject meta = new JSONObject();
                    meta.put("ok", true);
                    meta.put("format", "webp");
                    meta.put("width_px", raw.width);
                    meta.put("height_px", raw.height);
                    meta.put("bytes", raw.bytes.length);
                    meta.put("quality", raw.quality);
                    byte[] header = meta.toString().getBytes(StandardCharsets.UTF_8);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    bos.write((header.length >>> 24) & 0xff);
                    bos.write((header.length >>> 16) & 0xff);
                    bos.write((header.length >>> 8) & 0xff);
                    bos.write(header.length & 0xff);
                    bos.write(header);
                    bos.write(raw.bytes);
                    resultPlain = bos.toByteArray();
                }
            } else {
                JSONObject result = svc.execute(cmd, genAtEnqueue);
                resultPlain = jsonBytes(result);
            }
        } catch (Throwable e) {
            CrashLog.record(context, Thread.currentThread(), e);
            resultPlain = jsonBytes(failJson(
                    e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
        sendResult(id, resultPlain, cfg, crypto);
    }

    private void sendResult(String id, byte[] resultPlain,
                            RelayStore.Config cfg, RelayCrypto crypto) {
        try {
            byte[] sealed = crypto.encrypt(resultPlain,
                    RelayCrypto.aad(cfg.deviceId, "result", id));
            JSONObject header = new JSONObject();
            header.put("type", "enc_result");
            header.put("id", id);
            byte[] headerBytes = header.toString().getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bos.write((headerBytes.length >>> 24) & 0xff);
            bos.write((headerBytes.length >>> 16) & 0xff);
            bos.write((headerBytes.length >>> 8) & 0xff);
            bos.write(headerBytes.length & 0xff);
            bos.write(headerBytes);
            bos.write(sealed);
            sendFrame(0x2, bos.toByteArray());
        } catch (Throwable e) {
            CrashLog.record(context, Thread.currentThread(), e);
        }
    }

    private static boolean containsRelayConfig(JSONObject cmd) {
        if ("relay_config".equals(cmd.optString("action"))) return true;
        JSONArray commands = cmd.optJSONArray("commands");
        if (commands == null) commands = cmd.optJSONArray("steps");
        if (commands != null) {
            for (int i = 0; i < commands.length(); i++) {
                JSONObject step = commands.optJSONObject(i);
                if (step != null && containsRelayConfig(step)) return true;
            }
        }
        return false;
    }

    private static JSONObject failJson(String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", message);
        } catch (Exception ignored) {}
        return o;
    }

    private static byte[] jsonBytes(JSONObject o) {
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ frame WS

    private static final class Frame {
        boolean fin;
        int opcode;
        byte[] payload;
    }

    private Frame readFrame(InputStream in) throws Exception {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = readByte(in);
        Frame frame = new Frame();
        frame.fin = (b0 & 0x80) != 0;
        frame.opcode = b0 & 0x0f;
        boolean masked = (b1 & 0x80) != 0;
        long length = b1 & 0x7f;
        if (length == 126) {
            length = (readByte(in) << 8) | readByte(in);
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) length = (length << 8) | readByte(in);
        }
        if (length < 0 || length > MAX_MESSAGE) throw new Exception("frame terlalu besar");
        byte[] mask = null;
        if (masked) {
            mask = readFully(in, 4);
        }
        frame.payload = readFully(in, (int) length);
        if (masked) {
            for (int i = 0; i < frame.payload.length; i++) {
                frame.payload[i] ^= mask[i % 4];
            }
        }
        return frame;
    }

    private void sendFrame(int opcode, byte[] payload) throws Exception {
        OutputStream output = out;
        if (output == null) throw new Exception("relay tidak terhubung");
        synchronized (writeLock) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bos.write(0x80 | opcode);
            byte[] mask = new byte[4];
            new SecureRandom().nextBytes(mask);
            int length = payload.length;
            if (length < 126) {
                bos.write(0x80 | length);
            } else if (length <= 0xffff) {
                bos.write(0x80 | 126);
                bos.write((length >>> 8) & 0xff);
                bos.write(length & 0xff);
            } else {
                bos.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) bos.write((length >>> (8 * i)) & 0xff);
            }
            bos.write(mask);
            for (int i = 0; i < payload.length; i++) {
                bos.write(payload[i] ^ mask[i % 4]);
            }
            output.write(bos.toByteArray());
            output.flush();
        }
    }

    private static String readHttpHead(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        int b;
        while ((b = in.read()) != -1) {
            bos.write(b);
            if (bos.size() > 16384) throw new Exception("header handshake terlalu besar");
            matched = (b == end[matched]) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == 4) break;
        }
        if (bos.size() == 0) throw new EOFException("relay menutup koneksi");
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int readByte(InputStream in) throws Exception {
        int b = in.read();
        if (b < 0) throw new EOFException("koneksi relay tertutup");
        return b;
    }

    private static byte[] readFully(InputStream in, int length) throws Exception {
        byte[] buf = new byte[length];
        int done = 0;
        while (done < length) {
            int n = in.read(buf, done, length - done);
            if (n < 0) throw new EOFException("koneksi relay tertutup");
            done += n;
        }
        return buf;
    }

    private void closeSocket() {
        try {
            SSLSocket s = socket;
            socket = null;
            out = null;
            if (s != null) s.close();
        } catch (Throwable ignored) {}
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
