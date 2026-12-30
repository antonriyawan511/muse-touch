package id.muse.touch;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Overlay informatif di atas aplikasi lain: panel to-do + status aksi dan
 * kursor animasi. Panel/kursor FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE.
 * v1.5: tombol STOP kecil terpisah (satu-satunya jendela touchable,
 * kanan-bawah, hanya tampil selagi perintah berjalan) untuk force-stop;
 * disembunyikan selama screenshot dan selama gestur yang targetnya
 * beririsan dengannya, sama seperti panel.
 * v1.1.2: panel default di bawah layar bentuk pill ringkas (daftar lengkap
 * hanya sesaat), otomatis disembunyikan selama gestur yang targetnya
 * beririsan dengan panel, dan panel+kursor disembunyikan selama screenshot
 * agar tidak menutupi konten / menghalangi tap di baliknya (terbukti di
 * Shopee: tap kolom pencarian di balik panel lama tidak bekerja). Tanpa
 * izin SYSTEM_ALERT_WINDOW (atau toggle mati) semua metode jadi no-op
 * diam-diam dan aplikasi tetap berfungsi normal.
 *
 * Semua manipulasi View dilakukan di main thread; metode publik aman
 * dipanggil dari thread server.
 */
final class OverlayController {
    static final int PENDING = 0;
    static final int ACTIVE = 1;
    static final int DONE = 2;
    static final int FAILED = 3;

    private final Context context;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());

    // Keadaan tugas (diakses di main thread saja).
    private String title = "";
    private final List<String> steps = new ArrayList<>();
    private final List<Integer> statuses = new ArrayList<>();
    private String note = "";

    /** Penyedia tepi atas keyboard (px layar), -1 bila keyboard tidak tampil. */
    interface KeyboardTopProvider { int keyboardTopPx(); }
    private volatile KeyboardTopProvider keyboardTopProvider;

    void setKeyboardTopProvider(KeyboardTopProvider p) { keyboardTopProvider = p; }

    /** Force-stop dari tombol STOP overlay. */
    interface StopListener { void onStop(); }
    private volatile StopListener stopListener;
    void setStopListener(StopListener l) { stopListener = l; }

    private TextView stopButton;
    private WindowManager.LayoutParams stopParams;
    private boolean stopDesired;      // perintah sedang berjalan
    private boolean stopSuppressed;   // screenshot/gestur beririsan

    /** Tampilkan tombol STOP hanya selagi ada perintah berjalan. */
    void setRunning(boolean running) {
        post(() -> {
            stopDesired = running;
            renderStop();
            relayoutPanel(); // pill menyempit agar tidak bertabrakan STOP
        });
    }

    private void renderStop() {
        if (!enabled() || !stopDesired) {
            if (stopButton != null) stopButton.setVisibility(View.GONE);
            return;
        }
        ensureStopButton();
        if (stopButton == null) return;
        relayoutStop();
        stopButton.setVisibility(stopSuppressed ? View.INVISIBLE : View.VISIBLE);
    }

    private void relayoutStop() {
        if (stopButton == null || stopParams == null) return;
        try {
            int screenH = context.getResources().getDisplayMetrics().heightPixels;
            stopParams.gravity = Gravity.BOTTOM | Gravity.END;
            stopParams.x = dp(12);
            int y = dp(36);
            KeyboardTopProvider p = keyboardTopProvider;
            if (p != null) {
                int kbTop = p.keyboardTopPx();
                if (kbTop > 0 && kbTop < screenH) {
                    y = Math.max(y, screenH - kbTop + dp(8));
                }
            }
            stopParams.y = y;
            wm.updateViewLayout(stopButton, stopParams);
        } catch (Throwable ignored) {}
    }

    private void ensureStopButton() {
        if (stopButton != null) return;
        TextView b = new TextView(context);
        b.setText("■ STOP");
        b.setTextSize(12);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(235, 198, 40, 40));
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), Color.argb(120, 255, 255, 255));
        b.setBackground(bg);
        b.setPadding(dp(12), dp(9), dp(12), dp(9));
        b.setContentDescription("Force-stop Muse Touch");
        b.setOnClickListener(v -> {
            StopListener l = stopListener;
            stopDesired = false;
            b.setVisibility(View.GONE);
            if (l != null) {
                // Jangan blokir main thread: cancel menginterupsi thread lain.
                new Thread(l::onStop, "muse-touch-stop").start();
            }
        });
        stopParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                // Touchable (tanpa FLAG_NOT_TOUCHABLE) tapi tidak fokus.
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        stopParams.gravity = Gravity.BOTTOM | Gravity.END;
        stopParams.x = dp(12);
        stopParams.y = dp(36);
        stopButton = b;
        try {
            wm.addView(stopButton, stopParams);
            relayoutStop();
        } catch (Throwable e) {
            stopButton = null; stopParams = null;
        }
    }

    private LinearLayout panel;
    private WindowManager.LayoutParams panelParams;
    private TextView titleView;
    private LinearLayout stepsView;
    private TextView noteView;
    private CursorView cursor;
    // Mode ringkas: daftar lengkap hanya tampil sesaat setelah setTask/setStep.
    private boolean expanded;
    // Panel/kursor disembunyikan sementara (gestur beririsan / screenshot).
    private boolean panelSuppressed;
    private boolean cursorSuppressed;
    private long lastLayoutRefreshMs;
    private WindowManager.LayoutParams cursorParams;
    private float cursorX = -1;
    private float cursorY = -1;
    private ValueAnimator cursorAnimator;
    private ValueAnimator rippleAnimator;

    private volatile boolean destroyed;
    private final Runnable hidePanelRunnable = () -> {
        try { if (!taskActive()) setPanelVisible(false); } catch (Throwable ignored) {}
    };
    private final Runnable fadeCursorRunnable = () -> {
        try { fadeCursor(); } catch (Throwable ignored) {}
    };
    private final Runnable shrinkRunnable = () -> {
        try {
            if (expanded) { expanded = false; render(); }
        } catch (Throwable ignored) {}
    };

    /** Semua pekerjaan main-thread dibungkus: overlay tidak boleh menjatuhkan proses. */
    private void post(Runnable r) {
        if (destroyed) return;
        try {
            main.post(() -> {
                if (destroyed) return;
                try { r.run(); } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    OverlayController(Context context) {
        this.context = context.getApplicationContext();
        this.wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    }

    boolean hasPermission() {
        try { return Settings.canDrawOverlays(context); }
        catch (Throwable e) { return false; }
    }

    boolean enabled() {
        try { return !destroyed && Bridge.overlayEnabled(context) && hasPermission(); }
        catch (Throwable e) { return false; }
    }

    // ------------------------------------------------------------- API tugas

    void setTask(String newTitle, List<String> newSteps, int current) {
        post(() -> {
            title = newTitle == null ? "" : newTitle;
            steps.clear();
            statuses.clear();
            for (int i = 0; i < newSteps.size(); i++) {
                steps.add(newSteps.get(i));
                statuses.add(i < current ? DONE : i == current ? ACTIVE : PENDING);
            }
            if (current >= newSteps.size() && !newSteps.isEmpty()) {
                for (int i = 0; i < statuses.size(); i++) statuses.set(i, DONE);
            }
            note = "";
            expandBriefly();
            render();
            scheduleAutoHide();
        });
    }

    void setStep(int index, int status, String stepNote) {
        post(() -> {
            if (index >= 0 && index < statuses.size()) {
                statuses.set(index, status);
                if (status == DONE) {
                    // Langkah aktif berikutnya maju otomatis.
                    for (int i = index + 1; i < statuses.size(); i++) {
                        if (statuses.get(i) == PENDING) { statuses.set(i, ACTIVE); break; }
                    }
                }
            }
            if (stepNote != null && !stepNote.isEmpty()) note = stepNote;
            expandBriefly();
            render();
            scheduleAutoHide();
        });
    }

    void setNote(String text) {
        post(() -> {
            note = text == null ? "" : text;
            render();
            scheduleAutoHide();
        });
    }

    void clear() {
        post(() -> {
            title = "";
            steps.clear();
            statuses.clear();
            note = "";
            expanded = false;
            main.removeCallbacks(hidePanelRunnable);
            main.removeCallbacks(shrinkRunnable);
            setPanelVisible(false);
        });
    }

    /** Dipanggil otomatis sebelum perintah lama dijalankan. */
    void actionStarted(String label, int step) {
        post(() -> {
            if (step >= 0 && step < statuses.size()) statuses.set(step, ACTIVE);
            note = label + "…";
            render();
            main.removeCallbacks(hidePanelRunnable);
        });
    }

    /** Dipanggil otomatis sesudah perintah lama selesai/gagal. */
    void actionFinished(String label, int step, boolean ok) {
        post(() -> {
            if (step >= 0 && step < statuses.size()) {
                statuses.set(step, ok ? DONE : FAILED);
                if (ok) {
                    for (int i = step + 1; i < statuses.size(); i++) {
                        if (statuses.get(i) == PENDING) { statuses.set(i, ACTIVE); break; }
                    }
                }
            }
            if (!steps.isEmpty() && !taskActive() && allDone()) {
                note = "Selesai ✓";
            } else {
                note = label + (ok ? " ✓" : " ✗ gagal");
            }
            render();
            scheduleAutoHide();
        });
    }

    void refreshEnabled() {
        post(() -> {
            if (!enabled()) {
                setPanelVisible(false);
                if (cursor != null) cursor.setVisibility(View.GONE);
                if (stopButton != null) stopButton.setVisibility(View.GONE);
            } else {
                render();
                renderStop();
            }
        });
    }

    /** Posisi/mode panel berubah di MainActivity: tata ulang + gambar ulang. */
    void refreshSettings() {
        post(() -> {
            relayoutPanel();
            render();
        });
    }

    /** Keyboard tampil/hilang: panel bawah naik di atas keyboard. Dithrottle. */
    void refreshLayout() {
        long now = System.currentTimeMillis();
        if (now - lastLayoutRefreshMs < 300) return;
        lastLayoutRefreshMs = now;
        post(() -> { relayoutPanel(); relayoutStop(); });
    }

    /**
     * Anti-halangi gestur: bila titik/jalur target (px layar) beririsan
     * dengan bounds panel, sembunyikan panel selama gestur. Blokir sampai
     * diterapkan di main thread (+1 frame) agar sentuhan tidak lagi
     * tertutup overlay. @return true bila panel disembunyikan dan pemanggil
     * wajib memanggil restorePanelAfterGesture().
     */
    boolean hidePanelIfIntersects(float x1, float y1, float x2, float y2) {
        if (!enabled() || Looper.myLooper() == Looper.getMainLooper()) return false;
        boolean[] hidden = {false};
        CountDownLatch latch = new CountDownLatch(1);
        post(() -> {
            try {
                Rect target = new Rect(
                        Math.round(Math.min(x1, x2)), Math.round(Math.min(y1, y2)),
                        Math.round(Math.max(x1, x2)) + 1, Math.round(Math.max(y1, y2)) + 1);
                if (panel != null && panel.getVisibility() == View.VISIBLE
                        && panel.getWidth() > 0) {
                    int[] loc = new int[2];
                    panel.getLocationOnScreen(loc);
                    Rect bounds = new Rect(loc[0], loc[1],
                            loc[0] + panel.getWidth(), loc[1] + panel.getHeight());
                    bounds.inset(-dp(4), -dp(4));
                    if (Rect.intersects(bounds, target)) {
                        panelSuppressed = true;
                        panel.setVisibility(View.INVISIBLE);
                        hidden[0] = true;
                    }
                }
                // Tombol STOP touchable: sembunyikan juga bila target gestur
                // beririsan dengannya agar tap sintetik tidak tertelan.
                if (stopButton != null && stopButton.getVisibility() == View.VISIBLE
                        && stopButton.getWidth() > 0) {
                    int[] loc = new int[2];
                    stopButton.getLocationOnScreen(loc);
                    Rect bounds = new Rect(loc[0], loc[1],
                            loc[0] + stopButton.getWidth(),
                            loc[1] + stopButton.getHeight());
                    bounds.inset(-dp(4), -dp(4));
                    if (Rect.intersects(bounds, target)) {
                        stopSuppressed = true;
                        stopButton.setVisibility(View.INVISIBLE);
                        hidden[0] = true;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                // Beri satu frame agar jendela benar-benar hilang sebelum gestur.
                main.postDelayed(latch::countDown, hidden[0] ? 50 : 0);
            }
        });
        try { latch.await(800, TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) {}
        return hidden[0];
    }

    void restorePanelAfterGesture() {
        post(() -> {
            if (panelSuppressed) {
                panelSuppressed = false;
                render();
            }
            if (stopSuppressed) {
                stopSuppressed = false;
                renderStop();
            }
        });
    }

    /**
     * Screenshot bersih: sembunyikan panel + kursor, blokir sampai hilang
     * dari layar. Pemanggil wajib restoreAfterScreenshot() di finally.
     */
    void hideAllForScreenshot() {
        if (Looper.myLooper() == Looper.getMainLooper()) return;
        CountDownLatch latch = new CountDownLatch(1);
        post(() -> {
            try {
                panelSuppressed = true;
                cursorSuppressed = true;
                stopSuppressed = true;
                if (panel != null) panel.setVisibility(View.INVISIBLE);
                if (cursor != null) cursor.setVisibility(View.INVISIBLE);
                if (stopButton != null) stopButton.setVisibility(View.INVISIBLE);
            } catch (Throwable ignored) {
            } finally {
                main.postDelayed(latch::countDown, 60);
            }
        });
        try { latch.await(800, TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) {}
    }

    void restoreAfterScreenshot() {
        post(() -> {
            panelSuppressed = false;
            cursorSuppressed = false;
            stopSuppressed = false;
            if (cursor != null) cursor.setVisibility(View.GONE);
            render();
            renderStop();
        });
    }

    void destroy() {
        destroyed = true;
        main.post(() -> { try {
            main.removeCallbacks(hidePanelRunnable);
            main.removeCallbacks(fadeCursorRunnable);
            main.removeCallbacks(shrinkRunnable);
            if (cursorAnimator != null) cursorAnimator.cancel();
            if (rippleAnimator != null) rippleAnimator.cancel();
            try { if (panel != null) wm.removeView(panel); } catch (Throwable ignored) {}
            try { if (cursor != null) wm.removeView(cursor); } catch (Throwable ignored) {}
            try { if (stopButton != null) wm.removeView(stopButton); } catch (Throwable ignored) {}
            stopButton = null;
            stopParams = null;
            panel = null;
            panelParams = null;
            cursor = null;
            } catch (Throwable ignored) {}
        });
    }

    // --------------------------------------------------------------- kursor

    /**
     * Gerakkan kursor halus (easing) ke target dan TUNGGU sampai tiba,
     * supaya gestur sesudahnya terlihat menyusul kursor, bukan lompat.
     * animateMs 0 / tanpa izin = langsung, tanpa menunggu.
     */
    void moveCursorTo(float x, float y, int animateMs) {
        if (!enabled() || animateMs <= 0) {
            main.post(() -> placeCursor(x, y, true));
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        post(() -> {
          try {
            ensureCursor();
            if (cursor == null) { latch.countDown(); return; }
            showCursor();
            float fromX = cursorX < 0 ? x : cursorX;
            float fromY = cursorY < 0 ? y : cursorY;
            if (cursorAnimator != null) cursorAnimator.cancel();
            ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(animateMs);
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> {
                try {
                    float t = (Float) a.getAnimatedValue();
                    placeCursor(fromX + (x - fromX) * t, fromY + (y - fromY) * t, false);
                } catch (Throwable ignored) {}
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) { latch.countDown(); }
                @Override public void onAnimationCancel(Animator a) { latch.countDown(); }
            });
            cursorAnimator = anim;
            anim.start();
          } catch (Throwable e) { latch.countDown(); }
        });
        try { latch.await(animateMs + 600L, TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) {}
    }

    /** Kursor mengikuti jalur swipe selama gestur berjalan (tidak menunggu). */
    void followPath(float x1, float y1, float x2, float y2, int durationMs) {
        if (!enabled()) return;
        post(() -> {
            ensureCursor();
            if (cursor == null) return;
            showCursor();
            placeCursor(x1, y1, false);
            if (cursorAnimator != null) cursorAnimator.cancel();
            ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(Math.max(50, durationMs));
            anim.setInterpolator(new DecelerateInterpolator());
            anim.addUpdateListener(a -> {
                try {
                    float t = (Float) a.getAnimatedValue();
                    placeCursor(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, false);
                } catch (Throwable ignored) {}
            });
            cursorAnimator = anim;
            anim.start();
            scheduleCursorFade(durationMs + 1400);
        });
    }

    /** Kursor mengikuti polyline path selama gestur (tidak menunggu). */
    void followPolyline(final float[] xs, final float[] ys, int durationMs) {
        if (!enabled() || xs == null || ys == null || xs.length < 2) return;
        post(() -> {
            ensureCursor();
            if (cursor == null) return;
            showCursor();
            placeCursor(xs[0], ys[0], false);
            if (cursorAnimator != null) cursorAnimator.cancel();
            final float[] segLen = new float[xs.length - 1];
            float total = 0f;
            for (int i = 0; i < segLen.length; i++) {
                segLen[i] = (float) Math.hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i]);
                total += segLen[i];
            }
            final float totalLen = total;
            ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(Math.max(50, durationMs));
            anim.setInterpolator(new android.view.animation.LinearInterpolator());
            anim.addUpdateListener(a -> {
                try {
                    float t = (Float) a.getAnimatedValue();
                    if (totalLen <= 0f) { placeCursor(xs[xs.length - 1], ys[ys.length - 1], false); return; }
                    float target = t * totalLen;
                    float acc = 0f;
                    for (int i = 0; i < segLen.length; i++) {
                        if (acc + segLen[i] >= target || i == segLen.length - 1) {
                            float f = segLen[i] <= 0f ? 0f : Math.min(1f, (target - acc) / segLen[i]);
                            placeCursor(xs[i] + (xs[i + 1] - xs[i]) * f,
                                    ys[i] + (ys[i + 1] - ys[i]) * f, false);
                            return;
                        }
                        acc += segLen[i];
                    }
                } catch (Throwable ignored) {}
            });
            cursorAnimator = anim;
            anim.start();
            scheduleCursorFade(durationMs + 1400);
        });
    }

    /** Ripple di titik tap. */
    void ripple(float x, float y) {
        if (!enabled()) return;
        post(() -> {
            ensureCursor();
            if (cursor == null) return;
            showCursor();
            placeCursor(x, y, false);
            if (rippleAnimator != null) rippleAnimator.cancel();
            ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
            anim.setDuration(380);
            anim.setInterpolator(new DecelerateInterpolator());
            final CursorView target = cursor;
            anim.addUpdateListener(a -> {
                try {
                    target.rippleT = (Float) a.getAnimatedValue();
                    target.invalidate();
                } catch (Throwable ignored) {}
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) {
                    try { target.rippleT = -1; target.invalidate(); }
                    catch (Throwable ignored) {}
                }
                @Override public void onAnimationCancel(Animator a) {
                    try { target.rippleT = -1; target.invalidate(); }
                    catch (Throwable ignored) {}
                }
            });
            rippleAnimator = anim;
            anim.start();
            scheduleCursorFade(1600);
        });
    }

    private void placeCursor(float x, float y, boolean scheduleFade) {
        ensureCursor();
        if (cursor == null || cursorParams == null) return;
        showCursor();
        cursorX = x;
        cursorY = y;
        int size = dp(56);
        cursorParams.x = Math.round(x - size / 2f);
        cursorParams.y = Math.round(y - size / 2f);
        try { wm.updateViewLayout(cursor, cursorParams); } catch (Throwable ignored) {}
        if (scheduleFade) scheduleCursorFade(1600);
    }

    private void showCursor() {
        if (cursor == null || cursorSuppressed) return;
        main.removeCallbacks(fadeCursorRunnable);
        cursor.setAlpha(1f);
        cursor.setVisibility(View.VISIBLE);
    }

    private void scheduleCursorFade(int delayMs) {
        main.removeCallbacks(fadeCursorRunnable);
        main.postDelayed(fadeCursorRunnable, delayMs);
    }

    private void fadeCursor() {
        if (cursor == null || cursor.getVisibility() != View.VISIBLE) return;
        cursor.animate().alpha(0f).setDuration(300)
                .withEndAction(() -> {
                    try { if (cursor != null) cursor.setVisibility(View.GONE); }
                    catch (Throwable ignored) {}
                })
                .start();
    }

    private void ensureCursor() {
        if (cursor != null || !enabled()) return;
        cursor = new CursorView(context);
        int size = dp(56);
        cursorParams = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        cursorParams.gravity = Gravity.TOP | Gravity.START;
        cursorParams.x = -size;
        cursorParams.y = -size;
        try { wm.addView(cursor, cursorParams); }
        catch (Throwable e) { cursor = null; cursorParams = null; }
    }

    // ---------------------------------------------------------------- panel

    private boolean taskActive() {
        for (int s : statuses) if (s == ACTIVE) return true;
        return false;
    }

    private boolean allDone() {
        for (int s : statuses) if (s != DONE) return false;
        return !statuses.isEmpty();
    }

    private void scheduleAutoHide() {
        main.removeCallbacks(hidePanelRunnable);
        if (!taskActive()) main.postDelayed(hidePanelRunnable, 8000);
    }

    private void setPanelVisible(boolean visible) {
        if (panel != null) panel.setVisibility(
                visible && !panelSuppressed ? View.VISIBLE : View.GONE);
    }

    /** Daftar lengkap sesaat (2,5 dtk), lalu menyusut jadi pill ringkas. */
    private void expandBriefly() {
        expanded = true;
        main.removeCallbacks(shrinkRunnable);
        if (!"full".equals(Bridge.overlayMode(context))) {
            main.postDelayed(shrinkRunnable, 2500);
        }
    }

    private void render() {
        if (!enabled()) {
            setPanelVisible(false);
            return;
        }
        ensurePanel();
        if (panel == null || titleView == null || stepsView == null || noteView == null) return;
        if (title.isEmpty() && steps.isEmpty() && note.isEmpty()) {
            setPanelVisible(false);
            return;
        }
        boolean full = expanded || "full".equals(Bridge.overlayMode(context));
        titleView.setText(title.isEmpty() ? "Muse sedang bekerja" : title);
        stepsView.removeAllViews();
        if (full) {
            for (int i = 0; i < steps.size(); i++) {
                stepsView.addView(stepRow(i));
            }
        } else {
            // Pill ringkas: hanya langkah aktif (atau ringkasan selesai/gagal).
            int show = -1;
            for (int i = 0; i < statuses.size(); i++) {
                if (statuses.get(i) == ACTIVE) { show = i; break; }
            }
            if (show < 0 && !steps.isEmpty()) {
                for (int i = statuses.size() - 1; i >= 0; i--) {
                    if (statuses.get(i) == FAILED) { show = i; break; }
                }
            }
            if (show < 0 && !steps.isEmpty()) show = steps.size() - 1;
            if (show >= 0) stepsView.addView(stepRow(show));
        }
        stepsView.setVisibility(steps.isEmpty() ? View.GONE : View.VISIBLE);
        noteView.setText(note);
        noteView.setVisibility(note.isEmpty() ? View.GONE : View.VISIBLE);
        relayoutPanel();
        panel.setVisibility(panelSuppressed ? View.INVISIBLE : View.VISIBLE);
    }

    private TextView stepRow(int i) {
        int s = statuses.get(i);
        String symbol = s == DONE ? "✓" : s == FAILED ? "✗" : s == ACTIVE ? "▶" : "○";
        TextView row = new TextView(context);
        row.setText(symbol + "  " + steps.get(i));
        row.setTextSize(13);
        row.setSingleLine(true);
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setTextColor(s == ACTIVE ? Color.WHITE
                : s == DONE ? Color.rgb(165, 214, 167)
                : s == FAILED ? Color.rgb(239, 154, 154)
                : Color.rgb(176, 190, 197));
        if (s == ACTIVE) row.setTypeface(Typeface.DEFAULT_BOLD);
        row.setPadding(0, dp(1), 0, dp(1));
        return row;
    }

    /**
     * Tata letak panel sesuai pengaturan: default bawah-kiri lebar maks
     * 78% layar di atas navigation bar; bila keyboard tampil, naik ke
     * atas keyboard. Mode Atas tetap tersedia untuk yang memilihnya.
     */
    private void relayoutPanel() {
        if (panel == null || panelParams == null) return;
        try {
            int screenW = context.getResources().getDisplayMetrics().widthPixels;
            int screenH = context.getResources().getDisplayMetrics().heightPixels;
            panelParams.width = Math.round(screenW * (stopDesired ? 0.66f : 0.78f));
            panelParams.x = dp(12);
            if ("top".equals(Bridge.overlayPosition(context))) {
                panelParams.gravity = Gravity.TOP | Gravity.START;
                panelParams.y = dp(30);
            } else {
                panelParams.gravity = Gravity.BOTTOM | Gravity.START;
                int y = dp(36); // di atas navigation/gesture bar
                KeyboardTopProvider p = keyboardTopProvider;
                if (p != null) {
                    int kbTop = p.keyboardTopPx();
                    if (kbTop > 0 && kbTop < screenH) {
                        y = Math.max(y, screenH - kbTop + dp(8));
                    }
                }
                panelParams.y = y;
            }
            wm.updateViewLayout(panel, panelParams);
        } catch (Throwable ignored) {}
    }

    private void ensurePanel() {
        if (panel != null) return;
        panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(225, 18, 24, 32));
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), Color.argb(90, 255, 255, 255));
        panel.setBackground(bg);
        panel.setPadding(dp(14), dp(10), dp(14), dp(10));

        titleView = new TextView(context);
        titleView.setTextSize(13.5f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(Color.WHITE);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        panel.addView(titleView);

        stepsView = new LinearLayout(context);
        stepsView.setOrientation(LinearLayout.VERTICAL);
        stepsView.setPadding(0, dp(4), 0, 0);
        panel.addView(stepsView);

        noteView = new TextView(context);
        noteView.setTextSize(12.5f);
        noteView.setTextColor(Color.rgb(144, 202, 249));
        noteView.setSingleLine(true);
        noteView.setEllipsize(TextUtils.TruncateAt.END);
        noteView.setPadding(0, dp(5), 0, 0);
        panel.addView(noteView);

        int width = Math.round(
                context.getResources().getDisplayMetrics().widthPixels * 0.78f);
        panelParams = new WindowManager.LayoutParams(
                width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        panelParams.gravity = Gravity.BOTTOM | Gravity.START;
        panelParams.x = dp(12);
        panelParams.y = dp(36);
        try {
            wm.addView(panel, panelParams);
            relayoutPanel();
        } catch (Throwable e) {
            panel = null; panelParams = null;
            titleView = null; stepsView = null; noteView = null;
        }
    }

    private int dp(int v) {
        return Math.round(v * context.getResources().getDisplayMetrics().density);
    }

    /** Ring kursor + titik tengah + ripple tap. */
    static final class CursorView extends View {
        float rippleT = -1;
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CursorView(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3f * c.getResources().getDisplayMetrics().density);
            ring.setColor(Color.rgb(255, 112, 67));
            dot.setStyle(Paint.Style.FILL);
            dot.setColor(Color.rgb(255, 112, 67));
            ripplePaint.setStyle(Paint.Style.STROKE);
            ripplePaint.setStrokeWidth(2.5f * c.getResources().getDisplayMetrics().density);
            ripplePaint.setColor(Color.rgb(255, 112, 67));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float density = getResources().getDisplayMetrics().density;
            if (rippleT >= 0) {
                ripplePaint.setAlpha(Math.round(220 * (1f - rippleT)));
                canvas.drawCircle(cx, cy, (10 + 17 * rippleT) * density, ripplePaint);
            }
            canvas.drawCircle(cx, cy, 11 * density, ring);
            canvas.drawCircle(cx, cy, 3.5f * density, dot);
        }
    }
}
