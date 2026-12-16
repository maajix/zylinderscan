package dev.zylinderscan;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Plain-Java check of the screw tap: window edges, snap around a missed tap, and the tap frame in the scan ZIP. */
public final class ScrewSnapTest {
    public static void main(String[] args) throws Exception {
        int w = 640, h = 480;
        double cu = 320.3, cv = 240.7, radius = 20;
        ScanFrame f = frame(w, h, cu, cv, radius);

        // The window edge map is the full edge map restricted to the window.
        EdgeMap full = EdgeMap.detect(f, 3f), whole = EdgeMap.detect(f, 3f, 0, 0, w / 2, h / 2);
        if (full.count != whole.count) throw new AssertionError("Whole-box edges " + whole.count + " != " + full.count);
        for (int k = 0; k < full.count; k++) {
            if (full.u[k] != whole.u[k] || full.v[k] != whole.v[k] || full.mag[k] != whole.mag[k]) {
                throw new AssertionError("Whole-box edge " + k + " differs");
            }
        }
        EdgeMap part = EdgeMap.detect(f, 3f, 120, 90, 200, 150);
        if (part.count == 0) throw new AssertionError("No edges in the window");
        for (int k = 0; k < part.count; k++) {
            boolean found = false;
            for (int j = 0; j < full.count && !found; j++) found = full.u[j] == part.u[k] && full.v[j] == part.v[k];
            if (!found) throw new AssertionError("Window edge not in the full map: " + part.u[k] + "," + part.v[k]);
        }

        // A tap 45 px off (a finger miss) snaps to the head centre and its rim.
        for (double[] off : new double[][]{{0, 0}, {40, 20}, {-30, -32}, {10, -44}}) {
            ScrewFinder.Candidate s = ScrewFinder.snap(f, cu + off[0], cv + off[1], ScrewFinder.TAP_WINDOW_PX);
            if (s == null) throw new AssertionError("No snap for offset " + Arrays.toString(off));
            if (Math.hypot(s.u() - cu, s.v() - cv) > 1 || Math.abs(s.r() - radius) > 1.5) {
                throw new AssertionError("Snap " + s + " for offset " + Arrays.toString(off));
            }
        }
        // Nothing round near the tap: no snap (the raw tap stays).
        ScrewFinder.Candidate none = ScrewFinder.snap(f, 90, 400, ScrewFinder.TAP_WINDOW_PX);
        if (none != null) throw new AssertionError("Snap on plain background: " + none);

        readBack(f);
        System.out.println("Screw tap checks passed: window edges, snap within 1 px from 45 px off, tap frame in the ZIP.");
    }

    /** Textured background with a bright disc (the head) and a dark cross recess in it. */
    private static ScanFrame frame(int w, int h, double cu, double cv, double radius) {
        byte[] g = new byte[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double v = 90 + 0.05 * x + 0.03 * y + 3 * Math.sin(x * 0.7) * Math.cos(y * 0.9);
                double sum = 0;
                // 4x4 supersampling: a sub-pixel rim like a camera image.
                for (int sy = 0; sy < 4; sy++) {
                    for (int sx = 0; sx < 4; sx++) {
                        double px = x + (sx + 0.5) / 4 - 0.5, py = y + (sy + 0.5) / 4 - 0.5;
                        double dx = px - cu, dy = py - cv;
                        double s = v;
                        if (Math.hypot(dx, dy) <= radius) {
                            s = 200;
                            if ((Math.abs(dx) < 1.5 || Math.abs(dy) < 1.5) && Math.hypot(dx, dy) < 0.45 * radius) s = 60;
                        }
                        sum += s;
                    }
                }
                g[y * w + x] = (byte) Math.round(sum / 16);
            }
        }
        double[] identity = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        return new ScanFrame(-1, 7, w, h, g, 500, 500, w / 2.0, h / 2.0, identity, new double[3], new double[]{0, 1, 0});
    }

    /** scan.json screw_tap and tap/frame.json + tap/gray.png come back as Scan.screwTap and Scan.tapFrame. */
    private static void readBack(ScanFrame f) throws Exception {
        Path zipPath = Files.createTempFile("zs-tap", ".zip");
        PngGray png = new PngGray();
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zip.putNextEntry(new ZipEntry("scan.json"));
            zip.write(("{\"screw_head_diameter_mm\":9.2,\"complete\":true,\"screw_tap\":{\"frame\":\"tap/\","
                    + "\"image_tap_px\":[360.3,260.7],\"snap\":{\"u\":320.3,\"v\":240.7,\"r_px\":20}}}").getBytes());
            String meta = "{\"width\":" + f.width + ",\"height\":" + f.height + ",\"focal_length_px\":[500,500],"
                    + "\"principal_point_px\":[320,240],\"camera_to_anchor_translation_m\":[0,0,0],"
                    + "\"camera_to_anchor_rotation_xyzw\":[0,0,0,1],\"frame_timestamp_ns\":\"7\"}";
            for (String base : new String[]{"frames/0/", "tap/"}) {
                zip.putNextEntry(new ZipEntry(base + "frame.json"));
                zip.write(meta.getBytes());
                zip.putNextEntry(new ZipEntry(base + "gray.png"));
                png.write(f.gray, 0, f.width, f.width, f.height, (OutputStream) zip);
                zip.closeEntry();
            }
        } finally {
            png.end();
        }
        try {
            ScanZipReader.Scan scan = ScanZipReader.read(zipPath);
            if (scan.frames().size() != 1) throw new AssertionError("The tap frame counted as a scan frame: " + scan.frames().size());
            if (scan.tapFrame() == null || scan.tapFrame().index != -1 || !Arrays.equals(scan.tapFrame().gray, f.gray)) {
                throw new AssertionError("Tap frame " + scan.tapFrame());
            }
            Map<String, Object> tap = scan.screwTap();
            if (tap == null || !(tap.get("snap") instanceof Map<?, ?> snap) || ((Number) snap.get("r_px")).doubleValue() != 20) {
                throw new AssertionError("screw_tap " + tap);
            }
        } finally {
            Files.delete(zipPath);
        }
    }
}
