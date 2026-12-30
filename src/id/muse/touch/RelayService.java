package id.muse.touch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service relay: notifikasi persisten jujur bahwa HP siap
 * dikontrol Muse lewat relay Cloudflare terenkripsi, dengan tombol
 * Putuskan. Tanpa wake lock.
 */
public class RelayService extends Service implements RelayClient.Listener {
    static final String ACTION_STOP = "id.muse.touch.RELAY_STOP";
    private static final String CHANNEL = "muse_touch_relay";
    private static final int NOTIF_ID = 42;

    private RelayClient client;

    @Override
    public void onCreate() {
        super.onCreate();
        CrashLog.install(this);
        client = new RelayClient(this, this);
        Bridge.relayClient = client;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            RelayStore.setEnabled(this, false);
            stopRelay();
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIF_ID, buildNotification(client.isConnected()),
                    Build.VERSION.SDK_INT >= 29
                            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0);
        } catch (Throwable e) {
            CrashLog.record(this, Thread.currentThread(), e);
            // FGS gagal (mis. izin notifikasi/tipe): relay tetap dicoba
            // selama proses hidup; status terlihat di MainActivity.
        }
        RelayStore.Config cfg = RelayStore.load(this);
        if (cfg != null && cfg.enabled) {
            client.start();
        } else {
            stopSelf();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopRelay();
        if (Bridge.relayClient == client) Bridge.relayClient = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onStateChanged(boolean connected) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(connected));
        } catch (Throwable ignored) {}
    }

    private void stopRelay() {
        try {
            if (client != null) client.stop();
        } catch (Throwable ignored) {}
    }

    private Notification buildNotification(boolean connected) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, "Relay Muse Touch", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Status koneksi relay terenkripsi Muse Touch");
            nm.createNotificationChannel(channel);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, RelayService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(connected
                        ? "Muse Touch relay terhubung"
                        : "Muse Touch relay menyambung…")
                .setContentText("HP siap dikontrol Muse lewat relay terenkripsi. "
                        + "Ketuk untuk membuka, atau Putuskan untuk berhenti.")
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Putuskan", stopPi).build())
                .setOngoing(true)
                .build();
    }
}
