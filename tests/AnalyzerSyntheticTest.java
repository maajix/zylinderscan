package dev.zylinderscan;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runs CylinderAnalyzer on rendered scans with known ground truth.
 * java -ea -cp DIR dev.zylinderscan.AnalyzerSyntheticTest [--width 1280|1920] [--only abcdefghij] [--no-cache]
 * Rendered pixels are cached in java.io.tmpdir/zs-synth-cache (keyed by renderer code and parameters).
 * Exit code 1 when any asserted scenario fails (|error| > 0.5 mm, ok=false or exception); all are asserted.
 * Scenarios (a) and (f)-(j) give the non-reference faceplate screws an 8.0 mm head so a wrong screw choice
 * shows up as a scale error. (g) always renders at 1280 px.
 */
public final class AnalyzerSyntheticTest {
    private static final double TOLERANCE_MM = 0.5;

    private AnalyzerSyntheticTest() {}

    private record Outcome(String id, boolean asserted, boolean pass, String line) {}

    public static void main(String[] args) {
        int width = 1280;
        String only = "abcdefghij";
        boolean cache = true;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--width") && i + 1 < args.length) width = Integer.parseInt(args[++i]);
            else if (args[i].equals("--only") && i + 1 < args.length) only = args[++i];
            else if (args[i].equals("--no-cache")) cache = false;
            else throw new IllegalArgumentException("unknown argument " + args[i]);
        }
        long start = System.nanoTime();
        List<Outcome> outcomes = new ArrayList<>();

        SyntheticScan.Scene a = new SyntheticScan.Scene();
        a.otherScrewDiameterMm = 8.0;
        SyntheticScan.Scene b = new SyntheticScan.Scene();
        b.offsetMm = 4;
        b.leftThicknessMm = 8;
        b.rightThicknessMm = 12;
        SyntheticScan.Scene d = new SyntheticScan.Scene();
        d.doorThicknessMm = 68;
        d.backsetMm = 55;
        d.axisYMm = 30;
        SyntheticScan.Scene e = new SyntheticScan.Scene();
        e.escutcheon = true;
        e.leftThicknessMm = 12;
        e.rightThicknessMm = 12;
        SyntheticScan.Scene f = new SyntheticScan.Scene();
        f.rosetteRadiusMm = 24;
        f.doorThicknessMm = 45;
        f.offsetMm = -3;
        f.leftThicknessMm = 7;
        f.rightThicknessMm = 10;
        f.axisYMm = 38;
        f.knobLeft = true;
        f.knobRight = false;
        f.otherScrewDiameterMm = 8.0;
        SyntheticScan.Scene h = a.copy();
        h.filletMm = 1.5;
        SyntheticScan.Scene i = a.copy();
        i.escutcheonRight = true;
        i.rightThicknessMm = 12;
        SyntheticScan.Scene j = a.copy();
        j.squareRosette = true;

        SyntheticScan.Result bResult = null;
        if (only.contains("a")) outcomes.add(run("a", "defaults", true, render(a, capture(width, 11), cache)));
        if (only.contains("b") || only.contains("c")) bResult = render(b, capture(width, 12), cache);
        if (only.contains("b")) outcomes.add(run("b", "offset +4, tL 8, tR 12", true, bResult));
        if (only.contains("c")) {
            // Since b18 lengths keep ARCore's scale (the screw head no longer rescales them), so a scale error here
            // would be reported as it is: this scene tests pose noise only.
            SyntheticScan.Capture errors = capture(width, 13);
            errors.poseRotationSigmaDeg = 0.03;
            errors.poseTranslationSigmaMm = 0.2;
            outcomes.add(run("c", "(b) + pose noise 0.03 deg / 0.2 mm", true,
                    SyntheticScan.rewrap(bResult, errors)));
        }
        if (only.contains("d")) outcomes.add(run("d", "T 68, backset 55, axisY 30", true, render(d, capture(width, 14), cache)));
        if (only.contains("e")) outcomes.add(run("e", "escutcheon plates both sides, tL tR 12", true, render(e, capture(width, 15), cache)));
        if (only.contains("f")) {
            SyntheticScan.Capture cf = capture(width, 16);
            cf.rollDeg = 12;
            cf.heightMm = 60;
            outcomes.add(run("f", "r 24, T 45, offset -3, tL 7, tR 10, axisY 38, knob left, roll 12, height 60", true,
                    render(f, cf, cache)));
        }
        if (only.contains("g")) {
            SyntheticScan.Capture cg = capture(1280, 17);
            cg.blurSigmaPx = 1.2;
            cg.noiseDn = 4;
            outcomes.add(run("g", "(a) at 1280 px, blur 1.2 px, noise 4 DN", true, render(a, cg, cache)));
        }
        if (only.contains("h")) outcomes.add(run("h", "(a) with 1.5 mm rounded rosette rim", true, render(h, capture(width, 18), cache)));
        if (only.contains("i")) outcomes.add(run("i", "rosette left, escutcheon plate right (tR 12)", true, render(i, capture(width, 19), cache)));
        if (only.contains("j")) outcomes.add(run("j", "square 50 x 50 mm rosettes", true, render(j, capture(width, 20), cache)));

        System.out.println();
        System.out.println("Summary:");
        int failed = 0;
        for (Outcome o : outcomes) {
            System.out.println("  " + o.line());
            if (o.asserted() && !o.pass()) failed++;
        }
        System.out.printf(Locale.ROOT, "Total %.1f s. %s%n", (System.nanoTime() - start) / 1e9,
                failed == 0 ? "All asserted scenarios passed." : failed + " asserted scenario(s) FAILED.");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static SyntheticScan.Capture capture(int width, long seed) {
        SyntheticScan.Capture c = new SyntheticScan.Capture().size(width);
        c.seed = seed;
        return c;
    }

    private static SyntheticScan.Result render(SyntheticScan.Scene scene, SyntheticScan.Capture capture, boolean cache) {
        long t0 = System.nanoTime();
        SyntheticScan.Result r = cache
                ? SyntheticScan.renderCached(scene, capture, Path.of(System.getProperty("java.io.tmpdir"), "zs-synth-cache"))
                : SyntheticScan.render(scene, capture);
        System.out.printf(Locale.ROOT, "[%d frames %dx%d ready in %.1f s%s]%n", r.frames().size(), capture.width,
                capture.height, (System.nanoTime() - t0) / 1e9, cache ? ", render cache on" : "");
        return r;
    }

    private static Outcome run(String id, String title, boolean asserted, SyntheticScan.Result r) {
        SyntheticScan.Capture c = r.capture();
        System.out.println();
        System.out.printf(Locale.ROOT, "== (%s) %s%n", id, title);
        System.out.printf(Locale.ROOT, "   scene: %s%n", r.scene().describe());
        System.out.printf(Locale.ROOT, "   capture: %d frames %dx%d, seed %d, scale %.3f, pose noise %.3f deg / %.2f mm%n",
                r.frames().size(), c.width, c.height, c.seed, c.scaleError, c.poseRotationSigmaDeg, c.poseTranslationSigmaMm);
        CylinderAnalyzer.Measurement m;
        long t0 = System.nanoTime();
        try {
            m = CylinderAnalyzer.analyze(r.frames(), r.scene().screwDiameterMm);
        } catch (RuntimeException | AssertionError ex) {
            System.out.printf(Locale.ROOT, "   analyze threw after %.1f s: %s%n", (System.nanoTime() - t0) / 1e9, ex);
            StackTraceElement[] st = ex.getStackTrace();
            for (int i = 0; i < Math.min(6, st.length); i++) System.out.println("      at " + st[i]);
            return new Outcome(id, asserted, false, String.format(Locale.ROOT, "(%s) %s: EXCEPTION %s",
                    id, asserted ? "FAIL" : "info", ex));
        }
        double seconds = (System.nanoTime() - t0) / 1e9;
        double errL = m.leftMm() - r.leftMm(), errR = m.rightMm() - r.rightMm();
        boolean pass = m.ok() && Math.abs(errL) <= TOLERANCE_MM && Math.abs(errR) <= TOLERANCE_MM;
        System.out.printf(Locale.ROOT, "   analyze: %.1f s, ok=%s%s%n", seconds, m.ok(),
                m.ok() ? "" : " (" + m.failure() + ")");
        System.out.printf(Locale.ROOT, "   true      left %7.2f  right %7.2f mm%n", r.leftMm(), r.rightMm());
        System.out.printf(Locale.ROOT, "   measured  left %7.2f  right %7.2f mm   (ARCore scale: %.2f / %.2f, scale %.4f)%n",
                m.leftMm(), m.rightMm(), m.arcoreLeftMm(), m.arcoreRightMm(), m.scale());
        System.out.printf(Locale.ROOT, "   error     left %+7.2f  right %+7.2f mm   -> %s%n", errL, errR,
                asserted ? (pass ? "PASS" : "FAIL") : "report only");
        if (m.screw() != null) {
            double screwErr = 1000 * Geo.norm(Geo.sub(m.screw().center(), r.screwCenter())) / r.scale();
            System.out.printf(Locale.ROOT, "   screw centre off by %.2f mm (ARCore units), diameter %.2f mm%n",
                    screwErr, 2000 * m.screw().radius() / r.scale());
        }
        if (m.axis() != null) {
            System.out.printf(Locale.ROOT, "   axis off by %.2f deg%n", Math.min(Geo.angleDeg(m.axis(), r.axis()),
                    Geo.angleDeg(Geo.scale(m.axis(), -1), r.axis())));
        }
        if (m.diagnostics() != null && !m.diagnostics().isBlank()) {
            System.out.println("   diagnostics:");
            for (String line : m.diagnostics().split("\n")) System.out.println("     " + line);
        }
        return new Outcome(id, asserted, pass, String.format(Locale.ROOT,
                "(%s) %-11s left %+6.2f right %+6.2f mm  ok=%s  %s", id, asserted ? (pass ? "PASS" : "FAIL") : "info",
                errL, errR, m.ok(), title));
    }
}
