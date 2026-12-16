package dev.zylinderscan;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** LockTriangulator on synthetic small-motion captures: the tapped point is found on its ray. */
public final class LockTriangulatorTest {
    public static void main(String[] args) throws Exception {
        Path cache = Path.of(args.length > 0 ? args[0] : System.getProperty("java.io.tmpdir"), "zs-tri-cache");
        Files.createDirectories(cache);
        int failures = 0;
        // Edge view on the faceplate: the screw head is the tapped texture.
        failures += run("edge/screw", cache, 0, false);
        // Face view on the left rosette from about 60 degrees.
        failures += run("left/rosette", cache, -60, true);
        failures += noParallax(cache);
        failures += oneHandPosition(cache);
        if (failures > 0) throw new AssertionError(failures + " LockTriangulator case(s) failed");
        System.out.println("LockTriangulatorTest: all passed");
    }

    private static SyntheticScan.Result render(Path cache, double azimuth) {
        SyntheticScan.Scene scene = new SyntheticScan.Scene();
        SyntheticScan.Capture capture = new SyntheticScan.Capture().size(1280);
        capture.frames = 10;
        capture.seed = 7;
        // Hand motion while the lock is searched: a few centimetres, not a sweep.
        capture.azimuthFromDeg = azimuth - 4;
        capture.azimuthToDeg = azimuth + 4;
        return SyntheticScan.renderCached(scene, capture, cache);
    }

    private static int run(String name, Path cache, double azimuth, boolean rosette) {
        SyntheticScan.Result r = render(cache, azimuth);
        List<ScanFrame> frames = r.frames();
        ScanFrame ref = frames.get(0);
        double[] target = rosette ? r.leftFaceCenter() : r.screwCenter();
        double[] origin = ref.center();
        double[] dir = Geo.unit(Geo.sub(target, origin));
        double truth = Geo.norm(Geo.sub(target, origin));
        LockTriangulator tri = new LockTriangulator(ref,
                new double[]{origin[0], origin[1], origin[2], dir[0], dir[1], dir[2]}, 0.08, 1.5);
        double found = Double.NaN;
        int used = 0;
        StringBuilder log = new StringBuilder();
        for (int i = 1; i < frames.size() && Double.isNaN(found); i++) {
            long t0 = System.nanoTime();
            found = tri.next(frames.get(i));
            used = i;
            LockTriangulator.Match m = tri.last();
            log.append(String.format("  frame %d: %s (%.1f ms)%n", i,
                    m == null ? "no match" : String.format("%.4f m score %.3f shift %.1f px", m.distance(), m.score(), m.shiftPx()),
                    (System.nanoTime() - t0) / 1e6));
        }
        double err = Math.abs(found - truth);
        boolean ok = tri.usable() && !Double.isNaN(found) && err <= 0.01;
        System.out.printf("%s %s: truth %.4f m, found %.4f m after %d frames, error %.1f mm, patch radius %.0f px%n%s",
                ok ? "PASS" : "FAIL", name, truth, found, used, err * 1000, tri.radiusPx(), log);
        return ok ? 0 : 1;
    }

    /** The same moved frame three times is one camera position: no agreement. */
    private static int oneHandPosition(Path cache) {
        SyntheticScan.Result r = render(cache, 0);
        ScanFrame ref = r.frames().get(0);
        double[] origin = ref.center();
        double[] dir = Geo.unit(Geo.sub(r.screwCenter(), origin));
        LockTriangulator tri = new LockTriangulator(ref,
                new double[]{origin[0], origin[1], origin[2], dir[0], dir[1], dir[2]}, 0.08, 1.5);
        double found = Double.NaN;
        for (int i = 0; i < 4; i++) found = tri.next(r.frames().get(4));
        boolean ok = tri.matches() == 4 && Double.isNaN(found);
        System.out.println((ok ? "PASS" : "FAIL") + " one hand position: " + tri.matches() + " matches of one frame, agreed "
                + found);
        return ok ? 0 : 1;
    }

    private static int noParallax(Path cache) {
        SyntheticScan.Result r = render(cache, 0);
        ScanFrame ref = r.frames().get(0);
        double[] origin = ref.center();
        double[] dir = Geo.unit(Geo.sub(r.screwCenter(), origin));
        LockTriangulator tri = new LockTriangulator(ref,
                new double[]{origin[0], origin[1], origin[2], dir[0], dir[1], dir[2]}, 0.08, 1.5);
        boolean ok = tri.usable() && tri.match(ref) == null;
        System.out.println((ok ? "PASS" : "FAIL") + " no parallax: the tap frame itself gives no match");
        return ok ? 0 : 1;
    }
}
