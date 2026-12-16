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

/**
 * Debug-only walkthrough of every UI state with synthetic data, for emulators without ARCore.
 * adb shell am start -n dev.zylinderscan/.ScanActivity --ez demo true [--es demo_state result]
 * States: preparing, ready, editing, help, recording, fast, more, analysing, result, failure, partial, control.
 */
final class DemoScan {
    static final String EXTRA_DEMO = "demo";
    static final String EXTRA_STATE = "demo_state";
    private static final long DEMO_SWEEP_MS = 8_000;
    private static final int DEMO_FRAMES = 47;

    private final Activity activity;
    private final ScanScreen screen;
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

    void show(String state) {
        screen.setTracking(!"preparing".equals(state));
        switch (state == null ? "ready" : state) {
            // Dialogs need the window to be attached.
            case "editing" -> handler.postDelayed(screen::openScrewEditor, 800);
            case "help" -> handler.postDelayed(screen::showHelp, 800);
            case "recording" -> screen.showRecording(new ScanScreen.Sweep(0.55f, 0.58f, 1, 22, false, false));
            case "fast" -> screen.showRecording(new ScanScreen.Sweep(0.3f, 0.36f, 0, 9, true, false));
            case "more" -> screen.showRecording(new ScanScreen.Sweep(1, 0.94f, 2, 31, false, true));
            case "analysing" -> screen.showAnalysing(DEMO_FRAMES);
            case "result" -> screen.showResult(true, result(true), DEMO_SWEEP_MS, null);
            case "failure" -> screen.showResult(true, result(false), 9_400, null);
            case "partial" -> showStopped(5_200, 21);
            case "control" -> {
                screen.showResult(true, result(true), DEMO_SWEEP_MS, null);
                screen.openControlImage();
            }
            default -> screen.showIdle(null);
        }
    }

    void startScan() {
        startedAt = SystemClock.elapsedRealtime();
        tick();
    }

    private void tick() {
        long elapsed = SystemClock.elapsedRealtime() - startedAt;
        float progress = Math.min(1, elapsed / (float) DEMO_SWEEP_MS);
        if (progress < 1) {
            screen.showRecording(new ScanScreen.Sweep(progress, progress, Math.min(2, (int) (progress * 3)),
                    Math.round(DEMO_FRAMES * progress), false, false));
            handler.postDelayed(this::tick, 66);
            return;
        }
        screen.showAnalysing(DEMO_FRAMES);
        boolean success = runs++ % 2 == 0;
        handler.postDelayed(() -> screen.showResult(true, result(success), DEMO_SWEEP_MS, null), 2500);
    }

    void showStopped() {
        long elapsed = SystemClock.elapsedRealtime() - startedAt;
        showStopped(elapsed, Math.round(DEMO_FRAMES * Math.min(1, elapsed / (float) DEMO_SWEEP_MS)));
    }

    private void showStopped(long durationMs, int frames) {
        screen.showResult(false, new ScanArchive.Result("ZylinderScan-demo.zip", null, frames, 0, null, null),
                durationMs, activity.getString(R.string.result_stopped));
    }

    void reset() {
        handler.removeCallbacksAndMessages(null);
        screen.showIdle(null);
    }

    void stop() {
        handler.removeCallbacksAndMessages(null);
    }

    private ScanArchive.Result result(boolean success) {
        if (!success) {
            CylinderAnalyzer.Measurement failed = CylinderAnalyzer.Measurement.failed(
                    "Schraubenkopf nicht gefunden. Scanne erneut und halte den Stulp länger im Bild.", "demo");
            return new ScanArchive.Result("ZylinderScan-demo.zip", null, 52, 0, failed, null);
        }
        ScanFrame frame = syntheticFrame();
        // Camera looks at the door edge from 30 cm; the cylinder axis runs along camera +y, 55 mm behind the faceplate.
        CylinderAnalyzer.Circle3 screw = new CylinderAnalyzer.Circle3(
                Geo.v(0, 0, -0.30), Geo.v(0, 0, 1), 0.0046);
        CylinderAnalyzer.Circle3 left = new CylinderAnalyzer.Circle3(
                Geo.v(0, -0.0304, -0.355), Geo.v(0, 1, 0), 0.026);
        CylinderAnalyzer.Circle3 right = new CylinderAnalyzer.Circle3(
                Geo.v(0, 0.0352, -0.355), Geo.v(0, 1, 0), 0.026);
        CylinderAnalyzer.Measurement m = new CylinderAnalyzer.Measurement(true, null, 30.4, 35.2, 31.0, 35.9,
                0.981, screw, left, right, Geo.v(0, 1, 0), 0, "demo");
        return new ScanArchive.Result("ZylinderScan-demo.zip", null, DEMO_FRAMES, 0, m,
                ResultOverlay.render(frame, m, 1));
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
