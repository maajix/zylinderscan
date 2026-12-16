package dev.zylinderscan;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import com.google.ar.core.Pose;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ScanArchive {
    static final String DOWNLOAD_PATH = Environment.DIRECTORY_DOWNLOADS + "/ZylinderScan";
    private static final String TAG = "ZylinderScan";
    private static final int MAX_FRAMES = 60;
    private static final double MIN_TURN_DEG = 3;
    private static final long MIN_INTERVAL_NS = 150_000_000L;

    /** measurement is null when no analysis ran; overlay is null when nothing could be drawn. */
    record Result(String name, Uri uri, int frames, int depthFrames,
            CylinderAnalyzer.Measurement measurement, Bitmap overlay) {}

    private final Context context;
    private final double diameterMm;
    private final boolean depthEnabled;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final Semaphore slots = new Semaphore(3);
    private final File temporary;
    private final ZipOutputStream zip;
    // Written on the GL thread, read by writer tasks submitted afterwards.
    private int queued;
    private int quarterTurns;
    private double lastYawDeg;
    // Set from the UI thread when the user cancels; the running analysis itself cannot be interrupted.
    private volatile boolean analysisCancelled;
    // Writer thread only.
    private final List<ScanFrame> analysisFrames = new ArrayList<>();
    private boolean keepFrames = true;
    private int frames;
    private int depthFrames;
    private int imageWidth;
    private int imageHeight;
    private Exception failed;
    private long lastFrameNs;

    /** depthEnabled: raw depth is configured; without it frames carry colour and pose only. */
    ScanArchive(Context context, double diameterMm, boolean depthEnabled) throws IOException {
        this.context = context.getApplicationContext();
        this.diameterMm = diameterMm;
        this.depthEnabled = depthEnabled;
        temporary = File.createTempFile("zylinderscan-", ".zip", context.getCacheDir());
        try {
            zip = new ZipOutputStream(Files.newOutputStream(temporary.toPath()));
        } catch (IOException e) {
            temporary.delete();
            throw e;
        }
    }

    /** Frames handed to the writer so far (GL thread). */
    int frameCount() {
        return queued;
    }

    /**
     * Keeps a tracked frame when the camera turned at least 3 degrees (either way) since the last kept
     * frame and 150 ms have passed; the spacing follows the swing, not the time.
     * gravityUp: ARCore world +Y in anchor coordinates; yawDeg: swing angle from SweepTracker.
     */
    void collect(Frame frame, Pose cameraToAnchor, float[] gravityUp, double yawDeg) throws JSONException {
        long timestamp = frame.getTimestamp();
        if (queued >= MAX_FRAMES || timestamp == 0) return;
        if (queued > 0 && (timestamp - lastFrameNs < MIN_INTERVAL_NS || Math.abs(yawDeg - lastYawDeg) < MIN_TURN_DEG)) return;
        if (!slots.tryAcquire()) return;

        boolean enqueued = false;
        try {
            Depth raw = depthEnabled ? freshDepth(frame) : null;
            // With depth, wait a little for a frame that has a fresh depth image.
            if (depthEnabled && raw == null && lastFrameNs != 0 && timestamp - lastFrameNs < 230_000_000L) return;
            enqueueFrame(frame, cameraToAnchor, gravityUp, raw);
            enqueued = true;
            lastFrameNs = timestamp;
            lastYawDeg = yawDeg;
        } catch (NotYetAvailableException ignored) {
        } finally {
            if (!enqueued) slots.release();
        }
    }

    private void enqueueFrame(Frame frame, Pose cameraToAnchor, float[] gravityUp, Depth raw)
            throws JSONException, NotYetAvailableException {
        try (Image color = frame.acquireCameraImage()) {
            int width = color.getWidth();
            int height = color.getHeight();
            byte[] nv21 = new byte[width * height * 3 / 2];
            Image.Plane[] planes = color.getPlanes();
            copyPlane(planes[0], width, height, 1, nv21, 0, 1);
            copyPlane(planes[2], width / 2, height / 2, 1, nv21, width * height, 2);
            copyPlane(planes[1], width / 2, height / 2, 1, nv21, width * height + 1, 2);

            CameraIntrinsics intrinsics = frame.getCamera().getImageIntrinsics();
            float[] focal = intrinsics.getFocalLength();
            float[] principal = intrinsics.getPrincipalPoint();
            float[] translation = cameraToAnchor.getTranslation();
            float[] quaternion = cameraToAnchor.getRotationQuaternion();
            JSONObject metadata = new JSONObject()
                    .put("frame_timestamp_ns", Long.toString(frame.getTimestamp()))
                    .put("image_timestamp_ns", Long.toString(color.getTimestamp()))
                    .put("width", width).put("height", height)
                    .put("focal_length_px", new JSONArray(focal))
                    .put("principal_point_px", new JSONArray(principal))
                    .put("camera_to_anchor_translation_m", new JSONArray(translation))
                    .put("camera_to_anchor_rotation_xyzw", new JSONArray(quaternion))
                    .put("gravity_up_in_anchor", new JSONArray(gravityUp));

            if (raw != null) {
                float[] depthBasis = {0, 0, 1, 0, 0, 1};
                float[] imageBasis = new float[depthBasis.length];
                frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED,
                        depthBasis, Coordinates2d.IMAGE_PIXELS, imageBasis);
                metadata.put("raw_depth", new JSONObject().put("width", raw.width)
                        .put("height", raw.height).put("image_px_at_depth_basis", new JSONArray(imageBasis)));
            }
            if (queued == 0) quarterTurns = previewQuarterTurns(frame, principal);
            queued++;

            long timestamp = frame.getTimestamp();
            double[] rotation = ScanFrame.rotationFromQuaternion(doubles(quaternion));
            double[] position = doubles(translation);
            double[] up = doubles(gravityUp);
            writer.execute(() -> {
                try {
                    if (failed != null) return;
                    int index = frames;
                    writeFrame(index, width, height, nv21, raw, metadata);
                    if (imageWidth == 0) {
                        imageWidth = width;
                        imageHeight = height;
                    }
                    keepForAnalysis(new FrameSource(index, timestamp, width, height, nv21,
                            focal, principal, rotation, position, up));
                } catch (IOException | RuntimeException e) {
                    failed = e;
                } finally {
                    slots.release();
                }
            });
        }
    }

    private record Depth(int width, int height, byte[] values, byte[] confidence) {}

    private record FrameSource(int index, long timestampNs, int width, int height, byte[] nv21,
            float[] focal, float[] principal, double[] rotation, double[] translation, double[] up) {}

    private void keepForAnalysis(FrameSource s) {
        if (!keepFrames) return;
        try {
            byte[] gray = Arrays.copyOf(s.nv21, s.width * s.height);
            analysisFrames.add(new ScanFrame(s.index, s.timestampNs, s.width, s.height, gray,
                    s.focal[0], s.focal[1], s.principal[0], s.principal[1], s.rotation, s.translation, s.up));
        } catch (OutOfMemoryError e) {
            keepFrames = false;
            Log.w(TAG, "Out of memory, analysis uses " + analysisFrames.size() + " frames");
        } catch (RuntimeException e) {
            Log.w(TAG, "Frame " + s.index + " skipped for analysis", e);
        }
    }

    /** Clockwise quarter turns that bring the camera image into the orientation of the live preview. */
    private static int previewQuarterTurns(Frame frame, float[] principal) {
        float[] image = {principal[0], principal[1], principal[0] + 100, principal[1]};
        float[] view = new float[image.length];
        frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, image, Coordinates2d.VIEW, view);
        float dx = view[2] - view[0];
        float dy = view[3] - view[1];
        if (Math.abs(dx) >= Math.abs(dy)) return dx >= 0 ? 0 : 2;
        return dy > 0 ? 1 : 3;
    }

    private static double[] doubles(float[] values) {
        double[] result = new double[values.length];
        for (int i = 0; i < values.length; i++) result[i] = values[i];
        return result;
    }

    private static Depth freshDepth(Frame frame) {
        try (Image depth = frame.acquireRawDepthImage16Bits()) {
            if (depth.getTimestamp() != frame.getTimestamp()) return null;
            try (Image confidence = frame.acquireRawDepthConfidenceImage()) {
                int width = depth.getWidth();
                int height = depth.getHeight();
                byte[] values = new byte[width * height * 2];
                byte[] weights = new byte[width * height];
                copyPlane(depth.getPlanes()[0], width, height, 2, values, 0, 2);
                copyPlane(confidence.getPlanes()[0], width, height, 1, weights, 0, 1);
                return new Depth(width, height, values, weights);
            }
        } catch (NotYetAvailableException ignored) {
            return null;
        }
    }

    private static void copyPlane(Image.Plane plane, int width, int height,
            int bytesPerPixel, byte[] output, int offset, int outputStride) {
        ScanPixels.copyPlane(plane.getBuffer().duplicate(), plane.getRowStride(), plane.getPixelStride(),
                width, height, bytesPerPixel, output, offset, outputStride);
    }

    private void writeFrame(int index, int width, int height, byte[] nv21, Depth raw, JSONObject metadata)
            throws IOException {
        String base = "frames/" + index + "/";
        zip.putNextEntry(new ZipEntry(base + "color.jpg"));
        YuvImage color = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        if (!color.compressToJpeg(new Rect(0, 0, width, height), 96, zip)) {
            throw new IOException("JPEG encoding failed");
        }
        zip.closeEntry();
        writeEntry(base + "frame.json", metadata.toString().getBytes(StandardCharsets.UTF_8));
        if (raw != null) {
            writeEntry(base + "depth.u16le", raw.values);
            writeEntry(base + "confidence.u8", raw.confidence);
            depthFrames++;
        }
        frames++;
    }

    /** Runs on the writer thread; a complete scan is analysed before the ZIP is closed. */
    void finish(boolean complete, Consumer<Result> finished) {
        writer.execute(() -> {
            Result result = null;
            try {
                CylinderAnalyzer.Measurement measurement = null;
                Bitmap overlay = null;
                try (ZipOutputStream ignored = zip) {
                    if (failed != null) throw failed;
                    if (complete && !analysisCancelled && !analysisFrames.isEmpty()) {
                        measurement = analyze();
                        writeAnalysis(measurement);
                        overlay = overlay(measurement);
                    }
                    analysisFrames.clear();
                    JSONObject scan = new JSONObject().put("version", 2).put("device", Build.MODEL)
                            .put("screw_head_diameter_mm", diameterMm).put("depth_enabled", depthEnabled)
                            .put("image_width", imageWidth == 0 ? JSONObject.NULL : imageWidth)
                            .put("image_height", imageHeight == 0 ? JSONObject.NULL : imageHeight)
                            .put("frames", frames).put("depth_frames", depthFrames).put("complete", complete);
                    writeEntry("scan.json", scan.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (frames > 0) {
                    String name = "ZylinderScan-" + System.currentTimeMillis() + ".zip";
                    result = new Result(name, publish(name), frames, depthFrames, measurement, overlay);
                }
            } catch (Exception e) {
                Log.e(TAG, "Could not save scan", e);
            } finally {
                analysisFrames.clear();
                temporary.delete();
                finished.accept(result);
            }
        });
        writer.shutdown();
    }

    /** Skips the analysis if it has not started yet; the ZIP is still saved. */
    void cancelAnalysis() {
        analysisCancelled = true;
    }

    private CylinderAnalyzer.Measurement analyze() {
        try {
            CylinderAnalyzer.Measurement measurement = CylinderAnalyzer.analyze(analysisFrames, diameterMm);
            if (measurement != null) return measurement;
            return CylinderAnalyzer.Measurement.failed("Auswertung fehlgeschlagen.", "analyzer returned null");
        } catch (RuntimeException | OutOfMemoryError | StackOverflowError e) {
            Log.e(TAG, "Analysis failed", e);
            return CylinderAnalyzer.Measurement.failed("Auswertung fehlgeschlagen.", e.toString());
        }
    }

    private void writeAnalysis(CylinderAnalyzer.Measurement m) throws IOException {
        // The analyzer reports a list position; the archive stores the frames/<n> number.
        int overview = m.overviewFrame();
        if (overview >= 0 && overview < analysisFrames.size()) overview = analysisFrames.get(overview).index;
        JSONObject json;
        try {
            json = new JSONObject().put("ok", m.ok())
                    .put("failure", m.failure() == null ? JSONObject.NULL : m.failure())
                    .put("leftMm", number(m.leftMm())).put("rightMm", number(m.rightMm()))
                    .put("arcoreLeftMm", number(m.arcoreLeftMm())).put("arcoreRightMm", number(m.arcoreRightMm()))
                    .put("scale", number(m.scale())).put("axis", vector(m.axis()))
                    .put("circles", new JSONObject().put("screw", circle(m.screw()))
                            .put("leftFace", circle(m.leftFace())).put("rightFace", circle(m.rightFace())))
                    .put("overviewFrame", overview)
                    .put("diagnostics", m.diagnostics() == null ? JSONObject.NULL : m.diagnostics());
        } catch (JSONException e) {
            Log.e(TAG, "analysis.json could not be built", e);
            return;
        }
        writeEntry("analysis.json", json.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** overviewFrame is a position in the analysed list; it equals frames/<n> unless a frame was skipped. */
    private Bitmap overlay(CylinderAnalyzer.Measurement m) {
        int position = m.overviewFrame();
        if (position < 0 || position >= analysisFrames.size()) return null;
        try {
            return ResultOverlay.render(analysisFrames.get(position), m, quarterTurns);
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.e(TAG, "Overlay failed", e);
            return null;
        }
    }

    /** JSON has no NaN or infinity; such values become null. */
    private static Object number(double value) {
        return Double.isFinite(value) ? value : JSONObject.NULL;
    }

    private static Object vector(double[] values) throws JSONException {
        if (values == null) return JSONObject.NULL;
        JSONArray array = new JSONArray();
        for (double value : values) array.put(number(value));
        return array;
    }

    private static Object circle(CylinderAnalyzer.Circle3 c) throws JSONException {
        if (c == null) return JSONObject.NULL;
        return new JSONObject().put("center", vector(c.center())).put("normal", vector(c.normal()))
                .put("radius", number(c.radius()));
    }

    private void writeEntry(String name, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private Uri publish(String name) throws IOException {
        var resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
        values.put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOAD_PATH);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Could not create download");
        boolean published = false;
        try {
            try (OutputStream out = Objects.requireNonNull(resolver.openOutputStream(uri))) {
                Files.copy(temporary.toPath(), out);
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("Publish failed");
            published = true;
            return uri;
        } finally {
            if (!published) resolver.delete(uri, null, null);
        }
    }
}
