package id.muse.touch;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** UI sederhana Bahasa Indonesia, tanpa library. */
public class MainActivity extends Activity {
    private TextView statusView;
    private TextView tokenView;
    private TextView addressView;
    private Button serverButton;
    private TextView overlayView;
    private Button overlayToggleButton;
    private Button overlayPositionButton;
    private Button overlayModeButton;
    private TextView crashView;
    private TextView relayView;
    private Button relayToggleButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Muse Touch");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = text("Versi 1.5. Kontrol sentuh untuk Muse lewat layanan aksesibilitas, "
                + "jaringan privat Tailscale, dan relay Cloudflare terenkripsi.");
        root.addView(subtitle);

        statusView = text("");
        statusView.setTextSize(16);
        root.addView(statusView);

        Button accessibilityButton = button("Buka Pengaturan Aksesibilitas");
        accessibilityButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception e) {
                toast("Tidak bisa membuka pengaturan aksesibilitas");
            }
        });
        root.addView(accessibilityButton);

        root.addView(heading("Overlay info & kursor"));
        overlayView = text("");
        root.addView(overlayView);
        Button overlayPermButton = button("Izinkan tampil di atas aplikasi lain");
        overlayPermButton.setOnClickListener(v -> {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)); }
                catch (Exception e2) { toast("Tidak bisa membuka pengaturan overlay"); }
            }
        });
        root.addView(overlayPermButton);
        overlayToggleButton = button("");
        overlayToggleButton.setOnClickListener(v -> {
            Bridge.setOverlayEnabled(this, !Bridge.overlayEnabled(this));
            refresh();
        });
        root.addView(overlayToggleButton);
        LinearLayout overlayRow = row();
        overlayPositionButton = button("");
        overlayPositionButton.setOnClickListener(v -> {
            Bridge.setOverlayPosition(this,
                    "bottom".equals(Bridge.overlayPosition(this)) ? "top" : "bottom");
            refresh();
        });
        overlayModeButton = button("");
        overlayModeButton.setOnClickListener(v -> {
            Bridge.setOverlayMode(this,
                    "compact".equals(Bridge.overlayMode(this)) ? "full" : "compact");
            refresh();
        });
        overlayRow.addView(overlayPositionButton, weight());
        overlayRow.addView(overlayModeButton, weight());
        root.addView(overlayRow);
        root.addView(text("Panel kecil menunjukkan tugas Muse, daftar langkah "
                + "(○ menunggu, ▶ berjalan, ✓ selesai, ✗ gagal), status aksi terakhir, dan kursor "
                + "yang bergerak halus ke titik tap. Sejak v1.1.2 panel default di bawah layar "
                + "bentuk ringkas (daftar lengkap hanya tampil sesaat), naik di atas keyboard, "
                + "otomatis sembunyi saat Muse men-tap area panel, dan tidak ikut tertangkap "
                + "screenshot. Tanpa izin ini aplikasi tetap berfungsi normal, hanya tanpa overlay."));


        root.addView(heading("Relay Cloudflare (terenkripsi)"));
        relayView = text("");
        root.addView(relayView);
        relayToggleButton = button("");
        relayToggleButton.setOnClickListener(v -> {
            if (!Bridge.relayConfigured(this)) {
                toast("Relay belum dikonfigurasi. Minta Muse provisioning lewat Tailscale.");
                return;
            }
            boolean target = !Bridge.relayEnabled(this);
            if (target && Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                // Minta izin notifikasi dengan sopan; relay tetap dinyalakan
                // walau ditolak (status tetap terlihat di halaman ini).
                requestPermissions(
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
            }
            Bridge.setRelayEnabled(this, target);
            refresh();
            toast(target ? "Relay dinyalakan" : "Relay dimatikan (Putuskan)");
        });
        root.addView(relayToggleButton);
        root.addView(text("Relay membuat perintah Muse sampai jauh lebih cepat daripada "
                + "Tailscale. Semua perintah dan hasil (termasuk screenshot) terenkripsi "
                + "ujung-ke-ujung AES-GCM; relay Cloudflare hanya meneruskan data opak dan "
                + "tidak bisa membaca isi layar. Saat relay aktif ada notifikasi persisten "
                + "dengan tombol Putuskan. Konfigurasi relay hanya bisa dipasang Muse lewat "
                + "jalur Tailscale terautentikasi, dan tersimpan terenkripsi di HP."));

        root.addView(heading("Token akses"));
        tokenView = text("");
        tokenView.setTypeface(Typeface.MONOSPACE);
        tokenView.setTextIsSelectable(true);
        root.addView(tokenView);

        LinearLayout tokenRow = row();
        Button copyButton = button("Salin token");
        copyButton.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Muse Touch token", Bridge.token(this)));
                toast("Token disalin");
            }
        });
        Button regenButton = button("Ganti token");
        regenButton.setOnClickListener(v -> {
            Bridge.regenerateToken(this);
            refresh();
            toast("Token diganti. Token lama tidak berlaku lagi.");
        });
        tokenRow.addView(copyButton, weight());
        tokenRow.addView(regenButton, weight());
        root.addView(tokenRow);

        root.addView(heading("Alamat server"));
        addressView = text("");
        addressView.setTypeface(Typeface.MONOSPACE);
        addressView.setTextIsSelectable(true);
        root.addView(addressView);

        serverButton = button("");
        serverButton.setOnClickListener(v -> {
            if (Bridge.serverRunning()) {
                Bridge.stopServer(this);
                toast("Server dimatikan");
            } else if (Bridge.service == null) {
                Bridge.setServerEnabled(this, true);
                toast("Aktifkan dulu layanan aksesibilitas Muse Touch");
            } else if (Bridge.startServer(this)) {
                toast("Server menyala di port " + Bridge.PORT);
            } else {
                toast("Server gagal menyala, port mungkin dipakai aplikasi lain");
            }
            refresh();
        });
        root.addView(serverButton);

        Button emergencyButton = button("MATIKAN DARURAT (stop server + relay)");
        emergencyButton.setTextColor(Color.WHITE);
        emergencyButton.setBackgroundColor(Color.rgb(183, 28, 28));
        emergencyButton.setOnClickListener(v -> {
            Bridge.stopServer(this);
            if (Bridge.relayConfigured(this)) Bridge.setRelayEnabled(this, false);
            refresh();
            toast("Server dan relay dimatikan. Muse tidak bisa mengontrol HP sampai dinyalakan lagi.");
        });
        root.addView(emergencyButton);

        root.addView(heading("Keamanan"));
        root.addView(text(
                "• Server ini hanya untuk jaringan privat (Tailscale). JANGAN dibuka ke internet publik "
                + "(jangan port-forwarding di router).\n"
                + "• Semua perintah wajib memakai token di atas. Jangan bagikan token ke siapa pun selain Muse.\n"
                + "• Izin aksesibilitas itu kuat: aplikasi ini bisa membaca teks di layar dan melakukan tap/swipe. "
                + "Matikan server atau nonaktifkan layanan aksesibilitas kapan pun kamu tidak membutuhkannya.\n"
                + "• Tidak ada analitik/telemetri. Screenshot dan teks layar tidak disimpan di HP."));

        root.addView(heading("Crash terakhir"));
        crashView = text("");
        crashView.setTypeface(Typeface.MONOSPACE);
        crashView.setTextSize(12);
        crashView.setTextIsSelectable(true);
        root.addView(crashView);
        LinearLayout crashRow = row();
        Button copyCrashButton = button("Salin crash log");
        copyCrashButton.setOnClickListener(v -> {
            String full = CrashLog.read(this);
            if (full == null) { toast("Tidak ada crash tercatat"); return; }
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Muse Touch crash", full));
                toast("Crash log disalin");
            }
        });
        Button clearCrashButton = button("Hapus crash log");
        clearCrashButton.setOnClickListener(v -> { CrashLog.clear(this); refresh(); });
        crashRow.addView(copyCrashButton, weight());
        crashRow.addView(clearCrashButton, weight());
        root.addView(crashRow);

        Button refreshButton = button("Muat ulang status");
        refreshButton.setOnClickListener(v -> refresh());
        root.addView(refreshButton);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean serviceActive = Bridge.service != null;
        boolean running = Bridge.serverRunning();
        statusView.setText(
                "Layanan aksesibilitas: " + (serviceActive ? "AKTIF" : "BELUM AKTIF") + "\n"
                + "Server: " + (running ? "MENYALA (port " + Bridge.PORT + ")" : "MATI"));
        statusView.setTextColor(serviceActive && running
                ? Color.rgb(27, 94, 32) : Color.rgb(183, 28, 28));
        boolean overlayPerm = Settings.canDrawOverlays(this);
        overlayView.setText("Izin overlay: " + (overlayPerm ? "DIIZINKAN" : "BELUM DIIZINKAN")
                + "\nOverlay: " + (Bridge.overlayEnabled(this) ? "NYALA" : "MATI"));
        overlayView.setTextColor(overlayPerm ? Color.rgb(27, 94, 32) : Color.rgb(183, 28, 28));
        overlayToggleButton.setText(Bridge.overlayEnabled(this)
                ? "Matikan overlay" : "Nyalakan overlay");
        overlayPositionButton.setText("Posisi panel: "
                + ("bottom".equals(Bridge.overlayPosition(this)) ? "Bawah" : "Atas"));
        overlayModeButton.setText("Mode panel: "
                + ("compact".equals(Bridge.overlayMode(this)) ? "Ringkas" : "Penuh"));
        boolean relayConfigured = Bridge.relayConfigured(this);
        boolean relayEnabled = Bridge.relayEnabled(this);
        boolean relayConnected = Bridge.relayConnected();
        relayView.setText(!relayConfigured
                ? "Status relay: BELUM DIKONFIGURASI"
                : "Status relay: " + (!relayEnabled ? "MATI"
                        : relayConnected ? "TERHUBUNG" : "MENYAMBUNG / TERPUTUS"));
        relayView.setTextColor(relayConnected
                ? Color.rgb(27, 94, 32) : Color.rgb(183, 28, 28));
        relayToggleButton.setText(!relayConfigured
                ? "Relay belum dikonfigurasi"
                : relayEnabled ? "Putuskan relay" : "Nyalakan relay");
        String crash = CrashLog.read(this);
        crashView.setText(crash == null ? "Tidak ada crash tercatat."
                : CrashLog.summary(crash));
        crashView.setTextColor(crash == null
                ? Color.rgb(27, 94, 32) : Color.rgb(183, 28, 28));
        tokenView.setText(Bridge.token(this));
        addressView.setText(addresses());
        serverButton.setText(running ? "Matikan server" : "Nyalakan server");
    }

    private String addresses() {
        List<String> lines = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address) {
                        String ip = addr.getHostAddress();
                        String label = ip.startsWith("100.") ? "  <- kemungkinan Tailscale" : "";
                        lines.add("http://" + ip + ":" + Bridge.PORT + label);
                    }
                }
            }
        } catch (Exception ignored) {}
        if (lines.isEmpty()) return "(tidak ada alamat IP; sambungkan Wi-Fi/Tailscale)";
        return String.join("\n", lines);
    }

    private TextView text(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(15);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(8);
        t.setLayoutParams(lp);
        return t;
    }

    private TextView heading(String s) {
        TextView t = text(s);
        t.setTextSize(18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String s) {
        Button b = new Button(this);
        b.setText(s);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
