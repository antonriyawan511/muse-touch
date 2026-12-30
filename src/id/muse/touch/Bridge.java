package id.muse.touch;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Base64;

import java.security.SecureRandom;

/** Keadaan bersama antara UI dan layanan aksesibilitas (proses yang sama). */
final class Bridge {
    static final int PORT = 8765;
    static final String PREFS = "muse_touch";
    static volatile TouchAccessibilityService service;
    static volatile HttpServer server;
    static volatile RelayClient relayClient;

    private Bridge() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Token akses: dibuat acak sekali, disimpan lokal, tidak pernah dicatat ke log. */
    static synchronized String token(Context c) {
        SharedPreferences p = prefs(c);
        String t = p.getString("token", null);
        if (t == null || t.length() < 32) {
            t = generateToken();
            p.edit().putString("token", t).apply();
        }
        return t;
    }

    static synchronized String regenerateToken(Context c) {
        String t = generateToken();
        prefs(c).edit().putString("token", t).apply();
        return t;
    }

    private static String generateToken() {
        byte[] b = new byte[24]; // 192 bit -> 32 karakter base64url
        new SecureRandom().nextBytes(b);
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    static boolean overlayEnabled(Context c) {
        return prefs(c).getBoolean("overlay_enabled", true);
    }

    static void setOverlayEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean("overlay_enabled", enabled).apply();
        TouchAccessibilityService svc = service;
        if (svc != null) { try { svc.overlay().refreshEnabled(); } catch (Throwable ignored) {} }
    }

    /** Posisi panel overlay: "bottom" (default, tidak menutupi area kerja atas) atau "top". */
    static String overlayPosition(Context c) {
        return "top".equals(prefs(c).getString("overlay_position", "bottom")) ? "top" : "bottom";
    }

    static void setOverlayPosition(Context c, String position) {
        prefs(c).edit().putString("overlay_position",
                "top".equals(position) ? "top" : "bottom").apply();
        notifyOverlaySettings();
    }

    /** Mode panel: "compact" (default, pill ringkas) atau "full" (to-do lengkap selalu). */
    static String overlayMode(Context c) {
        return "full".equals(prefs(c).getString("overlay_mode", "compact")) ? "full" : "compact";
    }

    static void setOverlayMode(Context c, String mode) {
        prefs(c).edit().putString("overlay_mode",
                "full".equals(mode) ? "full" : "compact").apply();
        notifyOverlaySettings();
    }

    private static void notifyOverlaySettings() {
        TouchAccessibilityService svc = service;
        if (svc != null) { try { svc.overlay().refreshSettings(); } catch (Throwable ignored) {} }
    }

    static boolean serverEnabled(Context c) {
        return prefs(c).getBoolean("server_enabled", true);
    }

    static void setServerEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean("server_enabled", enabled).apply();
    }

    static boolean serverRunning() {
        HttpServer s = server;
        return s != null && s.isRunning();
    }

    static synchronized boolean startServer(Context c) {
        if (serverRunning()) return true;
        TouchAccessibilityService svc = service;
        if (svc == null) return false;
        try {
            HttpServer s = new HttpServer(c.getApplicationContext(), svc);
            s.start();
            server = s;
            setServerEnabled(c, true);
            return true;
        } catch (Exception e) {
            server = null;
            return false;
        }
    }

    static synchronized void stopServer(Context c) {
        stopServerInternal();
        setServerEnabled(c, false);
    }

    /** Berhenti karena layanan mati, bukan pilihan pengguna: preferensi tetap. */
    static synchronized void stopServerInternal() {
        HttpServer s = server;
        server = null;
        if (s != null) s.stop();
    }

    // ------------------------------------------------------------ relay

    static boolean relayConfigured(Context c) {
        return RelayStore.load(c) != null;
    }

    static boolean relayEnabled(Context c) {
        RelayStore.Config cfg = RelayStore.load(c);
        return cfg != null && cfg.enabled;
    }

    static boolean relayConnected() {
        RelayClient client = relayClient;
        return client != null && client.isConnected();
    }

    /** Nyalakan/matikan relay sesuai konfigurasi tersimpan. */
    static synchronized void applyRelayState(Context c) {
        try {
            RelayStore.Config cfg = RelayStore.load(c);
            if (cfg != null && cfg.enabled) {
                Intent i = new Intent(c, RelayService.class);
                if (Build.VERSION.SDK_INT >= 26) {
                    c.startForegroundService(i);
                } else {
                    c.startService(i);
                }
            } else {
                RelayClient client = relayClient;
                if (client != null) client.stop();
                c.stopService(new Intent(c, RelayService.class));
            }
        } catch (Throwable e) {
            CrashLog.record(c, Thread.currentThread(), e);
        }
    }

    static synchronized boolean setRelayEnabled(Context c, boolean enabled) {
        if (!RelayStore.setEnabled(c, enabled)) return false;
        applyRelayState(c);
        return true;
    }
}
