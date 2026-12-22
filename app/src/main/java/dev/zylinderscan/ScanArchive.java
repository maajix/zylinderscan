package dev.zylinderscan;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.Image;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import com.google.ar.core.CameraIntrinsics;
import com.google.ar.core.Coordinates2d;
import com.google.ar.core.Frame;
import com.google.ar.core.ImageMetadata;
import com.google.ar.core.Pose;
import com.google.ar.core.exceptions.MetadataNotFoundException;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ScanArchive {
    private static final String TAG = "ZylinderScan";
    private static final int THUMB_SIDE = 192;

    /**
     * The history entry; its id is null when the scan was measured but could not be saved. overlay is null when no
     * analysis ran or nothing could be drawn.
     */
    record Result(ScanHistory.Entry entry, Bitmap overlay) {}

    private final ScanHistory history;
    private final double diameterMm;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    // Bounded hand-off to the writer: a frame is only taken when one of these buffers is free.
    private final ArrayBlockingQueue<RawImage> free = new ArrayBlockingQueue<>(3);
    private final File temporary;
    private final ZipOutputStream zip;
    // Written on the GL thread, read by writer tasks submitted afterwards.
    private int queued;
    private int quarterTurns;
    private final FrameBudget budget = new FrameBudget();
    private volatile JSONObject frameTimes;
    // How the recording ended (scan.json "capture") and the app version; set on the GL thread before finish.
    private volatile JSONObject capture;
    private volatile String appVersion;
    private volatile JSONObject lock;
    // Re-measures the tapped screw from the saved frames (guidance only); null when there is no tap point.
    private volatile LockRefiner lockRefiner;
    // The screw tap (set before the first frame, written at the end): scan.json screw_tap, tap/frame.json, tap/gray.png.
    private volatile JSONObject screwTap;
    private volatile JSONObject tapMeta;
    private volatile byte[] tapGray;
    private volatile int tapWidth;
    private volatile int tapHeight;
    // Debug timing: frames the GL thread had to defer because the writer was busy, and writer-side ms.
    private volatile int busySkips;
    private final float[] writerMs = new float[FrameBudget.MAX_FRAMES];
    private final float[] pngMs = new float[FrameBudget.MAX_FRAMES];
    // Set by the gray.png thread, read by the writer thread after join().
    private int grayFrames;
    private double grayTotalMs;
    // Set from the UI thread when the user cancels; the running analysis itself cannot be interrupted.
    private volatile boolean analysisCancelled;
    // Writer thread: wall time of the analysis, -1 when it did not run (analysis.json and scan.json analysis_ms).
    private long analysisMs = -1;
    // Writer thread only.
    private final List<ScanFrame> analysisFrames = new ArrayList<>();
    /** analysisFrames with the poses the analysis used (refined when PoseRefiner applied), same order; null before. */
    private volatile List<ScanFrame> posedFrames;
    private final Buffer encoded = new Buffer(2 << 20);
    private final PngGray png = new PngGray();
    private byte[] nv21 = new byte[0];
    private boolean keepFrames = true;
    private int frames;
    private int imageWidth;
    private int imageHeight;
    private Exception failed;

    ScanArchive(ScanHistory history, double diameterMm) throws IOException {
        this.history = history;
        this.diameterMm = diameterMm;
        for (int i = 0; i < 3; i++) free.add(new RawImage());
        temporary = history.partialFile();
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

    /** Lens focus (diopters, 1/m), exposure and auto-focus state of one camera image, where the device reports them. */
    private static void putImageMetadata(JSONObject out, Frame frame) {
        ImageMetadata md;
        try {
            md = frame.getImageMetadata();
        } catch (NotYetAvailableException | RuntimeException e) {
            return;
        }
        try {
            float d = md.getFloat(ImageMetadata.LENS_FOCUS_DISTANCE);
            if (Float.isFinite(d)) out.put("lens_focus_distance_diopters", (double) d);
        } catch (MetadataNotFoundException | JSONException | RuntimeException ignored) {
        }
        try {
            out.put("exposure_time_ns", md.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME));
        } catch (MetadataNotFoundException | JSONException | RuntimeException ignored) {
        }
        try {
            out.put("af_mode", md.getByte(ImageMetadata.CONTROL_AF_MODE)).put("af_state", md.getByte(ImageMetadata.CONTROL_AF_STATE));
        } catch (MetadataNotFoundException | JSONException | RuntimeException ignored) {
        }
    }

    /** Frames kept for the analysis also go to this refiner (set before the first frame). */
    void setLockRefiner(LockRefiner refiner) {
        lockRefiner = refiner;
    }

    /**
     * The tapped lock in the anchor frame (metres), stored in scan.json: method of the measured point (or "assumed"), how
     * long the search waited, its tries (frames) and how many depth images it got. extra: further lock keys
     * (triangulation, per-try log), copied as they are; may be null.
     */
    void setLock(float[] pointInAnchor, String method, long waitMs, int tries, int depthImages, JSONObject extra) {
        try {
            lock = new JSONObject().put("point_in_anchor_m", new JSONArray(pointInAnchor)).put("method", method)
                    .put("wait_ms", waitMs).put("tries", tries).put("depth_images", depthImages);
            if (extra != null) {
                for (Iterator<String> keys = extra.keys(); keys.hasNext(); ) {
                    String key = keys.next();
                    lock.put(key, extra.get(key));
                }
            }
        } catch (JSONException e) {
            Log.w(TAG, "Lock not stored", e);
        }
    }

    /** The tap frame (gray owned by the archive from now on) and what the tap found; written by finish(). */
    void setScrewTap(JSONObject info, JSONObject frameMeta, byte[] gray, int width, int height) {
        tapWidth = width;
        tapHeight = height;
        tapMeta = frameMeta;
        tapGray = gray;
        screwTap = info;
    }

    /** Writer thread, after the gray.png thread has ended (both use encoded and png). */
    private void writeTap() throws IOException {
        byte[] gray = tapGray;
        JSONObject meta = tapMeta;
        if (gray == null || meta == null) return;
        tapGray = null;
        encoded.reset();
        png.write(gray, 0, tapWidth, tapWidth, tapHeight, encoded);
        writeStored("tap/gray.png", encoded);
        writeEntry("tap/frame.json", meta.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** stop: why the recording ended; leftDeg/rightDeg: furthest swing to each side (SweepTracker). */
    void setCapture(String stop, long durationMs, double leftDeg, double rightDeg, String version) {
        try {
            capture = new JSONObject().put("stop", stop).put("duration_ms", durationMs)
                    .put("left_deg", number(Math.round(leftDeg * 10) / 10.0))
                    .put("right_deg", number(Math.round(rightDeg * 10) / 10.0));
        } catch (JSONException e) {
            Log.w(TAG, "Capture info not stored", e);
        }
        appVersion = version;
    }

    /** Debug builds: frame time percentiles of the recording, stored in scan.json. */
    void setFrameTimes(JSONObject times) {
        frameTimes = times;
    }

    /**
     * Keeps a tracked frame when the camera turned at least 3 degrees (either way) since the last kept
     * frame and 150 ms have passed; the spacing follows the swing, not the time. Runs on the GL thread,
     * which only copies the camera planes; conversion, JPEG and ZIP run on the writer thread.
     * gravityUp: ARCore world +Y in anchor coordinates; yawDeg: swing angle from SweepTracker.
     * Returns true when the frame was handed to the writer.
     */
    boolean collect(Frame frame, Pose cameraToAnchor, float[] gravityUp, double yawDeg) throws JSONException {
        long timestamp = frame.getTimestamp();
        if (!budget.wants(timestamp, yawDeg)) return false;
        // Writer still busy with three frames: skip this one, the next frame is tried again.
        RawImage raw = free.poll();
        if (raw == null) {
            busySkips++;
            return false;
        }
        boolean enqueued = false;
        try {
            enqueueFrame(frame, cameraToAnchor, gravityUp, raw);
            enqueued = true;
            budget.taken(timestamp, yawDeg);
        } catch (NotYetAvailableException ignored) {
        } finally {
            if (!enqueued) free.add(raw);
        }
        return enqueued;
    }

    /** Camera planes copied as they are (bulk copies, strides kept); reused between frames. */
    private static final class RawImage {
        byte[] y = new byte[0];
        byte[] u = new byte[0];
        byte[] v = new byte[0];
        int width;
        int height;
        int yRowStride;
        int yPixelStride;
        int uvRowStride;
        int uvPixelStride;

        void copy(Image image) {
            width = image.getWidth();
            height = image.getHeight();
            Image.Plane[] planes = image.getPlanes();
            yRowStride = planes[0].getRowStride();
            yPixelStride = planes[0].getPixelStride();
            uvRowStride = planes[1].getRowStride();
            uvPixelStride = planes[1].getPixelStride();
            y = grab(planes[0], y);
            u = grab(planes[1], u);
            v = grab(planes[2], v);
        }

        private static byte[] grab(Image.Plane plane, byte[] reuse) {
            ByteBuffer buffer = plane.getBuffer().duplicate();
            buffer.rewind();
            byte[] out = reuse.length == buffer.remaining() ? reuse : new byte[buffer.remaining()];
            buffer.get(out);
            return out;
        }
    }

    private void enqueueFrame(Frame frame, Pose cameraToAnchor, float[] gravityUp, RawImage raw)
            throws JSONException, NotYetAvailableException {
        // The CPU image is only requested here, i.e. for frames that are actually saved.
        try (Image color = frame.acquireCameraImage()) {
            raw.copy(color);
            int width = raw.width;
            int height = raw.height;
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
            putImageMetadata(metadata, frame);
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
                    long start = System.nanoTime();
                    byte[] image = toNv21(raw);
                    writeFrame(index, width, height, image, metadata);
                    writerMs[index] = (System.nanoTime() - start) / 1e6f;
                    if (imageWidth == 0) {
                        imageWidth = width;
                        imageHeight = height;
                    }
                    boolean kept = keepForAnalysis(new FrameSource(index, timestamp, width, height, image,
                            focal, principal, rotation, position, up));
                    if (!kept) writeGray(index, width, height, image);
                } catch (IOException | RuntimeException e) {
                    failed = e;
                } finally {
                    free.add(raw);
                }
            });
        }
    }

    /** Writer thread: packs the copied planes into the reused NV21 buffer (Y tightly packed, then VU). */
    private byte[] toNv21(RawImage raw) {
        int width = raw.width;
        int height = raw.height;
        int size = width * height * 3 / 2;
        if (nv21.length != size) nv21 = new byte[size];
        ScanPixels.copyPlane(raw.y, 0, raw.yRowStride, raw.yPixelStride, width, height, 1, nv21, 0, 1);
        ScanPixels.copyPlane(raw.v, 0, raw.uvRowStride, raw.uvPixelStride, width / 2, height / 2, 1,
                nv21, width * height, 2);
        ScanPixels.copyPlane(raw.u, 0, raw.uvRowStride, raw.uvPixelStride, width / 2, height / 2, 1,
                nv21, width * height + 1, 2);
        return nv21;
    }

    private record FrameSource(int index, long timestampNs, int width, int height, byte[] nv21,
            float[] focal, float[] principal, double[] rotation, double[] translation, double[] up) {}

    /** False when the frame is not kept: its gray.png is then written right away (writeGray). */
    private boolean keepForAnalysis(FrameSource s) {
        if (!keepFrames) return false;
        try {
            byte[] gray = Arrays.copyOf(s.nv21, s.width * s.height);
            ScanFrame frame = new ScanFrame(s.index, s.timestampNs, s.width, s.height, gray,
                    s.focal[0], s.focal[1], s.principal[0], s.principal[1], s.rotation, s.translation, s.up);
            analysisFrames.add(frame);
            LockRefiner refiner = lockRefiner;
            if (refiner != null) refiner.offer(frame);
            return true;
        } catch (OutOfMemoryError e) {
            keepFrames = false;
            Log.w(TAG, "Out of memory, analysis uses " + analysisFrames.size() + " frames");
        } catch (RuntimeException e) {
            Log.w(TAG, "Frame " + s.index + " skipped for analysis", e);
        }
        return false;
    }

    /**
     * Writer thread, during the capture: gray.png of a frame the analysis does not keep. Every frame needs its
     * pixels in the ZIP (there is no colour JPEG since 0.2-b12); the kept ones are written by GrayWriter.
     */
    private void writeGray(int index, int width, int height, byte[] nv21) throws IOException {
        long start = System.nanoTime();
        encoded.reset();
        png.write(nv21, 0, width, width, height, encoded);
        writeStored("frames/" + index + "/gray.png", encoded);
        if (grayFrames < pngMs.length) pngMs[grayFrames] = (System.nanoTime() - start) / 1e6f;
        grayFrames++;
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

    private void writeFrame(int index, int width, int height, byte[] image, JSONObject metadata)
            throws IOException {
        // Only the metadata here: the pixels go into gray.png (lossless Y plane), the colour JPEG was never read.
        writeEntry("frames/" + index + "/frame.json", metadata.toString().getBytes(StandardCharsets.UTF_8));
        frames++;
    }

    /**
     * Writes frames/<n>/gray.png (the analyzer input, lossless) for the kept frames on its own thread
     * while the writer thread analyses; the ZIP stream is only touched again after finish().
     */
    private final class GrayWriter extends Thread {
        private final List<ScanFrame> source;
        private Throwable error;

        GrayWriter(List<ScanFrame> source) {
            super("ZylinderScan-gray");
            this.source = source;
        }

        @Override public void run() {
            long started = System.nanoTime();
            try {
                for (ScanFrame frame : source) {
                    long start = System.nanoTime();
                    encoded.reset();
                    png.write(frame.gray, 0, frame.width, frame.width, frame.height, encoded);
                    writeStored("frames/" + frame.index + "/gray.png", encoded);
                    if (grayFrames < pngMs.length) pngMs[grayFrames] = (System.nanoTime() - start) / 1e6f;
                    grayFrames++;
                }
            } catch (Throwable e) {
                error = e;
            } finally {
                grayTotalMs = (System.nanoTime() - started) / 1e6;
            }
        }

        /** Waits for the thread; a failed write leaves the ZIP unusable, so it fails the save. */
        void finish() throws IOException {
            boolean interrupted = false;
            while (isAlive()) {
                try {
                    join();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (error != null) throw new IOException("gray.png not written", error);
        }
    }

    private static JSONObject percentiles(double[] p) throws JSONException {
        return new JSONObject().put("p50", Double.isNaN(p[0]) ? JSONObject.NULL : p[0])
                .put("p95", Double.isNaN(p[1]) ? JSONObject.NULL : p[1]);
    }

    /** Already compressed data: stored without a second deflate pass. */
    private void writeStored(String name, Buffer data) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(data.array(), 0, data.size());
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(data.size());
        entry.setCompressedSize(data.size());
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(data.array(), 0, data.size());
        zip.closeEntry();
    }

    /** Reused output buffer whose bytes are read in place instead of copied. */
    private static final class Buffer extends ByteArrayOutputStream {
        Buffer(int size) {
            super(size);
        }

        byte[] array() {
            return buf;
        }
    }

    /**
     * Runs on the writer thread; the scan is analysed before the ZIP is closed (a partial one too, its values are
     * uncertain), then it goes into the history (also when the UI no longer waits for it). note: why it is
     * incomplete.
     */
    void finish(boolean complete, long durationMs, String note, Consumer<Result> finished) {
        writer.execute(() -> {
            Result result = null;
            CylinderAnalyzer.Measurement measurement = null;
            Bitmap overlay = null;
            try {
                Bitmap thumbnail;
                try (ZipOutputStream ignored = zip) {
                    if (failed != null) throw failed;
                    // gray.png only now, so the recording keeps the writer free; it runs beside the analysis.
                    GrayWriter grayWriter = new GrayWriter(new ArrayList<>(analysisFrames));
                    grayWriter.start();
                    try {
                        if (!analysisCancelled && !analysisFrames.isEmpty()) measurement = analyze();
                    } finally {
                        grayWriter.finish();
                    }
                    writeTap();
                    if (measurement != null) {
                        writeAnalysis(measurement);
                        overlay = overlay(measurement);
                    }
                    thumbnail = thumbnail(overlay);
                    analysisFrames.clear();
                    posedFrames = null;
                    JSONObject scan = new JSONObject().put("version", 2).put("device", Build.MODEL)
                            .put("screw_head_diameter_mm", diameterMm).put("depth_enabled", false)
                            .put("image_width", imageWidth == 0 ? JSONObject.NULL : imageWidth)
                            .put("image_height", imageHeight == 0 ? JSONObject.NULL : imageHeight)
                            .put("frames", frames).put("depth_frames", 0).put("complete", complete)
                            .put("frame_files", new JSONArray().put("gray.png").put("frame.json"))
                            .put("gray_frames", grayFrames)
                            .put("analysis_ms", analysisMs < 0 ? JSONObject.NULL : analysisMs)
                            .put("app_version", appVersion == null ? JSONObject.NULL : appVersion);
                    if (capture != null) scan.put("capture", capture);
                    LockRefiner refiner = lockRefiner;
                    if (refiner != null) {
                        refiner.shutdown();
                        try {
                            if (lock != null) lock.put("refined", new JSONObject(refiner.summary()));
                        } catch (JSONException | RuntimeException e) {
                            Log.w(TAG, "Refined lock not stored", e);
                        }
                    }
                    if (lock != null) scan.put("lock", lock);
                    if (screwTap != null) scan.put("screw_tap", screwTap);
                    if (frameTimes != null) {
                        double[] writer = FrameTimes.p50p95(writerMs, frames);
                        double[] gray = FrameTimes.p50p95(pngMs, grayFrames);
                        scan.put("debug_frame_times_ms", frameTimes
                                .put("writer_frame", percentiles(writer)).put("writer_gray_png", percentiles(gray))
                                .put("writer_busy_skips", busySkips).put("gray_png_total", grayTotalMs));
                        Log.i(TAG, String.format(Locale.ROOT, "Writer ms (p50/p95): frame %.1f/%.1f, gray.png %.1f/%.1f"
                                + " (%.0f total after the capture), busy skips %d", writer[0], writer[1], gray[0], gray[1],
                                grayTotalMs, busySkips));
                    }
                    writeEntry("scan.json", scan.toString().getBytes(StandardCharsets.UTF_8));
                }
                if (frames > 0) {
                    ScanHistory.Entry draft = draft(measurement, complete, durationMs, note);
                    result = new Result(history.save(temporary, draft, overlay, thumbnail), overlay);
                }
            } catch (Exception e) {
                Log.e(TAG, "Could not save scan", e);
                // The values are there, only the storage failed (e.g. it is full): show them unsaved.
                if (measured(measurement)) {
                    if (overlay == null) overlay = overlay(measurement);
                    result = new Result(draft(measurement, complete, durationMs, note), overlay);
                }
            } finally {
                LockRefiner refiner = lockRefiner;
                if (refiner != null) refiner.shutdown();
                analysisFrames.clear();
                posedFrames = null;
                png.end();
                temporary.delete();
                finished.accept(result);
            }
        });
        writer.shutdown();
    }

    private static boolean measured(CylinderAnalyzer.Measurement m) {
        return m != null && (Double.isFinite(m.leftMm()) || Double.isFinite(m.rightMm()));
    }

    /** The history entry before it is saved (no id). Every length is kept, also with doubts (failure) or one side only. */
    private ScanHistory.Entry draft(CylinderAnalyzer.Measurement measurement, boolean complete, long durationMs, String note) {
        long now = System.currentTimeMillis();
        String name = "ZylinderScan-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date(now)) + ".zip";
        boolean measured = measured(measurement);
        return new ScanHistory.Entry(null, now, name, frames, durationMs, complete, measured,
                measured ? measurement.leftMm() : Double.NaN, measured ? measurement.rightMm() : Double.NaN,
                measurement == null ? null : measurement.failure(), complete ? null : note, true, diameterMm, 0);
    }

    /** Drops the capture: no analysis, no ZIP, no history entry (a new tap restarts the recording). */
    void discard() {
        LockRefiner refiner = lockRefiner;
        if (refiner != null) refiner.shutdown();
        writer.execute(() -> {
            try {
                zip.close();
            } catch (IOException e) {
                Log.w(TAG, "Discarded ZIP not closed", e);
            } finally {
                analysisFrames.clear();
                posedFrames = null;
                png.end();
                temporary.delete();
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
            long start = SystemClock.elapsedRealtime();
            // Edges and screw candidates need only the images: found on the cores the pose refinement leaves idle.
            java.util.concurrent.Future<CylinderAnalyzer.Prepared> prepared = CylinderAnalyzer.prepareAsync(analysisFrames);
            PoseRefiner.Result poses;
            try {
                poses = PoseRefiner.refine(analysisFrames);
            } catch (RuntimeException | OutOfMemoryError e) {
                Log.w(TAG, "Pose refinement failed, ARCore poses kept", e);
                poses = new PoseRefiner.Result(analysisFrames, false, "poses: refinement failed (" + e.getClass().getSimpleName() + ")");
            }
            long refineMs = SystemClock.elapsedRealtime() - start;
            posedFrames = poses.frames();
            CylinderAnalyzer.Measurement measurement = CylinderAnalyzer.analyze(poses.frames(), diameterMm, poses.points(), tapRay(), prepared);
            analysisMs = SystemClock.elapsedRealtime() - start;
            Log.i(TAG, "Analysis took " + analysisMs + " ms (poses " + refineMs + " ms) for " + analysisFrames.size() + " frames; " + poses.note());
            if (measurement != null) {
                String note = String.format(Locale.ROOT, "%s, %d ms | ", poses.note(), refineMs);
                return new CylinderAnalyzer.Measurement(measurement.ok(), measurement.failure(), measurement.leftMm(),
                        measurement.rightMm(), measurement.arcoreLeftMm(), measurement.arcoreRightMm(), measurement.scale(),
                        measurement.screw(), measurement.leftFace(), measurement.rightFace(), measurement.axis(),
                        measurement.overviewFrame(), note + (measurement.diagnostics() == null ? "" : measurement.diagnostics()));
            }
            return CylinderAnalyzer.Measurement.failed("Auswertung fehlgeschlagen.", "analyzer returned null");
        } catch (RuntimeException | OutOfMemoryError | StackOverflowError e) {
            Log.e(TAG, "Analysis failed", e);
            return CylinderAnalyzer.Measurement.failed("Auswertung fehlgeschlagen.", e.toString());
        }
    }

    /** The screw tap as a ray in anchor coordinates; null without a tap frame. */
    private CylinderAnalyzer.Tap tapRay() {
        JSONObject info = screwTap, meta = tapMeta;
        if (info == null || meta == null) return null;
        try {
            JSONObject snap = info.optJSONObject("snap");
            JSONArray px = info.optJSONArray("image_tap_px");
            double u, v;
            if (snap != null) {
                u = snap.getDouble("u");
                v = snap.getDouble("v");
            } else if (px != null) {
                u = px.getDouble(0);
                v = px.getDouble(1);
            } else {
                return null;
            }
            JSONArray f = meta.getJSONArray("focal_length_px"), c = meta.getJSONArray("principal_point_px");
            JSONArray t = meta.getJSONArray("camera_to_anchor_translation_m"), q = meta.getJSONArray("camera_to_anchor_rotation_xyzw");
            return CylinderAnalyzer.Tap.fromPixel(u, v, f.getDouble(0), f.getDouble(1), c.getDouble(0), c.getDouble(1),
                    new double[]{t.getDouble(0), t.getDouble(1), t.getDouble(2)},
                    new double[]{q.getDouble(0), q.getDouble(1), q.getDouble(2), q.getDouble(3)});
        } catch (JSONException e) {
            Log.w(TAG, "Screw tap not usable", e);
            return null;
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
                    .put("analysis_ms", analysisMs < 0 ? JSONObject.NULL : analysisMs)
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
        List<ScanFrame> posed = posedFrames != null ? posedFrames : analysisFrames;
        if (position < 0 || position >= posed.size()) return null;
        try {
            return ResultOverlay.render(posed.get(position), m, quarterTurns);
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.e(TAG, "Overlay failed", e);
            return null;
        }
    }

    /** Small preview for the history list: the overlay when there is one, else a middle frame. */
    private Bitmap thumbnail(Bitmap overlay) {
        try {
            if (overlay != null) return scaled(overlay, 0);
            if (analysisFrames.isEmpty()) return null;
            ScanFrame frame = analysisFrames.get(analysisFrames.size() / 2);
            int step = Math.max(1, Math.max(frame.width, frame.height) / THUMB_SIDE);
            int w = frame.width / step;
            int h = frame.height / step;
            int[] pixels = new int[w * h];
            byte[] gray = frame.gray;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int v = gray[y * step * frame.width + x * step] & 0xFF;
                    pixels[y * w + x] = 0xFF000000 | v << 16 | v << 8 | v;
                }
            }
            return scaled(Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888), quarterTurns);
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "No thumbnail", e);
            return null;
        }
    }

    private static Bitmap scaled(Bitmap source, int quarterTurns) {
        float scale = Math.min(1f, THUMB_SIDE / (float) Math.max(source.getWidth(), source.getHeight()));
        Matrix matrix = new Matrix();
        matrix.postScale(scale, scale);
        matrix.postRotate(90 * quarterTurns);
        return Bitmap.createBitmap(source, 0, 0, source.getWidth(), source.getHeight(), matrix, true);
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
}
