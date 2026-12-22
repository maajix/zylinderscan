package dev.zylinderscan;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.net.Uri;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Debug-only walkthrough of every UI state with synthetic data, for emulators without ARCore.
 * adb shell am start -n dev.zylinderscan/.ScanActivity --ez demo true [--es demo_state result]
 * States: preparing, ready, editing, help, recording, fast, more, analysing, result, failure, partial, control,
 * history, history-empty, history-undo, history-clear, history-entry,
 * guide-tap, guide-high, guide-far, guide-ok, guide-edge (scan guide m12), guide-search, guide-estimated,
 * upright (held sideways while recording).
 */
final class DemoScan {
    static final String EXTRA_DEMO = "demo";
    static final String EXTRA_STATE = "demo_state";
    private static final long DEMO_SWEEP_MS = 8_000;
    private static final int DEMO_FRAMES = 47;

    private static final float TARGET_CM = (float) (ScanGuide.TARGET_DISTANCE_M * 100);
    private final Activity activity;
    private final ScanScreen screen;
    private final Store store = new Store();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private long startedAt;
    private int runs;

    DemoScan(Activity activity, ScanScreen screen) {
        this.activity = activity;
        this.screen = screen;
        screen.setBackdrop(backdrop());
    }

    /** Only honoured in debuggable builds; release behaviour is unchanged. */
    static boolean requested(Activity activity) {
        return (activity.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && activity.getIntent().getBooleanExtra(EXTRA_DEMO, false);
    }

    /** In-memory history; the demo never touches saved scans. */
    HistoryStore store() {
        return store;
    }

    void show(String state) {
        screen.setTracking(!"preparing".equals(state));
        if (state != null && state.startsWith("history")) store.fill(!"history-empty".equals(state));
        switch (state == null ? "ready" : state) {
            case "history", "history-empty" -> screen.showHistory();
            case "history-undo" -> {
                screen.showHistory();
                handler.postDelayed(() -> screen.historyScreen().showDeleted(1), 600);
            }
            case "history-clear" -> {
                screen.showHistory();
                handler.postDelayed(() -> screen.historyScreen().showClearDialog(), 800);
            }
            case "history-entry" -> {
                screen.showHistory();
                ScanHistory.Entry e = store.entries.get(1);
                handler.postDelayed(() -> screen.showEntry(e, store.overlay(e), true), 600);
            }
            // Dialogs need the window to be attached.
            case "editing" -> handler.postDelayed(screen::openScrewEditor, 800);
            case "help" -> handler.postDelayed(screen::showHelp, 800);
            case "recording", "guide-left" -> recording(new ScanScreen.Sweep(0.3f, 0.6f, 0, 0.2f, -1, 15, false, false),
                    ScanGuide.Hint.GO_LEFT, 0, 0, 1);
            case "guide-right" -> recording(new ScanScreen.Sweep(0.7f, 1, 0.4f, 0.7f, 1, 34, false, false),
                    ScanGuide.Hint.GO_RIGHT, 0, 0, 1);
            case "fast" -> recording(new ScanScreen.Sweep(0.2f, 0.4f, 0, 0.3f, -1, 9, true, false), ScanGuide.Hint.TOO_FAST,
                    0.05f, 0.03f, 1);
            case "more" -> recording(new ScanScreen.Sweep(1, 1, 1, 0.97f, 0, 26, false, true), ScanGuide.Hint.MORE_FRAMES,
                    -0.04f, 0, 1);
            // The five states of mock m12: tap, too high, too far, fits, lock leaving the picture.
            case "guide-tap" -> screen.showIdle(null);
            case "guide-high" -> recording(new ScanScreen.Sweep(0.2f, 0.4f, 0, 0.3f, -1, 10, false, false), ScanGuide.Hint.LOWER,
                    0, -0.23f, 1);
            // Tapped without a measured point: the search, and its fallback with the dashed (estimated) ring.
            case "guide-search" -> {
                screen.showIdle(null);
                screen.setSearching(true);
            }
            case "guide-estimated" -> {
                screen.setAnchored(true);
                screen.aim().show(new AimView.State(true, true, 0.04f, 0.06f, Float.NaN, ScanGuide.Hint.OK));
                screen.showAim(new ScanScreen.Guide(ScanGuide.Hint.OK, 0, ScanGuide.Side.LEFT, 0));
            }
            case "guide-far" -> recording(new ScanScreen.Sweep(0.25f, 0.5f, 0, 0.25f, -1, 12, false, false), ScanGuide.Hint.CLOSER,
                    0, 0, TARGET_CM / 42f);
            case "guide-ok" -> {
                screen.showIdle(null);
                aimTap();
            }
            case "guide-edge" -> recording(new ScanScreen.Sweep(0.6f, 1, 0.2f, 0.6f, 1, 30, false, false), ScanGuide.Hint.CENTER,
                    -1.35f, 0.02f, 1);
            case "upright" -> {
                recording(new ScanScreen.Sweep(0.3f, 0.6f, 0, 0.2f, -1, 15, false, false), ScanGuide.Hint.UPRIGHT, 0, 0, 1);
                screen.setSideways(true, 90);
            }
            case "analysing" -> screen.showAnalysing(DEMO_FRAMES);
            case "result" -> showResult(true);
            case "failure" -> showResult(false);
            // Measured, but the storage was full.
            case "unsaved" -> screen.showEntry(entry(null, System.currentTimeMillis(), DEMO_FRAMES, DEMO_SWEEP_MS, true, 30.4, 35.2,
                    null, null, true, 0), overlay(), false);
            case "partial" -> showStopped(5_200, 21);
            case "control" -> {
                showResult(true);
                screen.openControlImage();
            }
            default -> screen.showIdle(null);
        }
    }

    /** A recording with the guide showing one hint; the lock at ndc (x, y), ringScale = target distance / distance. */
    private void recording(ScanScreen.Sweep sweep, ScanGuide.Hint hint, float x, float y, float ringScale) {
        screen.setAnchored(true);
        ScanGuide.Side side = ScanGuide.side(true, x, y);
        int heightCm = hint == ScanGuide.Hint.LOWER || hint == ScanGuide.Hint.HIGHER ? 15 : 0;
        screen.showRecording(sweep, new ScanScreen.Guide(hint, Math.round(TARGET_CM / ringScale), side, heightCm));
        screen.aim().show(new AimView.State(true, true, x, y, ringScale, hint));
    }

    /** Demo: a tap sets the lock in the middle, at the right distance. */
    void aimTap() {
        screen.setAnchored(true);
        screen.aim().show(new AimView.State(true, true, 0, 0, 1, ScanGuide.Hint.OK));
        screen.showAim(new ScanScreen.Guide(ScanGuide.Hint.OK, Math.round(TARGET_CM), ScanGuide.Side.LEFT, 0));
    }

    void startScan() {
        startedAt = SystemClock.elapsedRealtime();
        tick();
    }

    private void tick() {
        long elapsed = SystemClock.elapsedRealtime() - startedAt;
        float progress = Math.min(1, elapsed / (float) DEMO_SWEEP_MS);
        if (progress < 1) {
            // A third of the time to the left, then over the front to the right.
            float left = Math.min(1, progress * 3), right = Math.max(0, progress * 1.5f - 0.5f);
            float position = progress < 1 / 3f ? 0.5f - 0.5f * left : 0.5f * (progress - 1 / 3f) * 3;
            int next = left < 1 ? -1 : 1;
            recording(new ScanScreen.Sweep(0.5f * (left + right), left, right, position, next,
                    Math.round(DEMO_FRAMES * progress), false, false),
                    next < 0 ? ScanGuide.Hint.GO_LEFT : ScanGuide.Hint.GO_RIGHT, 0, 0, 1);
            handler.postDelayed(this::tick, 66);
            return;
        }
        screen.setAnchored(false);
        screen.showAnalysing(DEMO_FRAMES);
        boolean success = runs++ % 2 == 0;
        handler.postDelayed(() -> showResult(success), 2500);
    }

    void showStopped() {
        screen.setAnchored(false);
        long elapsed = SystemClock.elapsedRealtime() - startedAt;
        showStopped(elapsed, Math.round(DEMO_FRAMES * Math.min(1, elapsed / (float) DEMO_SWEEP_MS)));
    }

    private void showStopped(long durationMs, int frames) {
        screen.showEntry(entry("4", System.currentTimeMillis(), frames, durationMs, false, Double.NaN, Double.NaN,
                null, activity.getString(R.string.result_stopped), true, 6_100_000), null, false);
    }

    private void showResult(boolean success) {
        long now = System.currentTimeMillis();
        if (success) {
            screen.showEntry(entry("1", now, DEMO_FRAMES, DEMO_SWEEP_MS, true, 30.4, 35.2, null, null, true, 9_200_000),
                    overlay(), false);
        } else {
            screen.showEntry(entry("2", now, 52, 9_400, true, Double.NaN, Double.NaN, FAILURE, null, true, 9_800_000),
                    null, false);
        }
    }

    private static final String FAILURE =
            "Schraubenkopf nicht gefunden. Scanne erneut und halte den Stulp länger im Bild.";

    private static ScanHistory.Entry entry(String id, long createdAt, int frames, long durationMs, boolean complete,
            double left, double right, String failure, String note, boolean innerLeft, long bytes) {
        boolean measured = Double.isFinite(left);
        return new ScanHistory.Entry(id, createdAt, "ZylinderScan-demo-" + id + ".zip", frames, durationMs, complete,
                measured, left, right, failure, note, innerLeft, 9.2, bytes);
    }

    /** Four scans of the last days: measured, measured with Innen right, failed, stopped. */
    private final class Store implements HistoryStore {
        // Read on the history thread, changed on the UI thread.
        final List<ScanHistory.Entry> entries = new CopyOnWriteArrayList<>();
        private Bitmap overlay;

        void fill(boolean withScans) {
            entries.clear();
            if (!withScans) return;
            long day = 86_400_000L;
            long now = System.currentTimeMillis();
            entries.add(entry("1", now - 2 * 3_600_000L, DEMO_FRAMES, DEMO_SWEEP_MS, true, 30.4, 35.2, null, null,
                    true, 9_200_000));
            entries.add(entry("2", now - day - 5 * 3_600_000L, 51, 9_100, true, 40.1, 30.6, null, null, false,
                    9_900_000));
            entries.add(entry("3", now - 3 * day, 52, 9_400, true, Double.NaN, Double.NaN, FAILURE, null, true,
                    9_800_000));
            entries.add(entry("4", now - 6 * day, 21, 5_200, false, Double.NaN, Double.NaN, null,
                    activity.getString(R.string.result_stopped), true, 4_100_000));
        }

        @Override public List<ScanHistory.Entry> list() {
            return new ArrayList<>(entries);
        }

        @Override public Bitmap thumbnail(ScanHistory.Entry e) {
            Bitmap source = e.measured() ? overlay(e) : backdrop();
            float scale = 192f / Math.max(source.getWidth(), source.getHeight());
            return Bitmap.createScaledBitmap(source, Math.round(source.getWidth() * scale),
                    Math.round(source.getHeight() * scale), true);
        }

        @Override public Bitmap overlay(ScanHistory.Entry e) {
            if (!e.measured()) return null;
            synchronized (this) {
                if (overlay == null) overlay = DemoScan.overlay();
                return overlay;
            }
        }

        @Override public void delete(ScanHistory.Entry e) {
            entries.removeIf(x -> x.id().equals(e.id()));
        }

        @Override public void update(ScanHistory.Entry e) {
        }

        @Override public Uri shareUri(ScanHistory.Entry e) {
            return null;
        }
    }

    void reset() {
        handler.removeCallbacksAndMessages(null);
        screen.setAnchored(false);
        screen.showIdle(null);
    }

    void stop() {
        handler.removeCallbacksAndMessages(null);
    }

    /** Overlay of the synthetic frame with the demo measurement (30,4 / 35,2 mm). */
    private static Bitmap overlay() {
        ScanFrame frame = syntheticFrame();
        // Camera looks at the door edge from 30 cm; the cylinder axis runs along camera +y, 55 mm behind the faceplate.
        CylinderAnalyzer.Circle3 screw = new CylinderAnalyzer.Circle3(
                Geo.v(0, 0, -0.30), Geo.v(0, 0, 1), 0.0046);
        CylinderAnalyzer.Circle3 left = new CylinderAnalyzer.Circle3(
                Geo.v(0, -0.0304, -0.355), Geo.v(0, 1, 0), 0.026);
        CylinderAnalyzer.Circle3 right = new CylinderAnalyzer.Circle3(
                Geo.v(0, 0.0352, -0.355), Geo.v(0, 1, 0), 0.026);
        CylinderAnalyzer.Measurement m = new CylinderAnalyzer.Measurement(true, null, 30.4, 35.2, 31.0, 35.9,
                0.981, screw, left, right, Geo.v(0, 1, 0), 0, "demo", 0);
        return ResultOverlay.render(frame, m, 1);
    }

    /** Bright still scene (light wall, door edge with faceplate and rosettes) to check contrast over the camera. */
    private static Bitmap backdrop() {
        int w = 540;
        int h = 1170;
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bitmap);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, h, 0xFFF1EEE7, 0xFFCFC8BA, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        p.setColor(0xFFFAFAF8);
        c.drawRect(130, 0, 250, h, p);
        p.setColor(0xFFE2E0DA);
        c.drawRect(300, 0, 380, h, p);
        p.setColor(0xFFC3C8CF);
        c.drawRect(250, 80, 300, h - 80, p);
        p.setColor(0xFF9AA0A8);
        c.drawCircle(275, 560, 9, p);
        p.setColor(0xFFB8BDC4);
        c.drawOval(205, 640, 250, 760, p);
        c.drawOval(300, 640, 335, 760, p);
        p.setColor(0xFF8D939B);
        c.drawOval(215, 670, 240, 730, p);
        return bitmap;
    }

    /**
     * 640x480 grey image of a door edge, drawn in portrait coordinates (X = 480 - v, Y = u).
     * With f = 1400 px: door edge (40 mm at 0.30 m) spans X 147..333, faceplate X 184..296,
     * rosettes (outer faces 30.4 / 35.2 mm at 0.355 m) X 120..161 and 319..379, Y 320 +- 102.
     */
    private static ScanFrame syntheticFrame() {
        int width = 640;
        int height = 480;
        byte[] gray = new byte[width * height];
        for (int v = 0; v < height; v++) {
            for (int u = 0; u < width; u++) {
                int x = height - v;
                int y = u;
                int value = 50 + y / 16;
                if (x >= 147 && x <= 333) value = 150;
                if (x >= 184 && x <= 296 && y >= 20 && y <= 620) value = 205;
                boolean rosette = y >= 218 && y <= 422 && ((x >= 120 && x <= 161) || (x >= 319 && x <= 379));
                if (rosette) value = 110;
                int dx = x - 240;
                int dy = y - 320;
                if (dx * dx + dy * dy <= 21 * 21) value = 90;
                gray[v * width + u] = (byte) value;
            }
        }
        return new ScanFrame(0, 0, width, height, gray, 1400, 1400, 320, 240,
                ScanFrame.rotationFromQuaternion(new double[]{0, 0, 0, 1}), new double[3], Geo.v(-1, 0, 0));
    }
}
