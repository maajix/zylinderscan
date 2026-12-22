package dev.zylinderscan;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.media.Image;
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
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Config;
import com.google.ar.core.Coordinates2d;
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
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.microedition.khronos.egl.EGLConfig;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import javax.microedition.khronos.opengles.GL10;

public final class ScanActivity extends Activity implements ScanScreen.Listener {
    /**
     * Hard limit of one capture; it normally ends earlier, when both sides are done. Time for both at a calm pace
     * (25 deg/s is too fast): left, back over the front, right.
     */
    static final long MAX_CAPTURE_MS = 45_000;
    private static final long UI_UPDATE_MS = 66;
    /** Depth and vertical planes help to place the lock; they run only while aiming, at most this long. */
    private static final long AIM_FEATURES_MS = 20_000;
    private static final double[] WORLD_UP = {0, 1, 0};
    private static final int CAMERA_PERMISSION = 1;
    private static final String TAG = "ZylinderScan";
    /** Sweep share (0..1 of a side) up to which a tap during the recording restarts it. */
    private static final double RETAP_MAX_SIDE = 0.25;
    private static final int MAX_IMAGE_PIXELS = 2_100_000;
    // Lock search tries kept in scan.json (one per frame; 6 s at 30 fps is 180).
    private static final int MAX_TRY_LOG = 240;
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
        // Frame, writer and analysis times go into scan.json in every build: they located a 36 s wait.
        measureFrames = true;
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
        // A 180° turn (landscape to reverse landscape) changes no configuration; only the display reports it.
        getSystemService(DisplayManager.class).registerDisplayListener(displayListener, null);
        rotation = getWindowManager().getDefaultDisplay().getRotation();
        if (demo == null) initializeCamera();
    }

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) {}
        @Override public void onDisplayRemoved(int id) {}
        @Override public void onDisplayChanged(int id) {
            rotation = getWindowManager().getDefaultDisplay().getRotation();
        }
    };

    /** The screen keeps its direction while recording: a sweep tilts the phone, and a turning UI would only confuse. */
    private void holdOrientation(boolean hold) {
        setRequestedOrientation(hold ? ActivityInfo.SCREEN_ORIENTATION_LOCKED : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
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

    /**
     * Portrait only, upright or upside down (manifest: sensorPortrait, orientation changes handled here): the camera
     * frames are the same, only the preview and the overlay turn. The activity, its ARCore session and a running
     * capture stay.
     */
    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        rotation = getWindowManager().getDefaultDisplay().getRotation();
        // Insets move with the bars; the guide card moves between bottom centre and bottom left.
        getWindow().getDecorView().requestApplyInsets();
    }

    @Override protected void onPause() {
        getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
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
        renderer.lockWorker.shutdownNow();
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
        holdOrientation(true);
        screen.showStarting();
        surface.queueEvent(() -> renderer.requestScan(screwMm));
    }

    @Override public void onAimTap(float x, float y) {
        if (demo != null) {
            if (screen.recording()) return;
            demo.aimTap();
            if (screen.canAutoStart()) demo.startScan();
            return;
        }
        if (!running || !tracking) return;
        double mm = screen.screwMm();
        if (scanning) {
            // Ring beside the screw: a new tap early in the sweep drops the recording and starts again from it.
            if (screen.recording()) surface.queueEvent(() -> renderer.retap(x, y, mm));
            return;
        }
        surface.queueEvent(() -> renderer.tap(x, y, mm));
    }

    private void lockChanged(boolean set, boolean measured) {
        anchored = set;
        screen.setAnchored(set);
        // The tap on the screw starts the recording: testers took the shutter for a photo and swung at once. An
        // assumed lock (dashed ring, distance unknown) waits for the shutter so it can still be tapped anew.
        if (set && measured && screen.canAutoStart()) onStartScan(screen.screwMm());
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
        holdOrientation(false);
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
        holdOrientation(false);
        screen.showIdle(message);
    }

    /** Every capture is analysed now, a partial one too: its values are shown as uncertain. */
    private void saving(ScanArchive archive, boolean complete, int frames) {
        pendingSaves++;
        awaited = archive;
        holdOrientation(false);
        screen.showAnalysing(frames);
    }

    private String appVersion;

    /** versionName of the installed app, for scan.json. */
    private String appVersion() {
        if (appVersion == null) {
            try {
                appVersion = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception e) {
                appVersion = "";
            }
        }
        return appVersion;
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

    /** A screw tap: the tap frame (pixels, pose, intrinsics), view and image tap, the head found around it, a world anchor. */
    private record Tap(ScanFrame frame, float viewX, float viewY, double[] imagePx, ScrewFinder.Candidate snap,
            double snapMs, Pose worldPose, Anchor anchor, Session session, long atMs) {}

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
        // The tapped screw re-measured from the recorded frames; moves the yellow dot once the rays agree.
        private LockRefiner lockRefiner;
        private long startedAt;
        private long lastUiUpdate;
        private boolean pending;
        private double screwDiameterMm;
        /** Screw head diameter entered when the screw was tapped: its snapped size gives the lock distance. */
        private double tapScrewMm;
        private boolean cameraFailed;
        // Scan guide: the tapped lock (its own anchor; the recording anchor stays the start pose).
        private Anchor lock;
        private Session lockSession;
        private String lockMethod;
        private long lockWaitMs;
        private int lockTries;
        private int lockDepthImages;
        private boolean lockDistanceKnown;
        private float[] pendingTap;
        // Tapped, no measured point on the tap ray yet (see startLockSearch).
        private ScanGuide.LockSearch search;
        private boolean searchShown;
        private float[] tapPixel;
        private int depthImages;
        // Tap patch triangulation: the patch from the tap frame, searched in later frames on lockWorker.
        private LockTriangulator triangulator;
        private String lockTriState;
        private JSONArray tryLog = new JSONArray();
        private JSONObject lockExtra;
        private byte[] refGray;
        private byte[] lockGray;
        // The screw tap (scan.json screw_tap and tap/ in the ZIP): stored only, the analysis does not use it yet.
        private Tap tap;
        private final AtomicBoolean lockWorkerIdle = new AtomicBoolean(true);
        private final ExecutorService lockWorker = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "lock-search");
            thread.setDaemon(true);
            return thread;
        });
        private final ScanGuide guide = new ScanGuide();
        private ScanScreen.Guide shownGuide = ScanScreen.Guide.TAP;
        private Measure lastMeasure;
        /** The phone is held sideways: hint UPRIGHT, and the recording takes no frames (ScanGuide.sideways). */
        private boolean sideways;
        /** Last sideways state and card turn sent to the screen (ScanScreen.setSideways). */
        private boolean shownSideways;
        private int shownTurn;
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
                finish(false, R.string.result_stopped, "camera_error");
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
                if (ready && archive == null && !pending) startLockSearch(frame, camera, tap[0], tap[1]);
            } else if (search != null && ready) {
                searchLock(frame, camera);
            }
            if (ready) {
                float[] cx = camera.getPose().getXAxis(), cy = camera.getPose().getYAxis();
                sideways = ScanGuide.sideways(ScanGuide.toDouble(cx), ScanGuide.toDouble(cy), WORLD_UP);
                int turn = ScanGuide.readingTurn(ScanGuide.toDouble(camera.getDisplayOrientedPose().getXAxis()), WORLD_UP);
                if (sideways != shownSideways || (sideways && turn != shownTurn)) {
                    shownSideways = sideways;
                    shownTurn = turn;
                    boolean held = sideways;
                    runOnUiThread(() -> screen.setSideways(held, turn));
                }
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
                    ScanScreen.Guide g = guide(measure, false, false, false, 0, now);
                    runOnUiThread(() -> screen.showAim(g));
                }
                return;
            }
            if (pendingRetap != null) {
                float[] r = pendingRetap;
                pendingRetap = null;
                if (ready && restartOnScrew(frame, camera, r[0], r[1])) return;
            }
            if (ready && !sideways && anchor.getTrackingState() == TrackingState.TRACKING) {
                try {
                    Pose worldToAnchor = anchor.getPose().inverse();
                    Pose cameraToAnchor = worldToAnchor.compose(camera.getPose());
                    float[] up = worldToAnchor.rotateVector(new float[]{0, 1, 0});
                    float[] z = cameraToAnchor.getZAxis();
                    sweep.update(new double[]{-z[0], -z[1], -z[2]}, new double[]{up[0], up[1], up[2]}, frame.getTimestamp());
                    frameSaved = archive.collect(frame, cameraToAnchor, up, sweep.yaw());
                } catch (Exception e) {
                    Log.e(TAG, "Frame export failed", e);
                    finish(false, R.string.error_not_saved, "export_error");
                    return;
                }
            }
            int frames = archive.frameCount();
            long now = SystemClock.elapsedRealtime();
            if (sweep.complete() && frames >= ScanScreen.MIN_FRAMES) {
                finish(true, 0, "sweep_complete");
            } else if (now - startedAt >= MAX_CAPTURE_MS) {
                // Analyse what is there when both sides are nearly done; else name the side that is missing.
                boolean leftShort = sweep.left() < SweepTracker.ANALYSE_FRACTION;
                boolean rightShort = sweep.right() < SweepTracker.ANALYSE_FRACTION;
                if (sweep.enough()) finish(true, 0, "time_limit");
                else finish(false, leftShort && rightShort ? R.string.result_missing_both
                        : leftShort ? R.string.result_missing_left : R.string.result_missing_right, "time_limit");
            } else if (now - lastUiUpdate >= UI_UPDATE_MS) {
                lastUiUpdate = now;
                ScanScreen.Sweep state = new ScanScreen.Sweep((float) sweep.progress(), (float) sweep.left(),
                        (float) sweep.right(), (float) sweep.position(), sweep.next(), frames,
                        sweep.tooFast(frame.getTimestamp()), sweep.complete() && frames < ScanScreen.MIN_FRAMES);
                ScanScreen.Guide g = guide(measure, true, state.tooFast(), state.needMoreFrames(), state.next(), now);
                runOnUiThread(() -> {
                    if (scanning) screen.showRecording(state, g);
                });
            }
        }

        /** The shutter during the recording (ScanScreen's StopGuard let it through). */
        private void stop() {
            if (sweep != null && sweep.enough()) finish(true, 0, "shutter");
            else finish(false, R.string.result_stopped, "shutter");
        }

        private void tap(float x, float y, double screwMm) {
            tapScrewMm = screwMm;
            pendingTap = new float[]{x, y};
        }

        // A tap during the recording, handled on the next frame (restartOnScrew).
        private float[] pendingRetap;
        private double retapMm;
        // Yaw zero of the running recording in world coordinates, and the one a restart keeps (begin).
        private float[] zeroWorld;
        private float[] keepZeroWorld;

        private void retap(float x, float y, double screwMm) {
            if (archive == null || sweep == null) return;
            retapMm = screwMm;
            pendingRetap = new float[]{x, y};
        }

        /**
         * A tap during the recording restarts it, but only while neither side has reached RETAP_MAX_SIDE of its
         * sweep and only on a screw head (ScrewFinder.snap around the tap): a thumb on the screen mid-sweep or off
         * the faceplate changes nothing. The capture is dropped (no ZIP, no history), the tap sets the lock anew
         * and the new recording keeps the first tap's view as its yaw zero, since a re-tap comes from the side.
         */
        private boolean restartOnScrew(Frame frame, Camera camera, float x, float y) {
            if (sweep.left() >= RETAP_MAX_SIDE || sweep.right() >= RETAP_MAX_SIDE) return false;
            camera.getViewMatrix(viewMatrix, 0);
            camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 10f);
            double[] inverse = ScanGuide.invert(ScanGuide.multiply(ScanGuide.toDouble(projectionMatrix),
                    ScanGuide.toDouble(viewMatrix)));
            if (inverse == null) return false;
            double[] ray = ScanGuide.ray(inverse, 2 * x - 1, 1 - 2 * y);
            double[] origin = ScanGuide.toDouble(camera.getPose().getTranslation());
            ScrewFinder.Candidate snap = null;
            try {
                // A buffer of its own: refGray is the tap image the running archive still writes.
                ScanFrame ref = lockFrame(frame, camera, null);
                double[] image = ref.project(Geo.add(origin, new double[]{ray[3], ray[4], ray[5]}));
                if (image != null) snap = ScrewFinder.snap(ref, image[0], image[1], ScrewFinder.TAP_WINDOW_PX);
            } catch (NotYetAvailableException | RuntimeException e) {
                Log.w(TAG, "Re-tap frame not usable", e);
            }
            if (snap == null) {
                Log.i(TAG, "Tap during the recording ignored: no screw head under it");
                return false;
            }
            Log.i(TAG, "Recording dropped for a new screw tap");
            float[] zero = zeroWorld;
            anchor.detach();
            anchor = null;
            archive.discard();
            archive = null;
            lockRefiner = null;
            frameTimes = null;
            sweep = null;
            clearLock();
            runOnUiThread(() -> scanEnded(null));
            tapScrewMm = retapMm;
            startLockSearch(frame, camera, x, y);
            keepZeroWorld = zero;
            return true;
        }

        /** Lock position on screen and camera height, distance and pitch relative to it. */
        private Measure measure(Camera camera) {
            camera.getViewMatrix(viewMatrix, 0);
            camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 10f);
            double[] vp = ScanGuide.multiply(ScanGuide.toDouble(projectionMatrix), ScanGuide.toDouble(viewMatrix));
            double[] lockPoint = ScanGuide.toDouble(lock.getPose().getTranslation());
            LockRefiner refiner = lockRefiner;
            if (refiner != null && anchor != null && refiner.moved()) {
                double[] e = refiner.estimate();
                lockPoint = ScanGuide.toDouble(anchor.getPose().transformPoint(new float[]{(float) e[0], (float) e[1], (float) e[2]}));
            }
            Pose pose = camera.getPose();
            double[] position = ScanGuide.toDouble(pose.getTranslation());
            float[] z = pose.getZAxis();
            double[] ndc = ScanGuide.project(vp, lockPoint);
            return new Measure(ndc[2] > 0, ndc[0], ndc[1], ScanGuide.height(position, lockPoint, WORLD_UP),
                    ScanGuide.distance(position, lockPoint),
                    ScanGuide.pitchDeg(new double[]{-z[0], -z[1], -z[2]}, WORLD_UP));
        }

        /** The hint for the pill (with the 0.6 s hold); without a fresh measurement the last one counts. */
        private ScanScreen.Guide guide(Measure measure, boolean recording, boolean tooFast, boolean needMore, int next,
                long now) {
            Measure m = measure != null ? measure : lastMeasure;
            if (m == null) return shownGuide;
            ScanGuide.Hint hint = guide.update(new ScanGuide.Input(true, m.inFront, m.ndcX, m.ndcY, m.height,
                    m.distance, lockDistanceKnown, m.pitchDeg, recording, tooFast, needMore, next, sideways), now);
            shownGuide = new ScanScreen.Guide(hint, (int) Math.round(m.distance * 100),
                    ScanGuide.side(m.inFront, m.ndcX, m.ndcY), guide.heightCm());
            return shownGuide;
        }

        /**
         * The tapped lock, first try in the tap frame. The tap ray stays fixed in the world; without a
         * measured point on it the search goes on each frame (searchLock) for up to LOCK_WAIT_MS.
         */
        private void startLockSearch(Frame frame, Camera camera, float x, float y) {
            camera.getViewMatrix(viewMatrix, 0);
            camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 10f);
            double[] inverse = ScanGuide.invert(ScanGuide.multiply(ScanGuide.toDouble(projectionMatrix),
                    ScanGuide.toDouble(viewMatrix)));
            if (inverse == null) return;
            double[] ray = ScanGuide.ray(inverse, 2 * x - 1, 1 - 2 * y);
            Pose cameraPose = camera.getPose();
            double[] origin = ScanGuide.toDouble(cameraPose.getTranslation());
            double[] direction = {ray[3], ray[4], ray[5]};
            keepZeroWorld = null;
            depthImages = 0;
            tapPixel = new float[]{x * width, y * height};
            tryLog = new JSONArray();
            triangulator = null;
            lockTriState = "no_tap_image";
            clearTap();
            ScanFrame ref = null;
            ScrewFinder.Candidate snapped = null;
            try {
                ref = lockFrame(frame, camera, refGray);
                refGray = ref.gray;
            } catch (NotYetAvailableException | RuntimeException e) {
                Log.w(TAG, "Tap frame image not available", e);
            }
            if (ref != null) {
                // The tap means the screw head under the bolt: the ray goes through the head found around the
                // tap (a finger misses by about 40 image pixels). Without one the raw tap stays; it never blocks.
                double[] image = ref.project(Geo.add(origin, direction));
                long snapStart = SystemClock.elapsedRealtimeNanos();
                ScrewFinder.Candidate snap = null;
                try {
                    if (image != null) snap = ScrewFinder.snap(ref, image[0], image[1], ScrewFinder.TAP_WINDOW_PX);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Screw snap failed", e);
                }
                double snapMs = (SystemClock.elapsedRealtimeNanos() - snapStart) / 1e6;
                if (snap != null) direction = ref.ray(snap.u(), snap.v());
                snapped = snap;
                tap = new Tap(ref, x, y, image, snap, snapMs, cameraPose, tapAnchor(cameraPose), activeSession,
                        SystemClock.elapsedRealtime());
                Log.i(TAG, String.format(java.util.Locale.ROOT, "Screw tap %s in %.1f ms", snap == null ? "not snapped"
                        : String.format(java.util.Locale.ROOT, "snapped to %.1f,%.1f r %.1f px", snap.u(), snap.v(), snap.r()), snapMs));
            }
            search = new ScanGuide.LockSearch(new double[]{origin[0], origin[1], origin[2], direction[0], direction[1],
                    direction[2]}, SystemClock.elapsedRealtime());
            searchShown = false;
            if (snapped != null) {
                // The screw head of known size gives the distance at once: no waiting, height hints right away.
                double cosine = Geo.dot(Geo.unit(direction), ref.forward());
                // ARCore's world y axis points up: the ray's angle to the horizontal foreshortens the head.
                double rise = Geo.unit(direction)[1];
                double distance = ScanGuide.screwDistance(ref.fx, snapped.r(), tapScrewMm, cosine,
                        Math.sqrt(Math.max(0, 1 - rise * rise)));
                if (!Double.isNaN(distance)) {
                    lockTriState = "screw_size";
                    setLock(new ScanGuide.LockSearch.Lock(ScanGuide.along(search.ray, distance), "screw_size", 0, 1, true));
                    return;
                }
            }
            if (ref != null) {
                try {
                    LockTriangulator tri = new LockTriangulator(ref, search.ray, ScanGuide.MIN_ANCHOR_M,
                            ScanGuide.MAX_ANCHOR_M);
                    lockTriState = tri.usable() ? "searched" : "no_texture";
                    if (tri.usable()) triangulator = tri;
                } catch (RuntimeException e) {
                    Log.w(TAG, "Tap patch not usable", e);
                }
            }
            searchLock(frame, camera);
        }

        /**
         * One try on the tap ray. Only the triangulated tap patch (LockTriangulator, on lockWorker) sets a
         * measured lock: ARCore documents its depth as accurate from 0.5 m and imprecise on plain surfaces,
         * and the lock is aimed at from about 0.3 m on an often plain door. Depth hit, depth image, plane,
         * feature point and point cloud are still tried and logged per try (scan.json lock.tries_log) to compare
         * them on real doors. After LOCK_WAIT_MS without agreement the assumed point is set.
         */
        private void searchLock(Frame frame, Camera camera) {
            ScanGuide.LockSearch current = search;
            double[] ray = current.ray;
            // In the tap frame the screen hit test (with depth hits) looks along the tap ray itself.
            boolean tapFrame = tapPixel != null;
            float tapX = tapFrame ? tapPixel[0] : 0, tapY = tapFrame ? tapPixel[1] : 0;
            tapPixel = null;
            List<HitResult> hits = List.of();
            try {
                hits = tapFrame ? frame.hitTest(tapX, tapY)
                        : frame.hitTest(new float[]{(float) ray[0], (float) ray[1], (float) ray[2]}, 0,
                                new float[]{(float) ray[3], (float) ray[4], (float) ray[5]}, 0);
            } catch (RuntimeException e) {
                Log.w(TAG, "Lock hit test failed", e);
            }
            JSONObject entry = new JSONObject();
            try {
                entry.put("ms", SystemClock.elapsedRealtime() - current.startMs);
                putMm(entry, "depth", hitAlong(hits, 0, ray, tapFrame));
                putMm(entry, "depth_image", depthAlong(frame, camera, ray));
                putMm(entry, "plane", hitAlong(hits, 1, ray, tapFrame));
                putMm(entry, "feature_point", hitAlong(hits, 2, ray, tapFrame));
                putMm(entry, "point_cloud", cloudAlong(frame, ray));
            } catch (JSONException | RuntimeException e) {
                Log.w(TAG, "Lock try failed", e);
            }
            triangulate(frame, camera);
            LockTriangulator tri = triangulator;
            double distance = tri == null ? Double.NaN : tri.result();
            try {
                LockTriangulator.Match match = tri == null ? null : tri.last();
                if (match != null) putMm(entry, "match", match.distance());
                else if (tri != null && !tri.reason().isEmpty()) entry.put("no_match", tri.reason());
                putMm(entry, "triangulated", distance);
                if (tryLog.length() < MAX_TRY_LOG) tryLog.put(entry);
            } catch (JSONException e) {
                Log.w(TAG, "Lock try not logged", e);
            }
            ScanGuide.LockSearch.Lock found = current.next(distance, "triangulated", SystemClock.elapsedRealtime());
            if (found != null) {
                setLock(found);
            } else if (!searchShown) {
                searchShown = true;
                // A new tap replaces the old lock; until the new one is measured there is none.
                if (lock != null) clearLock();
                runOnUiThread(() -> screen.setSearching(true));
            }
        }

        /** Hands this frame's CPU image to the triangulator when lockWorker is free (one frame in flight). */
        private void triangulate(Frame frame, Camera camera) {
            LockTriangulator current = triangulator;
            if (current == null || !lockWorkerIdle.compareAndSet(true, false)) return;
            ScanFrame image;
            try {
                image = lockFrame(frame, camera, lockGray);
            } catch (NotYetAvailableException | RuntimeException e) {
                lockWorkerIdle.set(true);
                return;
            }
            lockGray = image.gray;
            lockWorker.execute(() -> {
                try {
                    current.next(image);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Triangulation failed", e);
                } finally {
                    lockWorkerIdle.set(true);
                }
            });
        }

        /** This frame's CPU image (Y plane copied into reuse when it fits) with the camera pose and intrinsics. */
        private ScanFrame lockFrame(Frame frame, Camera camera, byte[] reuse) throws NotYetAvailableException {
            try (Image image = frame.acquireCameraImage()) {
                int w = image.getWidth(), h = image.getHeight();
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buffer = plane.getBuffer();
                int rowStride = plane.getRowStride();
                byte[] gray = reuse != null && reuse.length == w * h ? reuse : new byte[w * h];
                // YUV_420_888: the Y plane has pixel stride 1.
                for (int y = 0; y < h; y++) {
                    buffer.position(y * rowStride);
                    buffer.get(gray, y * w, w);
                }
                CameraIntrinsics intrinsics = camera.getImageIntrinsics();
                float[] focal = intrinsics.getFocalLength();
                float[] principal = intrinsics.getPrincipalPoint();
                Pose pose = camera.getPose();
                return new ScanFrame(0, frame.getTimestamp(), w, h, gray, focal[0], focal[1], principal[0],
                        principal[1], ScanFrame.rotationFromQuaternion(ScanGuide.toDouble(pose.getRotationQuaternion())),
                        ScanGuide.toDouble(pose.getTranslation()), null);
            }
        }

        private double cloudAlong(Frame frame, double[] ray) {
            try (PointCloud cloud = frame.acquirePointCloud()) {
                FloatBuffer buffer = cloud.getPoints();
                int count = buffer.remaining() / 4;
                float[] points = new float[count * 4];
                buffer.get(points);
                return ScanGuide.cloudDepth(points, count, new double[]{ray[0], ray[1], ray[2]},
                        new double[]{ray[3], ray[4], ray[5]});
            }
        }

        /** Triangulation state and the per-try log for scan.json lock. */
        private JSONObject lockDiagnostics() {
            JSONObject o = new JSONObject();
            try {
                LockTriangulator tri = triangulator;
                o.put("triangulation", lockTriState);
                if (tri != null) {
                    o.put("patch_radius_px", tri.radiusPx()).put("tri_frames", tri.frames())
                            .put("tri_matches", tri.matches());
                    LockTriangulator.Match m = tri.last();
                    if (m != null) {
                        o.put("last_match", new JSONObject().put("distance_mm", Math.round(m.distance() * 1000))
                                .put("score", Math.round(m.score() * 1000) / 1000.0)
                                .put("shift_px", Math.round(m.shiftPx() * 10) / 10.0));
                    }
                }
                o.put("tries_log", tryLog);
            } catch (JSONException e) {
                Log.w(TAG, "Lock diagnostics not stored", e);
            }
            return o;
        }

        /**
         * Distance along the tap ray of the first hit of one kind (0 depth, 1 plane, 2 feature point) in range;
         * outside the tap frame only hits on the ray count. NaN without one.
         */
        private double hitAlong(List<HitResult> hits, int kind, double[] ray, boolean tapFrame) {
            for (HitResult hit : hits) {
                Trackable trackable = hit.getTrackable();
                boolean usable = switch (kind) {
                    case 0 -> trackable instanceof DepthPoint;
                    case 1 -> trackable instanceof Plane plane && plane.isPoseInPolygon(hit.getHitPose());
                    default -> trackable instanceof Point;
                };
                if (!usable) continue;
                double d = tapFrame ? hit.getDistance()
                        : ScanGuide.alongRay(ray, ScanGuide.toDouble(hit.getHitPose().getTranslation()));
                if (d >= ScanGuide.MIN_ANCHOR_M && d <= ScanGuide.MAX_ANCHOR_M) return d;
            }
            return Double.NaN;
        }

        /**
         * The first surface on the tap ray in this frame's depth image (16 bit, mm along the optical axis,
         * 0 = none): samples every DEPTH_STEP_M, each compared with the depth at its pixel. NaN without depth.
         */
        private double depthAlong(Frame frame, Camera camera, double[] ray) {
            if (!depthSupported || !aimFeaturesOn) return Double.NaN;
            Image depth;
            try {
                depth = frame.acquireDepthImage16Bits();
            } catch (NotYetAvailableException | RuntimeException e) {
                // Normal for the first frames after depth was switched on.
                return Double.NaN;
            }
            try (Image image = depth) {
                depthImages++;
                camera.getViewMatrix(viewMatrix, 0);
                camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 10f);
                double[] view = ScanGuide.toDouble(viewMatrix);
                double[] vp = ScanGuide.multiply(ScanGuide.toDouble(projectionMatrix), view);
                int n = (int) ((ScanGuide.MAX_ANCHOR_M - ScanGuide.MIN_ANCHOR_M) / ScanGuide.DEPTH_STEP_M) + 1;
                double[] t = new double[n], gap = new double[n], sampleDepth = new double[n];
                float[] ndc = new float[2 * n];
                for (int i = 0; i < n; i++) {
                    t[i] = ScanGuide.MIN_ANCHOR_M + i * ScanGuide.DEPTH_STEP_M;
                    double[] p = ScanGuide.along(ray, t[i]);
                    double[] c = ScanGuide.project(vp, p);
                    // View space looks along -z: the depth along the optical axis is -z.
                    sampleDepth[i] = c[2] > 0 ? -(view[2] * p[0] + view[6] * p[1] + view[10] * p[2] + view[14]) : -1;
                    ndc[2 * i] = (float) c[0];
                    ndc[2 * i + 1] = (float) c[1];
                }
                float[] uv = new float[2 * n];
                frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, ndc,
                        Coordinates2d.TEXTURE_NORMALIZED, uv);
                int w = image.getWidth(), h = image.getHeight();
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buffer = plane.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
                int rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
                for (int i = 0; i < n; i++) {
                    gap[i] = Double.NaN;
                    float u = uv[2 * i], v = uv[2 * i + 1];
                    if (sampleDepth[i] <= 0 || !(u >= 0 && u < 1 && v >= 0 && v < 1)) continue;
                    int mm = buffer.getShort((int) (v * h) * rowStride + (int) (u * w) * pixelStride) & 0xFFFF;
                    if (mm > 0) gap[i] = mm / 1000.0 - sampleDepth[i];
                }
                return ScanGuide.surfaceAlong(t, gap, n);
            } catch (RuntimeException e) {
                // A broken depth read must not cost the plane, feature point and cloud tries of this frame.
                Log.w(TAG, "Depth image not read", e);
                return Double.NaN;
            }
        }

        private void setLock(ScanGuide.LockSearch.Lock found) {
            search = null;
            searchShown = false;
            double[] point = found.point();
            try {
                Anchor next = activeSession.createAnchor(Pose.makeTranslation((float) point[0], (float) point[1],
                        (float) point[2]));
                if (lock != null) lock.detach();
                lock = next;
                lockSession = activeSession;
            } catch (RuntimeException e) {
                Log.e(TAG, "Lock anchor failed", e);
                runOnUiThread(() -> screen.setSearching(false));
                return;
            }
            lockMethod = found.method();
            lockWaitMs = found.waitMs();
            lockTries = found.tries();
            lockDepthImages = depthImages;
            lockExtra = lockDiagnostics();
            triangulator = null;
            lockDistanceKnown = found.measured();
            lastMeasure = null;
            guide.reset();
            shownGuide = ScanScreen.Guide.TAP;
            // Depth is only for placing the lock: off as soon as it is set.
            if (aimFeaturesOn) configureAimFeatures(false);
            Log.i(TAG, "Lock set by " + found.method() + " after " + found.waitMs() + " ms, " + found.tries()
                    + " tries, " + depthImages + " depth images");
            boolean measured = found.measured();
            runOnUiThread(() -> lockChanged(true, measured));
        }

        /** Ends a search without a lock (pause, other screen, recording). */
        private void cancelSearch() {
            if (search == null) return;
            search = null;
            tapPixel = null;
            triangulator = null;
            if (searchShown) runOnUiThread(() -> screen.setSearching(false));
            searchShown = false;
        }

        /** An anchor at the tap camera: ARCore keeps it on the world as tracking improves (null if it fails). */
        private Anchor tapAnchor(Pose cameraPose) {
            try {
                return activeSession.createAnchor(cameraPose);
            } catch (RuntimeException e) {
                Log.w(TAG, "Tap anchor failed", e);
                return null;
            }
        }

        private void clearTap() {
            if (tap != null && tap.anchor() != null) tap.anchor().detach();
            tap = null;
        }

        /**
         * Hands the tap frame to the archive (begin, recording anchor just created). Its pose goes in twice: through the
         * tap anchor (camera_to_anchor_*, follows ARCore's corrections) and from the raw world pose at the tap
         * (raw_camera_to_anchor_*). Their difference and the screw in the recorded frames show how far the tap moves.
         */
        private void storeTap() {
            Tap t = tap;
            if (t == null) return;
            try {
                Pose worldToAnchor = anchor.getPose().inverse();
                Pose raw = worldToAnchor.compose(t.worldPose());
                boolean anchored = t.anchor() != null && t.anchor().getTrackingState() == TrackingState.TRACKING;
                Pose pose = anchored ? worldToAnchor.compose(t.anchor().getPose()) : raw;
                float[] up = worldToAnchor.rotateVector(new float[]{0, 1, 0});
                ScanFrame f = t.frame();
                JSONObject meta = new JSONObject()
                        .put("frame_timestamp_ns", Long.toString(f.timestampNs))
                        .put("width", f.width).put("height", f.height)
                        .put("focal_length_px", new JSONArray(new double[]{f.fx, f.fy}))
                        .put("principal_point_px", new JSONArray(new double[]{f.cx, f.cy}))
                        .put("camera_to_anchor_translation_m", new JSONArray(pose.getTranslation()))
                        .put("camera_to_anchor_rotation_xyzw", new JSONArray(pose.getRotationQuaternion()))
                        .put("gravity_up_in_anchor", new JSONArray(up));
                JSONObject info = new JSONObject()
                        .put("frame", "tap/")
                        .put("view_tap", new JSONArray(new float[]{t.viewX(), t.viewY()}))
                        .put("image_tap_px", t.imagePx() == null ? JSONObject.NULL
                                : new JSONArray(new double[]{t.imagePx()[0], t.imagePx()[1]}))
                        .put("snap", t.snap() == null ? JSONObject.NULL : new JSONObject().put("u", t.snap().u())
                                .put("v", t.snap().v()).put("r_px", t.snap().r()).put("coverage", t.snap().coverage()))
                        .put("snap_window_px", ScrewFinder.TAP_WINDOW_PX)
                        .put("snap_ms", t.snapMs())
                        .put("pose", anchored ? "tap_anchor" : "raw")
                        .put("raw_camera_to_anchor_translation_m", new JSONArray(raw.getTranslation()))
                        .put("raw_camera_to_anchor_rotation_xyzw", new JSONArray(raw.getRotationQuaternion()))
                        .put("ms_before_start", SystemClock.elapsedRealtime() - t.atMs());
                archive.setScrewTap(info, meta, f.gray, f.width, f.height);
                // The archive owns the pixels now; the next tap copies into a new buffer.
                refGray = null;
            } catch (JSONException | RuntimeException e) {
                Log.w(TAG, "Screw tap not stored", e);
            } finally {
                clearTap();
            }
        }

        private void clearLock() {
            if (lock != null) lock.detach();
            lock = null;
            lockSession = null;
            lastMeasure = null;
            guide.reset();
            shownGuide = ScanScreen.Guide.TAP;
            runOnUiThread(() -> lockChanged(false, false));
        }

        /**
         * Depth and vertical planes only while the camera screen waits for the lock tap, for at most
         * AIM_FEATURES_MS per visit (heat), and always while a tap searches its lock; off on the result,
         * during the analysis and the recording. Leaving the camera screen ends a search.
         */
        private void updateAimFeatures() {
            boolean camera = screen.showsCamera() && archive == null && !pending;
            if (!camera) cancelSearch();
            boolean aiming = camera && lock == null && (search != null || screen.aiming());
            long now = SystemClock.elapsedRealtime();
            if (!aiming) aimSince = 0;
            else if (aimSince == 0) aimSince = now;
            boolean want = aiming && (search != null || now - aimSince < AIM_FEATURES_MS);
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
            // A lock or a tap ray from another session is dead.
            cancelSearch();
            // Like the lock: a tap from another session is dead (its anchor with it), one from this session stays.
            if (tap != null && tap.session() != current) tap = null;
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
            finish(false, R.string.result_stopped, "paused");
            cancelSearch();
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
                archive.setLock(lockInAnchor, lockMethod, lockWaitMs, lockTries, lockDepthImages, lockExtra);
                lockRefiner = new LockRefiner(new double[]{lockInAnchor[0], lockInAnchor[1], lockInAnchor[2]}, true);
                archive.setLockRefiner(lockRefiner);
                // Yaw zero: the view at the screw tap (from the front); rotation only, its position drifts.
                double[] tapForward = null;
                Tap t = tap;
                float[] keep = keepZeroWorld;
                keepZeroWorld = null;
                if (keep != null) {
                    float[] k = anchor.getPose().inverse().rotateVector(keep);
                    tapForward = new double[]{k[0], k[1], k[2]};
                } else if (t != null) {
                    Pose worldToAnchor = anchor.getPose().inverse();
                    boolean anchored = t.anchor() != null && t.anchor().getTrackingState() == TrackingState.TRACKING;
                    Pose tapPose = worldToAnchor.compose(anchored ? t.anchor().getPose() : t.worldPose());
                    float[] z = tapPose.getZAxis();
                    tapForward = new double[]{-z[0], -z[1], -z[2]};
                }
                float[] upInAnchor = anchor.getPose().inverse().rotateVector(new float[]{0, 1, 0});
                zeroWorld = tapForward == null ? null : anchor.getPose().rotateVector(new float[]{
                        (float) tapForward[0], (float) tapForward[1], (float) tapForward[2]});
                storeTap();
                frameTimes = measureFrames ? new FrameTimes() : null;
                sweep = new SweepTracker(tapForward, new double[]{upInAnchor[0], upInAnchor[1], upInAnchor[2]});
                startedAt = SystemClock.elapsedRealtime();
                lastUiUpdate = 0;
            } catch (IOException | RuntimeException e) {
                if (anchor != null) anchor.detach();
                anchor = null;
                Log.e(TAG, "Capture could not start", e);
                runOnUiThread(() -> scanEnded(getString(R.string.error_start_failed)));
            }
        }

        /**
         * reason: string shown for an incomplete capture, 0 for a complete one. stop: why the recording ended, for
         * scan.json (sweep_complete, time_limit, shutter, paused, camera_error, export_error).
         */
        private void finish(boolean complete, int reason, String stop) {
            if (pending) runOnUiThread(() -> scanEnded(null));
            pending = false;
            if (archive == null) return;
            anchor.detach();
            anchor = null;
            // The next scan starts with a new tap on its lock.
            clearLock();
            ScanArchive saving = archive;
            archive = null;
            lockRefiner = null;
            if (frameTimes != null && frameTimes.count() > 0) {
                Log.i(TAG, frameTimes.summary());
                saving.setFrameTimes(frameTimesJson(frameTimes));
            }
            frameTimes = null;
            int frames = saving.frameCount();
            long durationMs = SystemClock.elapsedRealtime() - startedAt;
            saving.setCapture(stop, durationMs, sweep == null ? Double.NaN : sweep.leftDeg(),
                    sweep == null ? Double.NaN : sweep.rightDeg(), appVersion());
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

    /** Puts a distance in whole millimetres; leaves the key out for NaN (no value). */
    private static void putMm(JSONObject o, String key, double metres) throws JSONException {
        if (Double.isFinite(metres)) o.put(key, Math.round(metres * 1000));
    }
}
