package dev.zylinderscan;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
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
import com.google.ar.core.CameraConfig;
import com.google.ar.core.CameraConfigFilter;
import com.google.ar.core.Config;
import com.google.ar.core.DepthPoint;
import com.google.ar.core.Frame;
import com.google.ar.core.HitResult;
import com.google.ar.core.Plane;
import com.google.ar.core.Point;
import com.google.ar.core.PointCloud;
import com.google.ar.core.Pose;
import com.google.ar.core.Session;
import com.google.ar.core.Trackable;
import com.google.ar.core.TrackingState;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import javax.microedition.khronos.egl.EGLConfig;
import org.json.JSONException;
import org.json.JSONObject;
import javax.microedition.khronos.opengles.GL10;

public final class ScanActivity extends Activity implements ScanScreen.Listener {
    /** Hard limit of one capture; it normally ends earlier, when the swing is complete. */
    static final long MAX_CAPTURE_MS = 15_000;
    /** At the time limit a swing of at least this share is still analysed. */
    private static final double ANALYSE_AT_LIMIT = 0.85;
    private static final long UI_UPDATE_MS = 66;
    /** Depth and vertical planes help to place the lock; they run only while aiming, at most this long. */
    private static final long AIM_FEATURES_MS = 20_000;
    private static final double[] WORLD_UP = {0, 1, 0};
    private static final int CAMERA_PERMISSION = 1;
    private static final String TAG = "ZylinderScan";
    private static final int MAX_IMAGE_PIXELS = 2_100_000;
    private static final int MIN_IMAGE_LONG_SIDE = 1280;
    private static final int MIN_IMAGE_SHORT_SIDE = 720;

    private final Renderer renderer = new Renderer();
    private GLSurfaceView surface;
    private ScanScreen screen;
    private ScanHistory history;
    private DemoScan demo;
    private Session session;
    // Debug builds log GL-thread frame times of each recording (logcat and scan.json).
    private boolean measureFrames;
    private boolean running;
    private boolean installRequested;
    private boolean permissionRequested;
    private boolean scanning;
    // UI thread: the lock is set, so a recording can start.
    private boolean anchored;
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
        measureFrames = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        history = new ScanHistory(this);
        if (DemoScan.requested(this)) {
            demo = new DemoScan(this, screen);
            screen.setHistoryStore(demo.store());
            demo.show(getIntent().getStringExtra(DemoScan.EXTRA_STATE));
        } else {
            screen.setHistoryStore(history);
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
                selectImageSize(session);
                Config config = session.getConfig();
                // Depth costs CPU on every frame and the measurement does not use it.
                config.setDepthMode(Config.DepthMode.DISABLED);
                config.setFocusMode(Config.FocusMode.AUTO);
                config.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED);
                session.configure(config);
            }
            rotation = getWindowManager().getDefaultDisplay().getRotation();
            session.resume();
            // Back from the share sheet or another app: the result or the history stays open.
            if (!scanning && screen.showsCamera()) screen.showIdle(null);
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

    /**
     * Largest CPU image up to 2.1 MP at 30 fps without a depth sensor; warns below 1280x720.
     * 60 fps configs would double ARCore's per-frame work without helping the scan.
     */
    private void selectImageSize(Session session) {
        CameraConfigFilter filter = new CameraConfigFilter(session)
                .setTargetFps(EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30))
                .setDepthSensorUsage(EnumSet.of(CameraConfig.DepthSensorUsage.DO_NOT_USE));
        List<CameraConfig> configs = session.getSupportedCameraConfigs(filter);
        if (configs.isEmpty()) configs = session.getSupportedCameraConfigs(new CameraConfigFilter(session));
        configs.stream()
                .filter(config -> pixels(config.getImageSize()) <= MAX_IMAGE_PIXELS)
                .max(Comparator.comparingInt(config -> pixels(config.getImageSize())))
                .ifPresent(session::setCameraConfig);
        CameraConfig chosen = session.getCameraConfig();
        Size size = chosen.getImageSize();
        int longSide = Math.max(size.getWidth(), size.getHeight());
        int shortSide = Math.min(size.getWidth(), size.getHeight());
        boolean tooSmall = longSide < MIN_IMAGE_LONG_SIDE || shortSide < MIN_IMAGE_SHORT_SIDE;
        Log.i(TAG, "CPU image " + size.getWidth() + "x" + size.getHeight() + ", texture " + chosen.getTextureSize()
                + ", fps " + chosen.getFpsRange());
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

    @Override protected void onStop() {
        screen.onStop();
        super.onStop();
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
        if (!running || !tracking || scanning || !anchored) return;
        if (pendingSaves > 0) {
            // Two analyses at once could exhaust the heap.
            screen.showIdle(getString(R.string.error_busy));
            return;
        }
        scanning = true;
        screen.showStarting();
        surface.queueEvent(() -> renderer.requestScan(screwMm));
    }

    @Override public void onAimTap(float x, float y) {
        if (demo != null) {
            demo.aimTap();
            return;
        }
        if (!running || !tracking || scanning) return;
        surface.queueEvent(() -> renderer.tap(x, y));
    }

    private void lockChanged(boolean set) {
        anchored = set;
        screen.setAnchored(set);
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

    private void scanFinished(int id, ScanArchive.Result result) {
        pendingSaves--;
        if (isDestroyed() || id != scanId) return;
        awaited = null;
        scanning = false;
        if (result == null) screen.showIdle(getString(R.string.error_not_saved));
        else screen.showEntry(result.entry(), result.overlay(), false);
    }

    private static JSONObject frameTimesJson(FrameTimes times) {
        String[] names = {"interval", "update", "gl_work", "saved_frame_work"};
        double[][] p = times.percentiles();
        JSONObject json = new JSONObject();
        try {
            json.put("frames", times.count());
            for (int i = 0; i < names.length; i++) {
                json.put(names[i], new JSONObject()
                        .put("p50", Double.isNaN(p[i][0]) ? JSONObject.NULL : p[i][0])
                        .put("p95", Double.isNaN(p[i][1]) ? JSONObject.NULL : p[i][1]));
            }
        } catch (JSONException e) {
            Log.w(TAG, "Frame times not stored", e);
        }
        return json;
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
        // Scan guide: the tapped lock (its own anchor; the recording anchor stays the start pose).
        private Anchor lock;
        private Session lockSession;
        private String lockMethod;
        private boolean lockDistanceKnown;
        private float[] pendingTap;
        private final ScanGuide guide = new ScanGuide();
        private ScanScreen.Guide shownGuide = ScanScreen.Guide.TAP;
        private Measure lastMeasure;
        private long lastAimUpdate;
        private boolean aimFeaturesOn;
        private long aimSince;
        private boolean depthSupported;
        private final float[] viewMatrix = new float[16];
        private final float[] projectionMatrix = new float[16];

        @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            preview = new CameraPreview();
            bindTexture = true;
        }

        @Override public void onSurfaceChanged(GL10 gl, int w, int h) {
            width = w;
            height = h;
            GLES20.glViewport(0, 0, w, h);
        }

        private FrameTimes frameTimes;
        private long updateNs;
        private boolean frameSaved;

        @Override public void onDrawFrame(GL10 gl) {
            long start = System.nanoTime();
            updateNs = 0;
            frameSaved = false;
            boolean recording = archive != null;
            drawFrame();
            // Only frames of a running recording; the frame that ends it is not counted.
            if (recording && archive != null && frameTimes != null) {
                frameTimes.add(start, updateNs, System.nanoTime(), frameSaved);
            }
        }

        private void drawFrame() {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (activeSession == null || cameraFailed) return;
            Frame frame;
            try {
                if (bindTexture) {
                    activeSession.setCameraTextureName(preview.texture);
                    bindTexture = false;
                }
                activeSession.setDisplayGeometry(rotation, width, height);
                long updateStart = System.nanoTime();
                frame = activeSession.update();
                updateNs = System.nanoTime() - updateStart;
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
            if (lock != null && lock.getTrackingState() == TrackingState.STOPPED) clearLock();
            updateAimFeatures();
            if (pendingTap != null) {
                float[] tap = pendingTap;
                pendingTap = null;
                if (ready && archive == null && !pending) placeLock(frame, camera, tap[0], tap[1]);
            }
            Measure measure = ready && lock != null && lock.getTrackingState() == TrackingState.TRACKING
                    ? measure(camera) : null;
            if (measure != null) {
                lastMeasure = measure;
                screen.aim().show(new AimView.State(true, measure.inFront, (float) measure.ndcX, (float) measure.ndcY,
                        lockDistanceKnown ? (float) (ScanGuide.TARGET_DISTANCE_M / measure.distance) : Float.NaN,
                        shownGuide.hint()));
            }
            if (pending) {
                pending = false;
                if (ready && lock != null) begin(camera);
                else runOnUiThread(() -> scanEnded(getString(R.string.error_tracking_lost)));
            }
            if (archive == null) {
                long now = SystemClock.elapsedRealtime();
                if (lock != null && now - lastAimUpdate >= UI_UPDATE_MS) {
                    lastAimUpdate = now;
                    ScanScreen.Guide g = guide(measure, false, false, false, now);
                    runOnUiThread(() -> screen.showAim(g));
                }
                return;
            }
            if (ready && anchor.getTrackingState() == TrackingState.TRACKING) {
                try {
                    Pose worldToAnchor = anchor.getPose().inverse();
                    Pose cameraToAnchor = worldToAnchor.compose(camera.getPose());
                    float[] up = worldToAnchor.rotateVector(new float[]{0, 1, 0});
                    float[] z = cameraToAnchor.getZAxis();
                    sweep.update(new double[]{-z[0], -z[1], -z[2]}, new double[]{up[0], up[1], up[2]}, frame.getTimestamp());
                    frameSaved = archive.collect(frame, cameraToAnchor, up, sweep.yaw());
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
                ScanScreen.Guide g = guide(measure, true, state.tooFast(), state.needMoreFrames(), now);
                runOnUiThread(() -> {
                    if (scanning) screen.showRecording(state, g);
                });
            }
        }

        private void stop() {
            finish(false, R.string.result_stopped);
        }

        private void tap(float x, float y) {
            pendingTap = new float[]{x, y};
        }

        /** Lock position on screen and camera height, distance and pitch relative to it. */
        private Measure measure(Camera camera) {
            camera.getViewMatrix(viewMatrix, 0);
            camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 10f);
            double[] vp = ScanGuide.multiply(ScanGuide.toDouble(projectionMatrix), ScanGuide.toDouble(viewMatrix));
            double[] lockPoint = ScanGuide.toDouble(lock.getPose().getTranslation());
            Pose pose = camera.getPose();
            double[] position = ScanGuide.toDouble(pose.getTranslation());
            float[] z = pose.getZAxis();
            double[] ndc = ScanGuide.project(vp, lockPoint);
            return new Measure(ndc[2] > 0, ndc[0], ndc[1], ScanGuide.height(position, lockPoint, WORLD_UP),
                    ScanGuide.distance(position, lockPoint),
                    ScanGuide.pitchDeg(new double[]{-z[0], -z[1], -z[2]}, WORLD_UP));
        }

        /** The hint for the pill (with the 0.6 s hold); without a fresh measurement the last one counts. */
        private ScanScreen.Guide guide(Measure measure, boolean recording, boolean tooFast, boolean needMore, long now) {
            Measure m = measure != null ? measure : lastMeasure;
            if (m == null) return shownGuide;
            ScanGuide.Hint hint = guide.update(new ScanGuide.Input(true, m.inFront, m.ndcX, m.ndcY, m.height,
                    m.distance, lockDistanceKnown, m.pitchDeg, recording, tooFast, needMore), now);
            shownGuide = new ScanScreen.Guide(hint, (int) Math.round(m.distance * 100),
                    ScanGuide.side(m.inFront, m.ndcX, m.ndcY));
            return shownGuide;
        }

        /**
         * The tapped lock: a depth hit (only while aiming), else a feature point or plane hit, else the
         * median point cloud depth near the tap ray, else an assumed 30 cm along the ray (no distance hint).
         */
        private void placeLock(Frame frame, Camera camera, float x, float y) {
            camera.getViewMatrix(viewMatrix, 0);
            camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 10f);
            double[] inverse = ScanGuide.invert(ScanGuide.multiply(ScanGuide.toDouble(projectionMatrix),
                    ScanGuide.toDouble(viewMatrix)));
            if (inverse == null) return;
            double[] ray = ScanGuide.ray(inverse, 2 * x - 1, 1 - 2 * y);
            double[] direction = {ray[3], ray[4], ray[5]};
            double[] origin = ScanGuide.toDouble(camera.getPose().getTranslation());
            double[] point = null;
            String method = null;
            List<HitResult> hits = frame.hitTest(x * width, y * height);
            for (int pass = 0; pass < 2 && point == null; pass++) {
                for (HitResult hit : hits) {
                    Trackable trackable = hit.getTrackable();
                    boolean usable = pass == 0 ? trackable instanceof DepthPoint
                            : trackable instanceof Point
                                    || trackable instanceof Plane plane && plane.isPoseInPolygon(hit.getHitPose());
                    if (!usable || hit.getDistance() < ScanGuide.MIN_ANCHOR_M || hit.getDistance() > ScanGuide.MAX_ANCHOR_M) {
                        continue;
                    }
                    point = ScanGuide.toDouble(hit.getHitPose().getTranslation());
                    method = pass == 0 ? "depth" : trackable instanceof Plane ? "plane" : "feature_point";
                    break;
                }
            }
            if (point == null) {
                try (PointCloud cloud = frame.acquirePointCloud()) {
                    FloatBuffer buffer = cloud.getPoints();
                    int count = buffer.remaining() / 4;
                    float[] points = new float[count * 4];
                    buffer.get(points);
                    double depth = ScanGuide.cloudDepth(points, count, origin, direction);
                    if (!Double.isNaN(depth)) {
                        point = ScanGuide.along(new double[]{origin[0], origin[1], origin[2],
                                direction[0], direction[1], direction[2]}, depth);
                        method = "point_cloud";
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "Point cloud not available", e);
                }
            }
            if (point == null) {
                point = ScanGuide.along(new double[]{origin[0], origin[1], origin[2],
                        direction[0], direction[1], direction[2]}, ScanGuide.ASSUMED_DISTANCE_M);
                method = "assumed";
            }
            try {
                Anchor next = activeSession.createAnchor(Pose.makeTranslation((float) point[0], (float) point[1],
                        (float) point[2]));
                if (lock != null) lock.detach();
                lock = next;
                lockSession = activeSession;
            } catch (RuntimeException e) {
                Log.e(TAG, "Lock anchor failed", e);
                return;
            }
            lockMethod = method;
            lockDistanceKnown = !"assumed".equals(method);
            lastMeasure = null;
            guide.reset();
            shownGuide = ScanScreen.Guide.TAP;
            // Depth is only for placing the lock: off as soon as it is set.
            if (aimFeaturesOn) configureAimFeatures(false);
            Log.i(TAG, "Lock set by " + method + " at " + Math.round(ScanGuide.distance(origin, point) * 100) + " cm");
            runOnUiThread(() -> lockChanged(true));
        }

        private void clearLock() {
            if (lock != null) lock.detach();
            lock = null;
            lockSession = null;
            lastMeasure = null;
            guide.reset();
            shownGuide = ScanScreen.Guide.TAP;
            runOnUiThread(() -> lockChanged(false));
        }

        /**
         * Depth and vertical planes only while the camera screen waits for the lock tap, for at most
         * AIM_FEATURES_MS per visit (heat); off on the result, during the analysis and the recording.
         */
        private void updateAimFeatures() {
            boolean aiming = screen.aiming() && lock == null && archive == null && !pending;
            long now = SystemClock.elapsedRealtime();
            if (!aiming) aimSince = 0;
            else if (aimSince == 0) aimSince = now;
            boolean want = aiming && now - aimSince < AIM_FEATURES_MS;
            if (want != aimFeaturesOn) configureAimFeatures(want);
        }

        private void configureAimFeatures(boolean on) {
            aimFeaturesOn = on;
            try {
                Config config = activeSession.getConfig();
                config.setDepthMode(on && depthSupported ? Config.DepthMode.AUTOMATIC : Config.DepthMode.DISABLED);
                config.setPlaneFindingMode(on ? Config.PlaneFindingMode.VERTICAL : Config.PlaneFindingMode.DISABLED);
                activeSession.configure(config);
            } catch (RuntimeException e) {
                Log.w(TAG, "Aim features not changed", e);
            }
        }

        private void resume(Session current) {
            activeSession = current;
            bindTexture = true;
            cameraFailed = false;
            lastTracking = null;
            aimSince = 0;
            // A lock from another session is dead.
            if (lock != null && lockSession != current) {
                lock = null;
                clearLock();
            }
            depthSupported = current.isDepthModeSupported(Config.DepthMode.AUTOMATIC);
            Config config = current.getConfig();
            aimFeaturesOn = config.getDepthMode() != Config.DepthMode.DISABLED
                    || config.getPlaneFindingMode() != Config.PlaneFindingMode.DISABLED;
        }

        private void pause() {
            finish(false, R.string.result_stopped);
            if (aimFeaturesOn) configureAimFeatures(false);
            activeSession = null;
        }

        private void requestScan(double mm) {
            screwDiameterMm = mm;
            pending = true;
        }

        private void begin(Camera camera) {
            try {
                // Strictly without depth during the recording.
                if (aimFeaturesOn) configureAimFeatures(false);
                anchor = activeSession.createAnchor(camera.getPose());
                archive = new ScanArchive(history, screwDiameterMm);
                float[] lockInAnchor = anchor.getPose().inverse().transformPoint(lock.getPose().getTranslation());
                archive.setLock(lockInAnchor, lockMethod);
                frameTimes = measureFrames ? new FrameTimes() : null;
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
            // The next scan starts with a new tap on its lock.
            clearLock();
            ScanArchive saving = archive;
            archive = null;
            if (frameTimes != null && frameTimes.count() > 0) {
                Log.i(TAG, frameTimes.summary());
                saving.setFrameTimes(frameTimesJson(frameTimes));
            }
            frameTimes = null;
            int frames = saving.frameCount();
            long durationMs = SystemClock.elapsedRealtime() - startedAt;
            // Posted before the writer callback, so the id below is the current scan's id.
            runOnUiThread(() -> {
                ScanActivity.this.saving(saving, complete, frames);
                int id = scanId;
                saving.finish(complete, durationMs, reason == 0 ? null : getString(reason),
                        result -> runOnUiThread(() -> scanFinished(id, result)));
            });
        }

        /** Camera against the lock: screen position (ndc, inFront), height along gravity, distance, pitch. */
        private record Measure(boolean inFront, double ndcX, double ndcY, double height, double distance,
                double pitchDeg) {}
    }
}
