package id.muse.touch;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.net.Uri;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Layanan aksesibilitas Muse Touch.
 * Membaca struktur layar, mengambil screenshot terkompres, dan melakukan
 * gestur (tap/swipe) hanya atas perintah ber-token lewat jaringan privat.
 * Tidak ada telemetri; screenshot dan teks layar tidak disimpan ke storage.
 */
public class TouchAccessibilityService extends AccessibilityService {
    private static final int MAX_NODES = 400;
    private static final int MAX_DEPTH = 40;
    private final ExecutorService screenshotExecutor =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "muse-touch-screenshot");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, e) -> CrashLog.record(this, th, e));
                return t;
            });
    // JANGAN dibuat di field initializer: itu berjalan di konstruktor,
    // sebelum base Context ter-attach, sehingga getSystemService()/
    // getApplicationContext() melempar NPE dan proses mental tanpa dialog
    // setiap sistem me-bind service. Dibuat malas setelah connect.
    private volatile OverlayController overlay;

    // ---- Force-stop (v1.5): generation counter. Cancel menaikkan
    // generation; perintah yang sedang jalan memegang generation lama
    // (ThreadLocal, diwarisi langkah batch) dan memeriksanya di antara
    // langkah batch serta di dalam semua loop tunggu/gestur, lalu
    // berhenti dengan hasil cancelled. Perintah yang antre sebelum
    // cancel membawa generation saat diterima (relay/HTTP) sehingga
    // ikut dibatalkan, sedangkan perintah baru sesudah cancel memakai
    // generation baru dan berjalan normal.
    private final AtomicLong generation = new AtomicLong(0);
    private final AtomicInteger runningCount = new AtomicInteger(0);
    private final Set<Thread> runningThreads = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Long> activeGeneration = new ThreadLocal<>();
    private volatile boolean cancelledFlag;
    private volatile long lastCancelledAtMs;
    private volatile String lastCancelSource = "";
    // v1.6: event-driven wait. AccessibilityEvent membangunkan waiter
    // wait_for_text/click_text/wait_for_package seketika (fallback poll 50ms
    // untuk konten yang berubah tanpa event), bukan polling buta 100ms.
    private final Object screenChangedLock = new Object();
    private volatile long screenChangedSeq = 0;

    private void waitScreenChanged(long seqBefore, long maxMs) {
        long deadline = System.nanoTime() + maxMs * 1000000L;
        synchronized (screenChangedLock) {
            while (screenChangedSeq == seqBefore && !isCancelledNow()) {
                long remain = (deadline - System.nanoTime()) / 1000000L;
                if (remain <= 0) return;
                try { screenChangedLock.wait(remain); }
                catch (InterruptedException e) { if (isCancelledNow()) return; }
            }
        }
    }

    long generation() { return generation.get(); }
    boolean isRunning() { return runningCount.get() > 0; }
    boolean isCancelledFlag() { return cancelledFlag; }

    private boolean isCancelledNow() {
        Long g = activeGeneration.get();
        return g != null && g.longValue() != generation.get();
    }

    private JSONObject cancelledResult(String where) throws Exception {
        JSONObject o = fail("dibatalkan (force-stop)" + (where == null ? "" : ": " + where));
        o.put("cancelled", true);
        o.put("generation", generation.get());
        return o;
    }

    /** Hentikan perintah yang sedang jalan + yang antre sebelum ini. */
    JSONObject requestCancel(String source) {
        long gen = generation.incrementAndGet();
        cancelledFlag = true;
        lastCancelledAtMs = System.currentTimeMillis();
        lastCancelSource = source == null ? "" : source;
        boolean wasRunning = runningCount.get() > 0;
        synchronized (screenChangedLock) { screenChangedSeq++; screenChangedLock.notifyAll(); }
        Thread self = Thread.currentThread();
        for (Thread t : runningThreads) {
            if (t != self) t.interrupt();
        }
        try {
            overlay().setRunning(false);
            overlay().setNote("Dihentikan ⛔");
        } catch (Throwable ignored) {}
        JSONObject o;
        try {
            o = ok();
            o.put("cancelled", true);
            o.put("was_running", wasRunning);
            o.put("running_count", runningCount.get());
            o.put("generation", gen);
            o.put("source", lastCancelSource);
        } catch (Exception e) {
            o = fail("cancel gagal: " + e.getMessage());
        }
        return o;
    }

    /** Tidur terpotong 50 ms; false bila dibatalkan di tengah. */
    private boolean sleepInterruptible(long ms) {
        long deadline = System.nanoTime() + ms * 1000000L;
        while (true) {
            if (isCancelledNow()) return false;
            long remain = (deadline - System.nanoTime()) / 1000000L;
            if (remain <= 0) return true;
            try {
                Thread.sleep(Math.min(50, remain));
            } catch (InterruptedException e) {
                if (isCancelledNow()) return false;
            }
        }
    }

    OverlayController overlay() {
        OverlayController o = overlay;
        if (o == null) {
            synchronized (this) {
                o = overlay;
                if (o == null) {
                    o = new OverlayController(this);
                    o.setKeyboardTopProvider(this::keyboardTopPx);
                    o.setStopListener(() -> requestCancel("overlay"));
                    overlay = o;
                }
            }
        }
        return o;
    }

    /** Hasil screenshot biner untuk endpoint /screenshot/raw. */
    static final class RawScreenshot {
        byte[] bytes; int width; int height; int quality; String error;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        CrashLog.install(this);
        Bridge.service = this;
        Bridge.token(this); // pastikan token sudah dibuat
        if (Bridge.serverEnabled(this)) Bridge.startServer(this);
        Bridge.applyRelayState(this);
    }

    @Override
    public void onDestroy() {
        try { if (overlay != null) overlay.destroy(); } catch (Throwable ignored) {}
        if (Bridge.service == this) Bridge.service = null;
        Bridge.stopServerInternal();
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        synchronized (screenChangedLock) {
            screenChangedSeq++;
            screenChangedLock.notifyAll();
        }
        // Hanya untuk menata ulang panel overlay saat keyboard tampil/hilang
        // (dithrottle di OverlayController); aksi tetap atas permintaan.
        try {
            OverlayController o = overlay;
            if (o != null) o.refreshLayout();
        } catch (Throwable ignored) {}
    }

    @Override
    public void onInterrupt() {}

    // ------------------------------------------------------------------ API

    JSONObject execute(JSONObject cmd) {
        return execute(cmd, -1);
    }

    /**
     * @param generationAtEnqueue generation saat perintah diterima
     *        (relay/HTTP); -1 = ambil sekarang. Bila cancel terjadi
     *        selagi perintah antre, generation tidak cocok dan perintah
     *        dibatalkan tanpa dijalankan.
     */
    JSONObject execute(JSONObject cmd, long generationAtEnqueue) {
        long started = System.nanoTime();
        String action = cmd.optString("action", "");
        boolean isCancel = action.equals("cancel") || action.equals("stop")
                || action.equals("force_stop");
        boolean exempt = isCancel || action.equals("state");
        boolean nested = activeGeneration.get() != null;
        boolean autoStatus = !action.startsWith("overlay_") && !action.equals("batch")
                && !action.equals("relay_config") && !isCancel;
        String label = cmd.optString("label", defaultLabel(action, cmd));
        int step = cmd.has("step") ? cmd.optInt("step", -1) : -1;
        JSONObject result;
        if (isCancel) {
            result = requestCancel(cmd.optString("source", "command"));
        } else if (nested || exempt) {
            // Langkah batch mewarisi generation induk; state selalu boleh
            // jalan (melaporkan running/cancelled selagi batch berjalan).
            if (autoStatus) safeOverlayStarted(label, step);
            try {
                result = executeInner(cmd);
            } catch (Throwable e) {
                result = errorResult(e);
            }
            if (autoStatus) safeOverlayFinished(label, step, result.optBoolean("ok", false));
        } else {
            long myGen = generationAtEnqueue >= 0 ? generationAtEnqueue : generation.get();
            if (myGen != generation.get()) {
                try { result = cancelledResult("antre sebelum cancel"); }
                catch (Exception e) { result = fail("dibatalkan (force-stop)"); }
                try {
                    result.put("elapsed_ms", (System.nanoTime() - started) / 1000000L);
                } catch (Exception ignored) {}
                return result;
            }
            activeGeneration.set(myGen);
            runningThreads.add(Thread.currentThread());
            cancelledFlag = false;
            int running = runningCount.incrementAndGet();
            try { overlay().setRunning(running > 0); } catch (Throwable ignored) {}
            if (autoStatus) safeOverlayStarted(label, step);
            try {
                result = executeInner(cmd);
            } catch (Throwable e) {
                result = errorResult(e);
            } finally {
                runningThreads.remove(Thread.currentThread());
                int left = runningCount.decrementAndGet();
                activeGeneration.remove();
                Thread.interrupted(); // bersihkan status interrupt dari cancel
                try { overlay().setRunning(left > 0); } catch (Throwable ignored) {}
            }
            if (autoStatus) safeOverlayFinished(label, step, result.optBoolean("ok", false));
        }
        try {
            result.put("elapsed_ms", (System.nanoTime() - started) / 1000000L);
        } catch (Exception ignored) {}
        return result;
    }

    private JSONObject errorResult(Throwable e) {
        if (isCancelledNow()) {
            try { return cancelledResult(null); }
            catch (Exception ignored) { return fail("dibatalkan (force-stop)"); }
        }
        CrashLog.record(this, Thread.currentThread(), e);
        return fail(e.getClass().getSimpleName() + ": " + e.getMessage());
    }

    private JSONObject executeInner(JSONObject cmd) {
        String action = cmd.optString("action", "");
        try {
            if (!action.equals("state") && !action.equals("cancel")
                    && !action.equals("stop") && !action.equals("force_stop")
                    && isCancelledNow()) {
                return cancelledResult(action);
            }
            JSONObject result;
            switch (action) {
                case "state": result = state(); break;
                case "tree": result = tree(cmd); break;
                case "observe": result = observe(cmd); break;
                case "snapshot": result = observe(cmd); break;
                case "overlay_set": result = overlaySet(cmd); break;
                case "overlay_step": result = overlayStep(cmd); break;
                case "overlay_note": overlay().setNote(cmd.optString("text", "")); result = ok(); break;
                case "overlay_clear": overlay().clear(); result = ok(); break;
                case "batch": result = batch(cmd); break;
                case "screenshot": result = screenshot(cmd); break;
                case "tap": result = tap(cmd); break;
                case "longpress": result = longpress(cmd); break;
                case "swipe": result = swipe(cmd); break;
                case "path": result = pathStroke(cmd); break;
                case "find_text": result = findText(cmd); break;
                case "wait_for_text": result = waitForText(cmd); break;
                case "sleep": case "delay": case "wait": result = sleepCmd(cmd); break;
                case "scroll": result = scroll(cmd); break;
                case "click_text": result = clickText(cmd); break;
                case "launch_app": result = launchApp(cmd); break;
                case "open_url": result = openUrl(cmd); break;
                case "wait_for_package": result = waitForPackage(cmd); break;
                case "set_text": result = setText(cmd); break;
                case "global": result = global(cmd); break;
                case "relay_config": result = relayConfig(cmd); break;
                case "cancel": case "stop": case "force_stop":
                    result = requestCancel(cmd.optString("source", "command")); break;
                default: return fail("action tidak dikenal: " + action);
            }
            // "then" menggabungkan aksi + pengamatan hasil dalam SATU perjalanan
            // jaringan: mis. {"action":"tap",...,"then":"tree"} langsung
            // mengembalikan struktur layar sesudah tap, tanpa request kedua.
            String then = cmd.optString("then", "");
            if (result.optBoolean("ok", false) && !then.isEmpty()
                    && !action.equals("observe") && !action.equals("snapshot")) {
                long settle = Math.max(0, Math.min(3000, cmd.optLong("settle_ms", 350)));
                if (settle > 0 && !sleepInterruptible(settle)) {
                    result.put("cancelled", true);
                    return result;
                }
                JSONObject after;
                switch (then) {
                    case "tree": after = tree(cmd); break;
                    case "state": after = state(); break;
                    case "observe": case "snapshot": after = observe(cmd); break;
                    default: after = fail("then tidak dikenal: " + then); break;
                }
                result.put("after", after);
            }
            return result;
        } catch (Exception e) {
            return fail(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** state + tree (+ screenshot bila diminta) dalam satu request. */
    private JSONObject observe(JSONObject cmd) throws Exception {
        // v1.6 fast:true = snapshot satu round-trip paling ramping:
        // state inti saja + tree texts_only compact.
        if (cmd.optBoolean("fast", false)) {
            JSONObject fastCmd = new JSONObject(cmd.toString());
            if (!fastCmd.has("texts_only")) fastCmd.put("texts_only", true);
            if (!fastCmd.has("compact")) fastCmd.put("compact", true);
            JSONObject t = tree(fastCmd);
            JSONObject o = ok();
            o.put("foreground_package", t.opt("foreground_package"));
            o.put("keyboard_visible", keyboardVisible());
            o.put("battery_percent", batteryPercent());
            o.put("app_version", "1.6");
            o.put("node_count", t.optInt("node_count", 0));
            o.put("truncated", t.optBoolean("truncated", false));
            o.put("nodes", t.optJSONArray("nodes"));
            if (cmd.optBoolean("screenshot", false) || cmd.optBoolean("include_screenshot", false)) {
                o.put("screenshot", screenshot(fastCmd));
            }
            return o;
        }
        JSONObject o = state();
        JSONObject t = tree(cmd);
        o.put("node_count", t.optInt("node_count", 0));
        o.put("truncated", t.optBoolean("truncated", false));
        o.put("nodes", t.optJSONArray("nodes"));
        if (cmd.optBoolean("screenshot", false) || cmd.optBoolean("include_screenshot", false)) {
            o.put("screenshot", screenshot(cmd));
        }
        return o;
    }

    /**
     * Jalankan beberapa langkah berurutan di HP dalam satu request, mis.
     * tap kolom cari -> set_text -> tunggu -> tree. Ini memangkas latency
     * jaringan per langkah, yang merupakan bottleneck utama lewat Tailscale.
     * Langkah: array "steps" berisi objek action biasa; langkah
     * {"action":"sleep","ms":500} (alias delay/wait) hanya menunggu di HP.
     * Maks 200 perintah. Berhenti pada kegagalan pertama (termasuk
     * wait_for_text timeout) kecuali "stop_on_error": false; hasil
     * per-perintah selalu dilaporkan di "results".
     */
    private JSONObject batch(JSONObject cmd) throws Exception {
        JSONArray steps = cmd.optJSONArray("commands");
        if (steps == null) steps = cmd.optJSONArray("steps");
        if (steps == null || steps.length() == 0) return fail("batch butuh commands");
        if (steps.length() > 200) return fail("batch maks 200 perintah");
        long delayMs = Math.max(0, Math.min(5000, cmd.optLong("delay_ms", 0)));
        boolean stopOnError = cmd.optBoolean("stop_on_error", true);
        boolean trimResults = cmd.optBoolean("trim_results", false)
                || cmd.optBoolean("compact_results", false);
        JSONArray results = new JSONArray();
        boolean allOk = true;
        boolean cancelled = false;
        for (int i = 0; i < steps.length(); i++) {
            if (isCancelledNow()) { cancelled = true; allOk = false; break; }
            JSONObject step = steps.optJSONObject(i);
            if (step == null) return fail("langkah batch bukan objek: " + i);
            JSONObject r;
            String stepAction = step.optString("action", "");
            String skipReason = conditionSkipReason(step);
            if (skipReason != null) {
                r = ok(); r.put("skipped", true); r.put("skip_reason", skipReason);
                r.put("action", stepAction);
                results.put(r);
                continue;
            }
            if (stepAction.equals("wait") || stepAction.equals("sleep")
                    || stepAction.equals("delay")) {
                r = sleepCmd(step);
            } else {
                r = execute(step);
            }
            results.put(trimResults ? trimResult(r, stepAction) : r);
            if (r.optBoolean("cancelled", false) || isCancelledNow()) {
                cancelled = true; allOk = false; break;
            }
            if (delayMs > 0 && i + 1 < steps.length()
                    && !sleepInterruptible(delayMs)) {
                cancelled = true; allOk = false; break;
            }
            if (!r.optBoolean("ok", false)) {
                allOk = false;
                if (stopOnError) break;
            }
        }
        JSONObject o = new JSONObject();
        o.put("ok", allOk);
        o.put("cancelled", cancelled);
        o.put("generation", generation.get());
        o.put("steps_done", results.length());
        o.put("steps_total", steps.length());
        o.put("stopped_on_error", !allOk && stopOnError && results.length() < steps.length());
        o.put("results", results);
        return o;
    }

    /** v1.6: hasil batch ramping — buang field verbose per langkah. */
    private JSONObject trimResult(JSONObject r, String action) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", r.optBoolean("ok", false));
        if (!action.isEmpty()) o.put("action", action);
        for (String k : new String[]{"error","cancelled","skipped","skip_reason",
                "found","matched_text","foreground_package","waited_ms","points"}) {
            if (r.has(k)) o.put(k, r.opt(k));
        }
        if (r.has("match")) o.put("match", r.opt("match"));
        if (r.has("after")) o.put("after", r.opt("after"));
        if (r.has("nodes")) { // tree/snapshot di dalam batch: pertahankan isinya
            o.put("nodes", r.opt("nodes"));
            o.put("node_count", r.optInt("node_count", 0));
        }
        return o;
    }

    private JSONObject state() throws Exception {
        JSONObject o = ok();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        o.put("foreground_package", root != null && root.getPackageName() != null
                ? root.getPackageName().toString() : JSONObject.NULL);
        int[] size = screenSize();
        o.put("screen_width_px", size[0]);
        o.put("screen_height_px", size[1]);
        o.put("orientation", size[0] > size[1] ? "landscape" : "portrait");
        o.put("keyboard_visible", keyboardVisible());
        o.put("battery_percent", batteryPercent());
        o.put("android_release", Build.VERSION.RELEASE);
        o.put("android_sdk", Build.VERSION.SDK_INT);
        o.put("service_active", true);
        o.put("server_running", Bridge.serverRunning());
        o.put("app_version", "1.6");
        o.put("running", runningCount.get() > 0);
        o.put("running_count", runningCount.get());
        o.put("cancelled", cancelledFlag);
        o.put("generation", generation.get());
        o.put("last_cancelled_at_ms", lastCancelledAtMs);
        o.put("last_cancel_source", lastCancelSource);
        o.put("overlay_position", Bridge.overlayPosition(this));
        o.put("overlay_mode", Bridge.overlayMode(this));
        o.put("overlay_permission", overlay().hasPermission());
        o.put("overlay_enabled", Bridge.overlayEnabled(this));
        o.put("relay_configured", Bridge.relayConfigured(this));
        o.put("relay_enabled", Bridge.relayEnabled(this));
        o.put("relay_connected", Bridge.relayConnected());
        return o;
    }

    private JSONObject tree(JSONObject cmd) throws Exception {
        boolean compact = cmd.optBoolean("compact", false);
        boolean textsOnly = cmd.optBoolean("texts_only", false);
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return fail("tidak ada jendela aktif");
        int[] size = screenSize();
        JSONArray nodes = new JSONArray();
        boolean[] truncated = {false};
        collect(root, 0, size, nodes, truncated, compact || textsOnly, textsOnly);
        JSONObject o = ok();
        o.put("foreground_package", root.getPackageName() != null
                ? root.getPackageName().toString() : JSONObject.NULL);
        o.put("screen_width_px", size[0]);
        o.put("screen_height_px", size[1]);
        o.put("node_count", nodes.length());
        o.put("truncated", truncated[0]);
        o.put("nodes", nodes);
        return o;
    }

    private void collect(AccessibilityNodeInfo node, int depth, int[] size,
                         JSONArray out, boolean[] truncated, boolean compact,
                         boolean textsOnly) throws Exception {
        if (node == null) return;
        if (out.length() >= MAX_NODES) { truncated[0] = true; return; }

        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();
        boolean hasText = text != null && text.length() > 0;
        boolean hasDesc = desc != null && desc.length() > 0;
        boolean interesting = textsOnly ? (hasText || hasDesc)
                : (hasText || hasDesc || node.isClickable() || node.isEditable()
                || node.isScrollable() || node.isFocused() || node.isCheckable());

        if (interesting) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            JSONObject n = new JSONObject();
            if (!compact) n.put("depth", depth);
            if (hasText) n.put("text", text.toString());
            if (hasDesc) n.put("desc", desc.toString());
            if (!textsOnly) {
                CharSequence cls = node.getClassName();
                if (cls != null) {
                    String c = cls.toString();
                    int dot = c.lastIndexOf('.');
                    n.put("class", dot >= 0 ? c.substring(dot + 1) : c);
                }
            }
            if (!compact) {
                JSONArray bounds = new JSONArray();
                bounds.put(r.left); bounds.put(r.top); bounds.put(r.right); bounds.put(r.bottom);
                n.put("bounds_px", bounds);
            }
            JSONArray norm = new JSONArray();
            norm.put(normX(r.left, size)); norm.put(normY(r.top, size));
            norm.put(normX(r.right, size)); norm.put(normY(r.bottom, size));
            n.put("bounds", norm); // ternormalisasi 0-1000
            if (node.isClickable()) n.put("clickable", true);
            if (node.isEditable()) n.put("editable", true);
            if (node.isScrollable()) n.put("scrollable", true);
            if (node.isFocused()) n.put("focused", true);
            if (node.isCheckable()) n.put("checked", node.isChecked());
            if (!node.isEnabled()) n.put("enabled", false);
            out.put(n);
        }

        if (depth >= MAX_DEPTH) {
            if (node.getChildCount() > 0) truncated[0] = true;
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collect(child, depth + 1, size, out, truncated, compact, textsOnly);
                child.recycle();
            }
            if (out.length() >= MAX_NODES) { truncated[0] = true; return; }
        }
    }

    private JSONObject screenshot(JSONObject cmd) throws Exception {
        RawScreenshot raw = screenshotRaw(cmd);
        if (raw.error != null) return fail(raw.error);
        JSONObject o = ok();
        o.put("format", "webp");
        o.put("width_px", raw.width);
        o.put("height_px", raw.height);
        o.put("bytes", raw.bytes.length);
        o.put("quality", raw.quality);
        o.put("image_base64", Base64.encodeToString(raw.bytes, Base64.NO_WRAP));
        return o;
    }

    RawScreenshot screenshotRaw(JSONObject cmd) throws Exception {
        // Screenshot bersih: panel + kursor disembunyikan sesaat agar gambar
        // tidak tertutup overlay; selalu dipulihkan, termasuk gagal/timeout.
        boolean hideOverlay = cmd.optBoolean("hide_overlay", true);
        if (hideOverlay) {
            try { overlay().hideAllForScreenshot(); } catch (Throwable ignored) {}
        }
        try {
            return screenshotRawInner(cmd);
        } finally {
            if (hideOverlay) {
                try { overlay().restoreAfterScreenshot(); } catch (Throwable ignored) {}
            }
        }
    }

    private RawScreenshot screenshotRawInner(JSONObject cmd) throws Exception {
        RawScreenshot raw = new RawScreenshot();
        if (Build.VERSION.SDK_INT < 30) {
            raw.error = "screenshot aksesibilitas butuh Android 11 (API 30) atau lebih baru";
            return raw;
        }
        // v1.6 preset: detect=240px/q40 (deteksi objek/layout),
        // read=420px/q50 (teks/harga). width/quality eksplisit menang.
        String preset = cmd.optString("preset", "");
        int defW = preset.equals("detect") ? 240 : 420;
        int defQ = preset.equals("detect") ? 40 : 50;
        int width = clamp(cmd.optInt("width", defW), 64, 2160);
        int quality = clamp(cmd.optInt("quality", defQ), 10, 95);
        JSONObject crop = cmd.optJSONObject("crop");

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Bitmap> bitmapRef = new AtomicReference<>();
        AtomicReference<String> errorRef = new AtomicReference<>();

        takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor, new TakeScreenshotCallback() {
            @Override
            public void onSuccess(ScreenshotResult result) {
                HardwareBuffer buffer = result.getHardwareBuffer();
                try {
                    Bitmap hw = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                    if (hw == null) {
                        errorRef.set("gagal membungkus hardware buffer");
                    } else {
                        bitmapRef.set(hw.copy(Bitmap.Config.ARGB_8888, false));
                    }
                } catch (Exception e) {
                    errorRef.set(e.getClass().getSimpleName() + ": " + e.getMessage());
                } finally {
                    if (buffer != null) buffer.close();
                    latch.countDown();
                }
            }

            @Override
            public void onFailure(int errorCode) {
                errorRef.set("takeScreenshot gagal, kode " + errorCode);
                latch.countDown();
            }
        });

        if (!latch.await(8, TimeUnit.SECONDS)) { raw.error = "screenshot timeout"; return raw; }
        if (errorRef.get() != null) { raw.error = errorRef.get(); return raw; }
        Bitmap bmp = bitmapRef.get();
        if (bmp == null) { raw.error = "screenshot kosong"; return raw; }

        try {
            int srcW = bmp.getWidth();
            int srcH = bmp.getHeight();
            Bitmap work = bmp;
            if (crop != null) {
                int x1 = clamp((int) Math.round(crop.optDouble("x1", 0) / 1000.0 * srcW), 0, srcW - 1);
                int y1 = clamp((int) Math.round(crop.optDouble("y1", 0) / 1000.0 * srcH), 0, srcH - 1);
                int x2 = clamp((int) Math.round(crop.optDouble("x2", 1000) / 1000.0 * srcW), x1 + 1, srcW);
                int y2 = clamp((int) Math.round(crop.optDouble("y2", 1000) / 1000.0 * srcH), y1 + 1, srcH);
                work = Bitmap.createBitmap(bmp, x1, y1, x2 - x1, y2 - y1);
            }
            // Kompres adaptif: perkecil ke lebar target (tanpa upscale),
            // WebP lossy kualitas rendah-sedang. Teks tetap terbaca di 540px.
            if (work.getWidth() > width) {
                int h = Math.max(1, Math.round(work.getHeight() * (width / (float) work.getWidth())));
                Bitmap scaled = Bitmap.createScaledBitmap(work, width, h, true);
                if (work != bmp) work.recycle();
                work = scaled;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            Bitmap.CompressFormat format = Build.VERSION.SDK_INT >= 30
                    ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
            if (!work.compress(format, quality, baos)) { raw.error = "kompresi WebP gagal"; return raw; }
            raw.bytes = baos.toByteArray();
            raw.width = work.getWidth();
            raw.height = work.getHeight();
            raw.quality = quality;
            if (work != bmp) work.recycle();
            return raw;
        } finally {
            bmp.recycle();
        }
    }

    private JSONObject tap(JSONObject cmd) throws Exception {
        int[] size = screenSize();
        float x = px(cmd.optDouble("x", -1), size[0]);
        float y = px(cmd.optDouble("y", -1), size[1]);
        if (x < 0 || y < 0) return fail("x dan y wajib 0-1000");
        overlay().moveCursorTo(x, y, animateMs(cmd));
        JSONObject g = gesture(x, y, x, y, 60);
        if (g.optBoolean("ok")) overlay().ripple(x, y);
        return g;
    }

    private JSONObject longpress(JSONObject cmd) throws Exception {
        int[] size = screenSize();
        float x = px(cmd.optDouble("x", -1), size[0]);
        float y = px(cmd.optDouble("y", -1), size[1]);
        if (x < 0 || y < 0) return fail("x dan y wajib 0-1000");
        int duration = clamp(cmd.optInt("duration_ms", 600), 100, 5000);
        overlay().moveCursorTo(x, y, animateMs(cmd));
        JSONObject g = gesture(x, y, x, y, duration);
        if (g.optBoolean("ok")) overlay().ripple(x, y);
        return g;
    }

    private JSONObject swipe(JSONObject cmd) throws Exception {
        int[] size = screenSize();
        float x1 = px(cmd.optDouble("x1", -1), size[0]);
        float y1 = px(cmd.optDouble("y1", -1), size[1]);
        float x2 = px(cmd.optDouble("x2", -1), size[0]);
        float y2 = px(cmd.optDouble("y2", -1), size[1]);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return fail("x1,y1,x2,y2 wajib 0-1000");
        int duration = clamp(cmd.optInt("duration_ms", 300), 50, 5000);
        overlay().moveCursorTo(x1, y1, animateMs(cmd));
        overlay().followPath(x1, y1, x2, y2, duration);
        return gesture(x1, y1, x2, y2, duration);
    }


    private JSONObject sleepCmd(JSONObject cmd) throws Exception {
        long ms = Math.max(0, Math.min(30000, cmd.optLong("ms", 300)));
        long t0 = System.nanoTime();
        if (ms > 0 && !sleepInterruptible(ms)) {
            JSONObject o = cancelledResult("sleep");
            o.put("waited_ms", (System.nanoTime() - t0) / 1000000L);
            return o;
        }
        JSONObject o = ok();
        o.put("waited_ms", ms);
        return o;
    }

    /**
     * Polyline stroke: ratusan/ribuan titik dalam SATU gestur mulus,
     * mis. menggambar. points: [[x,y],...] ternormalisasi 0-1000,
     * maks 2000 titik. duration_ms total (default proporsional jumlah
     * titik, clamp 50..30000). "smooth": false untuk lineTo persis.
     */
    private JSONObject pathStroke(JSONObject cmd) throws Exception {
        JSONArray pts = cmd.optJSONArray("points");
        if (pts == null || pts.length() < 2) {
            return fail("path butuh points [[x,y],...] minimal 2 titik");
        }
        if (pts.length() > 2000) return fail("path maks 2000 titik");
        int[] size = screenSize();
        int n = pts.length();
        float[] xs = new float[n];
        float[] ys = new float[n];
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            double nx, ny;
            JSONArray pair = pts.optJSONArray(i);
            if (pair != null && pair.length() >= 2) {
                nx = pair.optDouble(0, -1); ny = pair.optDouble(1, -1);
            } else {
                JSONObject pt = pts.optJSONObject(i);
                if (pt == null) return fail("titik path ke-" + i + " bukan [x,y]");
                nx = pt.optDouble("x", -1); ny = pt.optDouble("y", -1);
            }
            float x = px(nx, size[0]);
            float y = px(ny, size[1]);
            if (x < 0 || y < 0) return fail("titik path ke-" + i + " di luar 0-1000");
            xs[i] = x; ys[i] = y;
            minX = Math.min(minX, x); maxX = Math.max(maxX, x);
            minY = Math.min(minY, y); maxY = Math.max(maxY, y);
        }
        int duration = cmd.has("duration_ms")
                ? clamp(cmd.optInt("duration_ms", 300), 50, 30000)
                : clamp(n * 8, 300, 10000);
        Path path = new Path();
        path.moveTo(xs[0], ys[0]);
        if (cmd.optBoolean("smooth", true) && n > 2) {
            for (int i = 1; i < n - 1; i++) {
                float mx = (xs[i] + xs[i + 1]) / 2f;
                float my = (ys[i] + ys[i + 1]) / 2f;
                path.quadTo(xs[i], ys[i], mx, my);
            }
            path.lineTo(xs[n - 1], ys[n - 1]);
        } else {
            for (int i = 1; i < n; i++) path.lineTo(xs[i], ys[i]);
        }
        overlay().moveCursorTo(xs[0], ys[0], animateMs(cmd));
        overlay().followPolyline(xs, ys, duration);
        JSONObject g = gesturePath(path, duration, minX, minY, maxX, maxY);
        if (g.optBoolean("ok")) {
            g.put("points", n);
            g.put("duration_ms", duration);
        }
        return g;
    }

    /** Cari teks di HP; hanya node cocok yang dikembalikan (<1 KB). */
    private JSONObject findText(JSONObject cmd) throws Exception {
        String target = cmd.optString("text", "");
        if (target.isEmpty()) return fail("text wajib diisi");
        boolean exact = cmd.optBoolean("exact", false);
        int limit = clamp(cmd.optInt("limit", 20), 1, 100);
        JSONArray matches = findMatches(target, exact, limit);
        if (matches == null) return fail("tidak ada jendela aktif");
        JSONObject o = ok();
        o.put("found", matches.length() > 0);
        o.put("count", matches.length());
        o.put("matches", matches);
        return o;
    }

    /**
     * Tunggu teks muncul, polling internal ~200 ms di HP (tanpa polling
     * screenshot dari server). timeout_ms default 10000, maks 50000
     * (di bawah batas relay 55 dtk). Timeout = ok:false, found:false,
     * sehingga batch stop_on_error berhenti di langkah ini.
     */
    private JSONObject waitForText(JSONObject cmd) throws Exception {
        String target = cmd.optString("text", "");
        if (target.isEmpty()) return fail("text wajib diisi");
        boolean exact = cmd.optBoolean("exact", false);
        long timeout = Math.max(0, Math.min(50000, cmd.optLong("timeout_ms", 10000)));
        long started = System.nanoTime();
        while (true) {
            if (isCancelledNow()) {
                JSONObject o = cancelledResult("wait_for_text");
                o.put("found", false);
                o.put("elapsed_ms", (System.nanoTime() - started) / 1000000L);
                return o;
            }
            JSONArray matches = findMatches(target, exact, 1);
            long elapsed = (System.nanoTime() - started) / 1000000L;
            if (matches != null && matches.length() > 0) {
                JSONObject o = ok();
                o.put("found", true);
                o.put("elapsed_ms", elapsed);
                o.put("match", matches.optJSONObject(0));
                return o;
            }
            if (elapsed >= timeout) {
                JSONObject o = fail("timeout menunggu teks: " + target);
                o.put("found", false);
                o.put("elapsed_ms", elapsed);
                return o;
            }
            long seq = screenChangedSeq;
            waitScreenChanged(seq, Math.min(50, Math.max(1, timeout - elapsed)));
        }
    }

    /** Node cocok sebagai JSON ringkas; null bila tidak ada jendela aktif. */
    private JSONArray findMatches(String target, boolean exact, int limit) throws Exception {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        int[] size = screenSize();
        JSONArray out = new JSONArray();
        collectMatches(root, 0, size, target, target.toLowerCase(), exact, limit, out);
        return out;
    }

    private void collectMatches(AccessibilityNodeInfo node, int depth, int[] size,
                                String target, String needle, boolean exact, int limit,
                                JSONArray out) throws Exception {
        if (node == null || out.length() >= limit || depth > MAX_DEPTH) return;
        CharSequence nodeText = node.getText();
        CharSequence nodeDesc = node.getContentDescription();
        boolean hit = false;
        for (CharSequence cs : new CharSequence[]{nodeText, nodeDesc}) {
            if (cs == null) continue;
            String str = cs.toString();
            if (exact ? str.equalsIgnoreCase(target)
                      : str.toLowerCase().contains(needle)) { hit = true; break; }
        }
        if (hit) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            JSONObject n = new JSONObject();
            if (nodeText != null) n.put("text", nodeText.toString());
            if (nodeDesc != null) n.put("desc", nodeDesc.toString());
            CharSequence cls = node.getClassName();
            if (cls != null) {
                String c = cls.toString();
                int dot = c.lastIndexOf('.');
                n.put("class", dot >= 0 ? c.substring(dot + 1) : c);
            }
            JSONArray norm = new JSONArray();
            norm.put(normX(r.left, size)); norm.put(normY(r.top, size));
            norm.put(normX(r.right, size)); norm.put(normY(r.bottom, size));
            n.put("bounds", norm);
            if (node.isClickable()) n.put("clickable", true);
            if (node.isEditable()) n.put("editable", true);
            if (node.isScrollable()) n.put("scrollable", true);
            if (node.isFocused()) n.put("focused", true);
            out.put(n);
            if (out.length() >= limit) return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectMatches(child, depth + 1, size, target, needle, exact, limit, out);
                child.recycle();
            }
            if (out.length() >= limit) return;
        }
    }

    private JSONObject scroll(JSONObject cmd) throws Exception {
        String dir = cmd.optString("direction", "down");
        int[] size = screenSize();
        float cx = size[0] / 2f;
        float cy = size[1] / 2f;
        float dx = size[0] * 0.35f;
        float dy = size[1] * 0.35f;
        // direction = arah gerakan jari. "down" menggeser konten ke bawah
        // (melihat isi di atas), "up" menggulir ke isi berikutnya.
        float x1, y1, x2, y2;
        switch (dir) {
            case "up": x1 = cx; y1 = cy + dy; x2 = cx; y2 = cy - dy; break;
            case "down": x1 = cx; y1 = cy - dy; x2 = cx; y2 = cy + dy; break;
            case "left": x1 = cx + dx; y1 = cy; x2 = cx - dx; y2 = cy; break;
            case "right": x1 = cx - dx; y1 = cy; x2 = cx + dx; y2 = cy; break;
            default: return fail("direction harus up/down/left/right");
        }
        overlay().moveCursorTo(x1, y1, animateMs(cmd));
        overlay().followPath(x1, y1, x2, y2, 300);
        return gesture(x1, y1, x2, y2, 300);
    }

    private JSONObject gesture(float x1, float y1, float x2, float y2, int durationMs) throws Exception {
        Path path = new Path();
        path.moveTo(x1, y1);
        if (x1 != x2 || y1 != y2) path.lineTo(x2, y2);
        return gesturePath(path, durationMs, x1, y1, x2, y2);
    }

    private JSONObject gesturePath(Path path, int durationMs,
                                   float bx1, float by1, float bx2, float by2) throws Exception {
        // Anti-halangi: panel yang beririsan dengan bounds target
        // disembunyikan selama gestur (tap/longpress/swipe/scroll/path/
        // batch semua melewati sini), lalu ditampilkan lagi.
        boolean panelHidden = false;
        try { panelHidden = overlay().hidePanelIfIntersects(bx1, by1, bx2, by2); }
        catch (Throwable ignored) {}
        try {
            return gestureInner(path, durationMs);
        } finally {
            if (panelHidden) {
                try { overlay().restorePanelAfterGesture(); } catch (Throwable ignored) {}
            }
        }
    }

    private JSONObject gestureInner(Path path, int durationMs) throws Exception {
        if (isCancelledNow()) return cancelledResult("gesture");
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>("timeout");
        boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                result.set("completed"); latch.countDown();
            }
            @Override public void onCancelled(GestureDescription g) {
                result.set("cancelled"); latch.countDown();
            }
        }, null);
        if (!dispatched) return fail("gesture ditolak sistem");
        // Tunggu terpotong: cancel menghentikan penantian segera.
        // Gestur yang sudah ter-dispatch tidak bisa ditarik kembali oleh
        // Android dan mungkin tetap selesai secara fisik.
        long deadline = System.nanoTime() + (durationMs + 3000L) * 1000000L;
        while (true) {
            if (isCancelledNow()) return cancelledResult("gesture");
            long remain = (deadline - System.nanoTime()) / 1000000L;
            if (remain <= 0) break;
            try {
                if (latch.await(Math.min(50, remain), TimeUnit.MILLISECONDS)) break;
            } catch (InterruptedException e) {
                if (isCancelledNow()) return cancelledResult("gesture");
            }
        }
        if (!"completed".equals(result.get())) return fail("gesture " + result.get());
        JSONObject o = ok();
        o.put("gesture", "completed");
        return o;
    }

    private JSONObject clickText(JSONObject cmd) throws Exception {
        String target = cmd.optString("text", "");
        if (target.isEmpty()) return fail("text wajib diisi");
        boolean exact = cmd.optBoolean("exact", false);
        long waitMs = Math.max(0, Math.min(50000, cmd.optLong("wait_ms", 0)));
        long deadline = System.nanoTime() + waitMs * 1000000L;
        AccessibilityNodeInfo found = null;
        while (true) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) found = findByText(root, target, exact);
            if (found != null) break;
            if (isCancelledNow()) return cancelledResult("click_text");
            if (System.nanoTime() >= deadline) break;
            long seq = screenChangedSeq;
            waitScreenChanged(seq, Math.min(50,
                    Math.max(1, (deadline - System.nanoTime()) / 1000000L)));
            if (isCancelledNow()) return cancelledResult("click_text");
        }
        if (isCancelledNow()) return cancelledResult("click_text");
        if (found == null) return fail("teks tidak ditemukan di layar: " + target);

        Rect r = new Rect();
        found.getBoundsInScreen(r);
        String matched = found.getText() != null ? found.getText().toString()
                : String.valueOf(found.getContentDescription());

        float ccx = (r.left + r.right) / 2f;
        float ccy = (r.top + r.bottom) / 2f;
        overlay().moveCursorTo(ccx, ccy, animateMs(cmd));

        // Utamakan ACTION_CLICK pada node itu sendiri atau leluhur clickable.
        // Panel yang menutupi target disembunyikan dulu (kasus saran
        // pencarian Shopee di balik panel lama tidak terklik).
        boolean panelHidden = false;
        try { panelHidden = overlay().hidePanelIfIntersects(ccx, ccy, ccx, ccy); }
        catch (Throwable ignored) {}
        AccessibilityNodeInfo node = found;
        String method = null;
        try {
            while (node != null) {
                if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    method = "action_click";
                    break;
                }
                node = node.getParent();
            }
        } finally {
            if (panelHidden) {
                try { overlay().restorePanelAfterGesture(); } catch (Throwable ignored) {}
            }
        }
        if (method == null) {
            JSONObject g = gesture(ccx, ccy, ccx, ccy, 60);
            if (!g.optBoolean("ok")) return g;
            method = "tap_bounds";
        }
        overlay().ripple(ccx, ccy);
        JSONObject o = ok();
        o.put("matched_text", matched);
        o.put("method", method);
        JSONArray bounds = new JSONArray();
        bounds.put(r.left); bounds.put(r.top); bounds.put(r.right); bounds.put(r.bottom);
        o.put("bounds_px", bounds);
        return o;
    }

    private AccessibilityNodeInfo findByText(AccessibilityNodeInfo root, String target, boolean exact) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        String needle = target.toLowerCase();
        AccessibilityNodeInfo partial = null;
        while (!queue.isEmpty()) {
            AccessibilityNodeInfo node = queue.poll();
            for (CharSequence cs : new CharSequence[]{node.getText(), node.getContentDescription()}) {
                if (cs == null) continue;
                String s = cs.toString();
                if (exact ? s.equalsIgnoreCase(target) : s.toLowerCase().contains(needle)) {
                    if (s.equalsIgnoreCase(target)) return node;
                    if (partial == null) partial = node;
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.add(child);
            }
        }
        return partial;
    }

    private JSONObject setText(JSONObject cmd) throws Exception {
        String text = cmd.optString("text", null);
        if (text == null) return fail("text wajib diisi");
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return fail("tidak ada jendela aktif");
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused == null || !focused.isEditable()) {
            return fail("tidak ada kolom editable yang sedang fokus; tap dulu kolomnya");
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (!focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return fail("ACTION_SET_TEXT ditolak aplikasi");
        }
        JSONObject o = ok();
        o.put("set_text_length", text.length());
        return o;
    }

    private JSONObject global(JSONObject cmd) throws Exception {
        String name = cmd.optString("name", "");
        int action;
        switch (name) {
            case "back": action = GLOBAL_ACTION_BACK; break;
            case "home": action = GLOBAL_ACTION_HOME; break;
            case "recents": action = GLOBAL_ACTION_RECENTS; break;
            case "notifications": action = GLOBAL_ACTION_NOTIFICATIONS; break;
            default: return fail("name harus back/home/recents/notifications");
        }
        if (!performGlobalAction(action)) return fail("aksi global ditolak sistem");
        JSONObject o = ok();
        o.put("global", name);
        return o;
    }


    /** Buka aplikasi langsung by package; wait_ms menunggu foreground. */
    private JSONObject launchApp(JSONObject cmd) throws Exception {
        String pkg = cmd.optString("package", "").trim();
        if (pkg.isEmpty()) return fail("package wajib diisi");
        Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent == null) return fail("aplikasi tidak ditemukan/tidak bisa dibuka: " + pkg);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        if (isCancelledNow()) return cancelledResult("launch_app");
        startActivity(intent);
        JSONObject o = ok();
        o.put("launched", pkg);
        long waitMs = Math.max(0, Math.min(50000, cmd.optLong("wait_ms", 0)));
        if (waitMs > 0) {
            JSONObject w = waitForPackageValue(pkg, waitMs);
            o.put("foreground_package", w.opt("foreground_package"));
            o.put("wait_elapsed_ms", w.optLong("elapsed_ms", 0));
            if (!w.optBoolean("ok", false)) {
                o.put("ok", false);
                o.put("error", "timeout menunggu foreground: " + pkg);
            }
        }
        return o;
    }

    private JSONObject openUrl(JSONObject cmd) throws Exception {
        String url = cmd.optString("url", "").trim();
        if (url.isEmpty()) return fail("url wajib diisi");
        if (!url.contains("://")) url = "https://" + url;
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        String pkg = cmd.optString("package", "").trim();
        if (!pkg.isEmpty()) intent.setPackage(pkg);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (isCancelledNow()) return cancelledResult("open_url");
        startActivity(intent);
        JSONObject o = ok();
        o.put("opened_url", url);
        return o;
    }

    private JSONObject waitForPackage(JSONObject cmd) throws Exception {
        String pkg = cmd.optString("package", "").trim();
        if (pkg.isEmpty()) return fail("package wajib diisi");
        long timeout = Math.max(0, Math.min(50000, cmd.optLong("timeout_ms", 10000)));
        return waitForPackageValue(pkg, timeout);
    }

    private JSONObject waitForPackageValue(String pkg, long timeoutMs) throws Exception {
        long started = System.nanoTime();
        String current = null;
        while (true) {
            if (isCancelledNow()) {
                JSONObject o = cancelledResult("wait_for_package");
                o.put("elapsed_ms", (System.nanoTime() - started) / 1000000L);
                return o;
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            current = root != null && root.getPackageName() != null
                    ? root.getPackageName().toString() : null;
            long elapsed = (System.nanoTime() - started) / 1000000L;
            if (pkg.equals(current)) {
                JSONObject o = ok();
                o.put("foreground_package", current);
                o.put("elapsed_ms", elapsed);
                return o;
            }
            if (elapsed >= timeoutMs) {
                JSONObject o = fail("timeout menunggu package: " + pkg);
                o.put("foreground_package", current == null ? JSONObject.NULL : current);
                o.put("elapsed_ms", elapsed);
                return o;
            }
            long seq = screenChangedSeq;
            waitScreenChanged(seq, Math.min(50, Math.max(1, timeoutMs - elapsed)));
        }
    }

    /** Kondisi batch: if_text/if_package/unless_text/unless_package. */
    private String conditionSkipReason(JSONObject step) throws Exception {
        String ifText = step.optString("if_text", "");
        if (!ifText.isEmpty()) {
            JSONArray m = findMatches(ifText, step.optBoolean("if_exact", false), 1);
            if (m == null || m.length() == 0) return "if_text tidak ada: " + ifText;
        }
        String unlessText = step.optString("unless_text", "");
        if (!unlessText.isEmpty()) {
            JSONArray m = findMatches(unlessText, step.optBoolean("if_exact", false), 1);
            if (m != null && m.length() > 0) return "unless_text ada: " + unlessText;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        String current = root != null && root.getPackageName() != null
                ? root.getPackageName().toString() : "";
        String ifPkg = step.optString("if_package", "");
        if (!ifPkg.isEmpty() && !ifPkg.equals(current)) {
            return "if_package bukan foreground: " + ifPkg;
        }
        String unlessPkg = step.optString("unless_package", "");
        if (!unlessPkg.isEmpty() && unlessPkg.equals(current)) {
            return "unless_package foreground: " + unlessPkg;
        }
        return null;
    }

    /**
     * Provisioning relay HANYA lewat server lokal/Tailscale terautentikasi.
     * RelayClient menolak action ini (termasuk di dalam batch) dari relay.
     */
    private JSONObject relayConfig(JSONObject cmd) throws Exception {
        RelayStore.Config cfg = new RelayStore.Config();
        cfg.url = cmd.optString("url", "").trim();
        while (cfg.url.endsWith("/")) cfg.url = cfg.url.substring(0, cfg.url.length() - 1);
        cfg.deviceId = cmd.optString("device_id", "redmi9").trim();
        cfg.deviceToken = cmd.optString("device_token", "").trim();
        cfg.pairingSecret = cmd.optString("pairing_secret", "").trim();
        cfg.enabled = cmd.optBoolean("enabled", true);
        if (!cfg.complete()) return fail("konfigurasi relay tidak lengkap/tidak valid");
        if (!RelayStore.save(this, cfg)) return fail("gagal menyimpan konfigurasi relay terenkripsi");
        Bridge.applyRelayState(this);
        JSONObject o = ok();
        o.put("relay_configured", true);
        o.put("relay_enabled", cfg.enabled);
        o.put("relay_connected", Bridge.relayConnected());
        o.put("device_id", cfg.deviceId);
        return o;
    }

    // -------------------------------------------------------------- overlay

    private void safeOverlayStarted(String label, int step) {
        try { overlay().actionStarted(label, step); } catch (Throwable ignored) {}
    }

    private void safeOverlayFinished(String label, int step, boolean ok) {
        try { overlay().actionFinished(label, step, ok); } catch (Throwable ignored) {}
    }

    private JSONObject overlaySet(JSONObject cmd) throws Exception {
        JSONArray arr = cmd.optJSONArray("steps");
        ArrayList<String> list = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < Math.min(arr.length(), 12); i++) {
                list.add(arr.optString(i, ""));
            }
        }
        overlay().setTask(cmd.optString("title", ""), list, cmd.optInt("current", 0));
        JSONObject o = ok();
        o.put("overlay_permission", overlay().hasPermission());
        o.put("overlay_enabled", Bridge.overlayEnabled(this));
        o.put("relay_configured", Bridge.relayConfigured(this));
        o.put("relay_enabled", Bridge.relayEnabled(this));
        o.put("relay_connected", Bridge.relayConnected());
        return o;
    }

    private JSONObject overlayStep(JSONObject cmd) throws Exception {
        String status = cmd.optString("status", "active");
        int s;
        switch (status) {
            case "active": s = OverlayController.ACTIVE; break;
            case "done": s = OverlayController.DONE; break;
            case "failed": s = OverlayController.FAILED; break;
            case "pending": s = OverlayController.PENDING; break;
            default: return fail("status harus active/done/failed/pending");
        }
        overlay().setStep(cmd.optInt("index", -1), s, cmd.optString("note", ""));
        return ok();
    }

    private static int animateMs(JSONObject cmd) {
        return clamp(cmd.optInt("animate_ms", 80), 0, 1000);
    }

    private static String defaultLabel(String action, JSONObject cmd) {
        switch (action) {
            case "state": return "Memeriksa keadaan HP";
            case "tree": return "Membaca layar";
            case "observe": case "snapshot": return "Mengamati layar";
            case "screenshot": return "Mengambil screenshot";
            case "tap": return "Tap layar";
            case "longpress": return "Tekan lama";
            case "swipe": return "Geser layar";
            case "path": return "Menggambar path";
            case "find_text": return "Mencari \"" + cmd.optString("text", "") + "\"";
            case "wait_for_text": return "Menunggu \"" + cmd.optString("text", "") + "\"";
            case "sleep": case "delay": case "wait": return "Menunggu";
            case "scroll": return "Gulir layar";
            case "click_text": return "Tap \"" + cmd.optString("text", "") + "\"";
            case "launch_app": return "Buka " + cmd.optString("package", "aplikasi");
            case "open_url": return "Buka URL";
            case "wait_for_package": return "Menunggu " + cmd.optString("package", "");
            case "cancel": case "stop": case "force_stop": return "Force-stop";
            case "set_text": return "Mengisi teks";
            case "global": return "Tombol " + cmd.optString("name", "");
            default: return action;
        }
    }

    // ---------------------------------------------------------------- util

    private int[] screenSize() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        DisplayMetrics metrics = new DisplayMetrics();
        if (wm != null) wm.getDefaultDisplay().getRealMetrics(metrics);
        if (metrics.widthPixels == 0) {
            metrics = getResources().getDisplayMetrics();
        }
        return new int[]{metrics.widthPixels, metrics.heightPixels};
    }

    private boolean keyboardVisible() {
        return keyboardTopPx() >= 0;
    }

    /** Tepi atas jendela keyboard (px layar), -1 bila tidak tampil. */
    private int keyboardTopPx() {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        Rect r = new Rect();
                        w.getBoundsInScreen(r);
                        return r.top;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private int batteryPercent() {
        try {
            Intent intent = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent != null) {
                int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (level >= 0 && scale > 0) return Math.round(level * 100f / scale);
            }
        } catch (Exception ignored) {}
        return -1;
    }

    private static float px(double normalized, int total) {
        if (normalized < 0 || normalized > 1000) return -1;
        return (float) (normalized / 1000.0 * total);
    }

    private static int normX(int px, int[] size) {
        return size[0] == 0 ? 0 : clamp(Math.round(px * 1000f / size[0]), 0, 1000);
    }

    private static int normY(int px, int[] size) {
        return size[1] == 0 ? 0 : clamp(Math.round(px * 1000f / size[1]), 0, 1000);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static JSONObject fail(String message) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false); o.put("error", message); } catch (Exception ignored) {}
        return o;
    }
}
