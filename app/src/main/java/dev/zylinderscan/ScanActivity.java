package dev.zylinderscan;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.WindowManager;
import android.widget.Toast;
import com.google.ar.core.Anchor;
import com.google.ar.core.ArCoreApk;
import com.google.ar.core.Camera;
import com.google.ar.core.CameraConfigFilter;
import com.google.ar.core.Config;
import com.google.ar.core.Frame;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.TrackingState;
import java.io.IOException;
import java.util.Comparator;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public final class ScanActivity extends Activity implements ScanScreen.Listener {
    /** Hard limit of one capture; it normally ends earlier, when the swing is complete. */
    static final long MAX_CAPTURE_MS = 15_000;
    /** At the time limit a swing of at least this share is still analysed. */
    private static final double ANALYSE_AT_LIMIT = 0.85;
    private static final long UI_UPDATE_MS = 66;
    private static final int CAMERA_PERMISSION = 1;
    private static final String TAG = "ZylinderScan";
    private static final int MAX_IMAGE_PIXELS = 2_100_000;
    private static final int MIN_IMAGE_LONG_SIDE = 1280;
    private static final int MIN_IMAGE_SHORT_SIDE = 720;

    private final Renderer renderer = new Renderer();
    private GLSurfaceView surface;
    private ScanScreen screen;
    private DemoScan demo;
    private Session session;
    private boolean depthEnabled;
    private boolean running;
    private boolean installRequested;
    private boolean permissionRequested;
    private boolean scanning;
    private boolean tracking;
    private volatile int rotation;
    // UI thread: archives still writing or analysing, the one whose result is awaited, and its id.
    private int pendingSaves;
    private ScanArchive awaited;
    private int scanId;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setContentView(R.layout.activity_scan);
        screen = new ScanScreen(this, this);
        surface = findViewById(R.id.preview);
        surface.setEGLContextClientVersion(2);
        surface.setPreserveEGLContextOnPause(true);
        surface.setRenderer(renderer);
        if (DemoScan.requested(this)) {
            demo = new DemoScan(this, screen);
            demo.show(getIntent().getStringExtra(DemoScan.EXTRA_STATE));
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (demo == null) initializeCamera();
    }

    private void initializeCamera() {
        if (running) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!permissionRequested) {
                permissionRequested = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            }
            return;
        }
        try {
            if (session == null) {
                ArCoreApk.InstallStatus install = ArCoreApk.getInstance().requestInstall(this, !installRequested);
                if (install == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true;
                    screen.showIdle(getString(R.string.error_arcore_install));
                    return;
                }
                session = new Session(this);
                // Depth is optional: it is recorded when available, the measurement uses the camera images.
                depthEnabled = session.isDepthModeSupported(Config.DepthMode.AUTOMATIC);
                selectImageSize(session);
                Config config = session.getConfig();
                config.setDepthMode(depthEnabled ? Config.DepthMode.AUTOMATIC : Config.DepthMode.DISABLED);
                config.setFocusMode(Config.FocusMode.AUTO);
                config.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED);
                session.configure(config);
            }
            rotation = getWindowManager().getDefaultDisplay().getRotation();
            session.resume();
            if (!scanning) screen.showIdle(null);
            Session current = session;
            surface.queueEvent(() -> renderer.resume(current));
            surface.onResume();
            running = true;
        } catch (Exception e) {
            if (session != null) session.close();
            session = null;
            Log.e(TAG, "ARCore could not start", e);
            screen.showIdle(getString(R.string.error_arcore));
        }
    }

    /** Largest CPU image up to 2.1 MP; warns when the device cannot deliver at least 1280x720. */
    private void selectImageSize(Session session) {
        session.getSupportedCameraConfigs(new CameraConfigFilter(session)).stream()
                .filter(config -> pixels(config.getImageSize()) <= MAX_IMAGE_PIXELS)
                .max(Comparator.comparingInt(config -> pixels(config.getImageSize())))
                .ifPresent(session::setCameraConfig);
        Size size = session.getCameraConfig().getImageSize();
        int longSide = Math.max(size.getWidth(), size.getHeight());
        int shortSide = Math.min(size.getWidth(), size.getHeight());
        boolean tooSmall = longSide < MIN_IMAGE_LONG_SIDE || shortSide < MIN_IMAGE_SHORT_SIDE;
        Log.i(TAG, "CPU image " + size.getWidth() + "x" + size.getHeight() + ", depth " + depthEnabled);
        screen.setNotice(tooSmall ? getString(R.string.error_low_resolution, size.getWidth(), size.getHeight()) : null);
    }

    private static int pixels(Size size) {
        return size.getWidth() * size.getHeight();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != CAMERA_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            initializeCamera();
        } else {
            screen.showIdle(getString(R.string.error_permission));
        }
    }

    @Override protected void onPause() {
        if (running) {
            surface.queueEvent(renderer::pause);
            surface.onPause();
            session.pause();
            running = false;
            tracking = false;
            screen.setTracking(false);
        }
        super.onPause();
    }

    @Override public void onBackPressed() {
        if (!screen.onBack()) super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (demo != null) demo.stop();
        if (session != null) session.close();
        super.onDestroy();
    }

    @Override public void onStartScan(double screwMm) {
        if (demo != null) {
            demo.startScan();
            return;
        }
        if (!running || !tracking || scanning) return;
        if (pendingSaves > 0) {
            // Two analyses at once could exhaust the heap.
            screen.showIdle(getString(R.string.error_busy));
            return;
        }
        scanning = true;
        screen.showStarting();
        surface.queueEvent(() -> renderer.requestScan(screwMm));
    }

    @Override public void onStopScan() {
        if (demo != null) {
            demo.stop();
            demo.showStopped();
            return;
        }
        surface.queueEvent(renderer::stop);
    }

    @Override public void onCancelAnalysis() {
        if (demo != null) {
            demo.reset();
            return;
        }
        // The analyzer cannot be interrupted: skip it if it has not started and ignore a late result.
        if (awaited != null) awaited.cancelAnalysis();
        awaited = null;
        scanId++;
        scanning = false;
        screen.showIdle(null);
    }

    @Override public void onNewScan() {
        if (demo != null) demo.reset();
        else screen.showIdle(null);
    }

    @Override public void onShare(Uri uri) {
        if (uri == null) {
            Toast.makeText(this, R.string.share_demo, Toast.LENGTH_SHORT).show();
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(null, uri));
        startActivity(Intent.createChooser(send, getString(R.string.share_title)));
    }

    private void scanEnded(String message) {
        if (isDestroyed()) return;
        scanning = false;
        screen.showIdle(message);
    }

    private void saving(ScanArchive archive, boolean complete, int frames) {
        pendingSaves++;
        awaited = archive;
        if (complete) screen.showAnalysing(frames);
        else screen.showSaving(frames);
    }

    private void scanFinished(int id, boolean complete, ScanArchive.Result result, long durationMs, int reason) {
        pendingSaves--;
        if (isDestroyed() || id != scanId) return;
        awaited = null;
        scanning = false;
        if (result == null) screen.showIdle(getString(R.string.error_not_saved));
        else screen.showResult(complete, result, durationMs, reason == 0 ? null : getString(reason));
    }

    private final class Renderer implements GLSurfaceView.Renderer {
        private CameraPreview preview;
        private Session activeSession;
        private boolean bindTexture = true;
        private int width;
        private int height;
        private Boolean lastTracking;
        private ScanArchive archive;
        private Anchor anchor;
        private SweepTracker sweep;
        private long startedAt;
        private long lastUiUpdate;
        private boolean pending;
        private double screwDiameterMm;
        private boolean cameraFailed;

        @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            preview = new CameraPreview();
            bindTexture = true;
        }

        @Override public void onSurfaceChanged(GL10 gl, int w, int h) {
            width = w;
            height = h;
            GLES20.glViewport(0, 0, w, h);
        }

        @Override public void onDrawFrame(GL10 gl) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (activeSession == null || cameraFailed) return;
            Frame frame;
            try {
                if (bindTexture) {
                    activeSession.setCameraTextureName(preview.texture);
                    bindTexture = false;
                }
                activeSession.setDisplayGeometry(rotation, width, height);
                frame = activeSession.update();
            } catch (Exception e) {
                cameraFailed = true;
                Log.e(TAG, "Camera update failed", e);
                boolean interruptedScan = archive != null;
                finish(false, R.string.result_stopped);
                runOnUiThread(() -> {
                    tracking = false;
                    screen.setTracking(false);
                    if (!interruptedScan) scanEnded(getString(R.string.error_camera_interrupted));
                });
                return;
            }
            preview.draw(frame);
            Camera camera = frame.getCamera();
            boolean ready = frame.getTimestamp() != 0 && camera.getTrackingState() == TrackingState.TRACKING;
            if (lastTracking == null || lastTracking != ready) {
                lastTracking = ready;
                runOnUiThread(() -> {
                    tracking = ready;
                    if (running) screen.setTracking(ready);
                });
            }
            if (pending) {
                pending = false;
                if (ready) begin(camera);
                else runOnUiThread(() -> scanEnded(getString(R.string.error_tracking_lost)));
            }
            if (archive == null) return;
            if (ready && anchor.getTrackingState() == TrackingState.TRACKING) {
                try {
                    Pose worldToAnchor = anchor.getPose().inverse();
                    Pose cameraToAnchor = worldToAnchor.compose(camera.getPose());
                    float[] up = worldToAnchor.rotateVector(new float[]{0, 1, 0});
                    float[] z = cameraToAnchor.getZAxis();
                    sweep.update(new double[]{-z[0], -z[1], -z[2]}, new double[]{up[0], up[1], up[2]}, frame.getTimestamp());
                    archive.collect(frame, cameraToAnchor, up, sweep.yaw());
                } catch (Exception e) {
                    Log.e(TAG, "Frame export failed", e);
                    finish(false, R.string.error_not_saved);
                    return;
                }
            }
            int frames = archive.frameCount();
            long now = SystemClock.elapsedRealtime();
            if (sweep.complete() && frames >= ScanScreen.MIN_FRAMES) {
                finish(true, 0);
            } else if (now - startedAt >= MAX_CAPTURE_MS) {
                if (sweep.progress() >= ANALYSE_AT_LIMIT) finish(true, 0);
                else finish(false, R.string.result_incomplete);
            } else if (now - lastUiUpdate >= UI_UPDATE_MS) {
                lastUiUpdate = now;
                ScanScreen.Sweep state = new ScanScreen.Sweep((float) sweep.progress(), (float) sweep.position(),
                        sweep.step(), frames, sweep.tooFast(frame.getTimestamp()),
                        sweep.complete() && frames < ScanScreen.MIN_FRAMES);
                runOnUiThread(() -> {
                    if (scanning) screen.showRecording(state);
                });
            }
        }

        private void stop() {
            finish(false, R.string.result_stopped);
        }

        private void resume(Session current) {
            activeSession = current;
            bindTexture = true;
            cameraFailed = false;
            lastTracking = null;
        }

        private void pause() {
            finish(false, R.string.result_stopped);
            activeSession = null;
        }

        private void requestScan(double mm) {
            screwDiameterMm = mm;
            pending = true;
        }

        private void begin(Camera camera) {
            try {
                anchor = activeSession.createAnchor(camera.getPose());
                archive = new ScanArchive(ScanActivity.this, screwDiameterMm, depthEnabled);
                sweep = new SweepTracker();
                startedAt = SystemClock.elapsedRealtime();
                lastUiUpdate = 0;
            } catch (IOException | RuntimeException e) {
                if (anchor != null) anchor.detach();
                anchor = null;
                Log.e(TAG, "Capture could not start", e);
                runOnUiThread(() -> scanEnded(getString(R.string.error_start_failed)));
            }
        }

        /** reason: string shown for an incomplete capture, 0 for a complete one. */
        private void finish(boolean complete, int reason) {
            if (pending) runOnUiThread(() -> scanEnded(null));
            pending = false;
            if (archive == null) return;
            anchor.detach();
            anchor = null;
            ScanArchive saving = archive;
            archive = null;
            int frames = saving.frameCount();
            long durationMs = SystemClock.elapsedRealtime() - startedAt;
            // Posted before the writer callback, so the id below is the current scan's id.
            runOnUiThread(() -> {
                ScanActivity.this.saving(saving, complete, frames);
                int id = scanId;
                saving.finish(complete, result -> runOnUiThread(() -> scanFinished(id, complete, result, durationMs, reason)));
            });
        }
    }
}
