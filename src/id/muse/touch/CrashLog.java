package id.muse.touch;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Pencatat crash sederhana: stack trace terakhir disimpan ke file internal
 * aplikasi dan ditampilkan di MainActivity agar diagnosis berbasis bukti.
 * Tidak mengirim data ke mana pun.
 */
final class CrashLog {
    private static final String FILE = "last-crash.txt";
    private static volatile boolean installed;

    private CrashLog() {}

    static synchronized void install(Context context) {
        if (installed) return;
        installed = true;
        final Context app = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            record(app, thread, error);
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    static void record(Context context, Thread thread, Throwable error) {
        try {
            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            String text = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date())
                    + " thread=" + (thread == null ? "?" : thread.getName())
                    + " app=1.5\n" + sw;
            if (text.length() > 20000) text = text.substring(0, 20000);
            File f = new File(context.getFilesDir(), FILE);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
            // Pencatat crash tidak boleh ikut crash.
        }
    }

    static String read(Context context) {
        try {
            File f = new File(context.getFilesDir(), FILE);
            if (!f.exists()) return null;
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return null;
        }
    }

    static void clear(Context context) {
        try { new File(context.getFilesDir(), FILE).delete(); } catch (Throwable ignored) {}
    }

    /** Ringkasan satu-dua baris untuk ditampilkan di UI. */
    static String summary(String full) {
        if (full == null) return null;
        String[] lines = full.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(lines.length, 4); i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }
}
