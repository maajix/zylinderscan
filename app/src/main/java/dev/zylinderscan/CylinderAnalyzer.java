package dev.zylinderscan;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Measures the cylinder from a scan: screw-head centre on the faceplate (zero point)
 * to the outer face of the rosette on each side, along the cylinder axis.
 * Pure Java (no android.*) so it runs in host tests.
 *
 * Pipeline: edge maps per frame; screw heads as circles grouped across frames and refined as 3D circles;
 * a coarse axis from gravity and the faceplate normal; on each side a plane sweep finds the rosette rim and
 * picks the outer face (not the door contact, not the knob); both rims are refined as 3D circles; the axis is the
 * combined rosette normal. Distances keep ARCore's metric scale; the known screw-head diameter only checks it.
 */
final class CylinderAnalyzer {
    /** A circle in anchor coordinates (metres, ARCore scale). */
    record Circle3(double[] center, double[] normal, double radius) {}

    /** The user's tap on the faceplate screw before the scan: a ray in anchor coordinates (metres, unit direction). */
    record Tap(double[] origin, double[] direction) {
        /** Ray through pixel (u, v) of the tap frame: intrinsics in pixels, camera-to-anchor pose (rotation x, y, z, w). */
        static Tap fromPixel(double u, double v, double fx, double fy, double cx, double cy, double[] t, double[] q) {
            double x = q[0], y = q[1], z = q[2], w = q[3];
            double[] d = {(u - cx) / fx, -(v - cy) / fy, -1};
            double[] r = {
                (1 - 2 * (y * y + z * z)) * d[0] + 2 * (x * y - z * w) * d[1] + 2 * (x * z + y * w) * d[2],
                2 * (x * y + z * w) * d[0] + (1 - 2 * (x * x + z * z)) * d[1] + 2 * (y * z - x * w) * d[2],
                2 * (x * z - y * w) * d[0] + 2 * (y * z + x * w) * d[1] + (1 - 2 * (x * x + y * y)) * d[2]};
            return new Tap(t.clone(), Geo.unit(r));
        }
    }

    /**
     * Result. left/right are as seen by a person facing the faceplate with gravity up.
     * leftMm/rightMm: screw-centre to outer face along the axis, in ARCore's metric scale.
     * arcoreLeftMm/arcoreRightMm, scale: the same distances and 1; from when the screw head set the scale, kept for
     * analysis.json.
     * ok: no doubt. Otherwise failure names the doubts; leftMm/rightMm still hold every length that could be
     * computed (NaN only where nothing was found), so the app can show uncertain values instead of none.
     * faceAngleDeg: angle between the two fitted face normals, NaN with fewer than two faces.
     */
    record Measurement(boolean ok, String failure, double leftMm, double rightMm,
            double arcoreLeftMm, double arcoreRightMm, double scale,
            Circle3 screw, Circle3 leftFace, Circle3 rightFace, double[] axis,
            int overviewFrame, String diagnostics, double faceAngleDeg) {
        static Measurement failed(String reason, String diagnostics) {
            return new Measurement(false, reason, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                    null, null, null, null, -1, diagnostics, Double.NaN);
        }

        Measurement withDiagnostics(String text) {
            return new Measurement(ok, failure, leftMm, rightMm, arcoreLeftMm, arcoreRightMm, scale, screw, leftFace,
                    rightFace, axis, overviewFrame, text, faceAngleDeg);
        }

        /** The same values with one more doubt. */
        Measurement withDoubt(String doubt) {
            return new Measurement(false, failure == null ? doubt : failure + " " + doubt, leftMm, rightMm, arcoreLeftMm,
                    arcoreRightMm, scale, screw, leftFace, rightFace, axis, overviewFrame, diagnostics, faceAngleDeg);
        }
    }

    private record ScrewFit(CircleFit.Result fit, int observations) {}

    /** Optional debug sink for host tools; null on the device. */
    static java.io.PrintStream debug;

    private CylinderAnalyzer() {}

    static Measurement analyze(List<ScanFrame> frames, double screwDiameterMm) {
        return analyze(frames, screwDiameterMm, List.of());
    }

    /** Points: 3D points of the pose refinement (anchor frame, metres); used for the faceplate direction. */
    static Measurement analyze(List<ScanFrame> frames, double screwDiameterMm, List<double[]> points) {
        return analyze(frames, screwDiameterMm, points, null);
    }

    /** Tap: the screw the user tapped becomes the zero point (null: the head closest to the entered size). */
    static Measurement analyze(List<ScanFrame> frames, double screwDiameterMm, List<double[]> points, Tap tap) {
        return analyze(frames, screwDiameterMm, points, tap, null);
    }

    /**
     * Prepared: the per-frame image work of prepare(), started before the pose refinement; used when it belongs to
     * these frames' images, else (or when it failed) the work is done here.
     */
    static Measurement analyze(List<ScanFrame> frames, double screwDiameterMm, List<double[]> points, Tap tap,
            java.util.concurrent.Future<Prepared> prepared) {
        StringBuilder diag = new StringBuilder();
        try {
            return skewChecked(run(frames, screwDiameterMm, points, tap, diag, prepared));
        } catch (RuntimeException e) {
            return Measurement.failed("Auswertung fehlgeschlagen (" + e.getClass().getSimpleName() + ").",
                    diag + " exception=" + e);
        }
    }

    /**
     * Adds the doubt for faces between WARN_FACE_ANGLE_DEG and MAX_FACE_ANGLE_DEG apart (measure() names larger angles).
     * Only on the final result: a doubt inside measure() would change which sweep direction wins, and so the values.
     */
    private static Measurement skewChecked(Measurement m) {
        if (!(m.faceAngleDeg() > WARN_FACE_ANGLE_DEG) || m.faceAngleDeg() > MAX_FACE_ANGLE_DEG) return m;
        return m.withDoubt(notParallel(m.faceAngleDeg()));
    }

    private static String notParallel(double angleDeg) {
        return fmt("Beschläge nicht parallel erkannt (%.1f°).", angleDeg);
    }

    /** Per-frame edges and screw candidates: they depend only on the images, not on the poses. */
    static final class Prepared {
        private final byte[][] images;
        final EdgeMap[] edges;
        final List<ScrewFinder.Candidate>[] candidates;

        @SuppressWarnings({"unchecked", "rawtypes"})
        private Prepared(List<ScanFrame> frames) {
            int n = frames.size();
            images = new byte[n][];
            for (int i = 0; i < n; i++) images[i] = frames.get(i).gray;
            edges = new EdgeMap[n];
            candidates = new List[n];
        }

        /** Same images in the same order (the pose refinement keeps both and only replaces the poses). */
        boolean matches(List<ScanFrame> frames) {
            if (frames.size() != images.length) return false;
            for (int i = 0; i < images.length; i++) if (frames.get(i).gray != images[i]) return false;
            return true;
        }
    }

    /** The per-frame image work of the analysis, on all cores. */
    static Prepared prepare(List<ScanFrame> frames) {
        List<ScanFrame> images = new ArrayList<>(frames);
        Prepared p = new Prepared(images);
        java.util.stream.IntStream.range(0, images.size()).parallel().forEach(i -> {
            EdgeMap dense = EdgeMap.detect(images.get(i), 3f);
            p.candidates[i] = ScrewFinder.detect(images.get(i), i, dense);
            p.edges[i] = dense.subsample(24000);
        });
        return p;
    }

    /** prepare() in the background: the pose refinement leaves most cores idle. */
    static java.util.concurrent.Future<Prepared> prepareAsync(List<ScanFrame> frames) {
        List<ScanFrame> images = new ArrayList<>(frames);
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> prepare(images));
    }

    private static Prepared preparedFor(List<ScanFrame> frames, java.util.concurrent.Future<Prepared> prepared) {
        if (prepared != null) {
            try {
                Prepared p = prepared.get();
                if (p.matches(frames)) return p;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException | RuntimeException e) {
                // Recomputed below.
            }
        }
        return prepare(frames);
    }

    private static Measurement run(List<ScanFrame> frames, double screwDiameterMm, List<double[]> points, Tap tap,
            StringBuilder diag, java.util.concurrent.Future<Prepared> prepared) {
        if (frames.size() < 8) {
            return Measurement.failed("Zu wenige Bilder. Scanne erneut und schwenke langsam von einer Türseite zur anderen.", "");
        }
        if (!(screwDiameterMm > 0)) return Measurement.failed("Schraubenkopfdurchmesser fehlt.", "");
        // Synthetic tests: 1280 px wide frames keep errors below 0.3 mm, 960 px reach 0.6 mm, 640 px cannot find the screw.
        if (frames.get(0).width < MIN_FRAME_WIDTH) {
            return Measurement.failed(fmt("Die Kamera liefert nur %dx%d Bildpunkte; für eine millimetergenaue Messung sind mindestens 1280x720 nötig.",
                    frames.get(0).width, frames.get(0).height), "");
        }
        double[] g = gravity(frames);
        if (g == null) return Measurement.failed("Der Scan enthält keine Schwerkraftrichtung.", "");

        long tStart = System.nanoTime();
        // Per-frame edges and screw candidates are independent: use all cores (or take them from the prepared run).
        Prepared pre = preparedFor(frames, prepared);
        List<EdgeMap> edges = java.util.Arrays.asList(pre.edges);
        List<List<ScrewFinder.Candidate>> candidates = java.util.Arrays.asList(pre.candidates);
        int candidateCount = 0;
        for (List<ScrewFinder.Candidate> c : candidates) candidateCount += c.size();
        long tEdges = System.nanoTime();
        List<ScrewFinder.Track> tracks = ScrewFinder.track(frames, candidates, 4);
        diag.append(fmt("frames=%d circleCandidates=%d screwTracks=%d", frames.size(), candidateCount, tracks.size()));
        if (tracks.isEmpty()) {
            return Measurement.failed("Stulpschraube nicht gefunden. Halte das Handy beim Überstreichen des Stulps 25–35 cm entfernt.", diag.toString());
        }

        List<ScrewFit> screws = new ArrayList<>();
        for (ScrewFinder.Track t : tracks) {
            CylinderAnalyzer.Circle3 init = ScrewFinder.initialCircle(frames, t);
            List<ScanFrame> use = new ArrayList<>();
            for (ScrewFinder.Candidate c : t.observations()) use.add(frames.get(c.frame()));
            CircleFit.Result fit = CircleFit.refine(init, use, 96, new double[]{3, 2, 1.5, 1.5}, 4);
            if (fit == null) continue;
            double r = fit.circle().radius();
            diag.append(fmt(" | screw frames=%d r=%.2fmm rms=%.2fpx", t.observations().size(), r * 1000, fit.rmsPx()));
            if (r < 0.0025 || r > 0.0075 || fit.rmsPx() > 1.5) continue;
            screws.add(new ScrewFit(fit, t.observations().size()));
        }
        if (screws.isEmpty()) {
            return Measurement.failed("Stulpschraube nicht sicher erkannt. Scanne bei gutem Licht erneut.", diag.toString());
        }
        ScrewFit ref = screws.get(0);
        for (ScrewFit s : screws) if (s.observations() > ref.observations()) ref = s;
        double[] screwRef = ref.fit().circle().center();
        double[] mRaw = towardCameras(frames, screwRef, ref.fit().circle().normal());
        double[] plateN = PlatePlane.normal(points, screwRef, g);
        if (plateN != null) {
            plateN = towardCameras(frames, screwRef, plateN);
            double[] hs = Geo.unit(Geo.sub(mRaw, Geo.scale(g, Geo.dot(mRaw, g))));
            double[] hp = Geo.unit(Geo.sub(plateN, Geo.scale(g, Geo.dot(plateN, g))));
            double off = Geo.angleDeg(hs, hp);
            diag.append(fmt(" | plate plane vs screw %.1fdeg", off));
            if (off > PlatePlane.SWITCH_DEG) mRaw = plateN;
        }
        if (!AZ_SEARCH) return measure(frames, edges, screws, ref, screwRef, g, mRaw, screwDiameterMm, tap, diag, tStart, tEdges);
        // The screw head's normal can be several degrees off; turn the sweep direction to where round rims vote
        // strongest. Plates and square rosettes give no round rims, and there the strongest votes sat 12 degrees off
        // (synthetic scenes): measure along both directions and keep the one whose fitted faces agree with it.
        double[] base = mRaw;
        java.util.Map<Double, Double> tried = new java.util.HashMap<>();
        double bestAz = 0, bestScore = -1;
        // The azimuths of one round do not depend on each other: score them together (the sweeps of all of them keep
        // every core busy), then take them in order.
        List<Double> grid = new ArrayList<>();
        for (double az = -AZ_RANGE; az <= AZ_RANGE + 1e-9; az += AZ_STEP) grid.add(az);
        double[] gridScores = azimuthScores(frames, edges, screwRef, g, base, grid, tried);
        for (int i = 0; i < grid.size(); i++) {
            double s = gridScores[i];
            if (s > bestScore) { bestScore = s; bestAz = grid.get(i); }
        }
        for (double step : new double[]{AZ_STEP / 2, AZ_STEP / 4}) {
            double center = bestAz;
            List<Double> pair = List.of(center - step, center + step);
            double[] pairScores = azimuthScores(frames, edges, screwRef, g, base, pair, tried);
            for (int i = 0; i < pair.size(); i++) {
                double s = pairScores[i];
                if (s > bestScore) { bestScore = s; bestAz = pair.get(i); }
            }
        }
        double zero = tried.getOrDefault(0.0, -1.0);
        String search = fmt(" | axis search %+.2fdeg (%d sweeps, gain %.3f)", bestAz, tried.size(), zero > 0 ? bestScore / zero : Double.NaN);
        if (Math.abs(bestAz) < 1e-6) return measure(frames, edges, screws, ref, screwRef, g, base, screwDiameterMm, tap, diag.append(search), tStart, tEdges);
        double[] turned = Geo.mul(Geo.axisAngle(g, Geo.rad(bestAz)), base);
        StringBuilder diagKept = new StringBuilder(diag), diagTurned = new StringBuilder(diag);
        Measurement kept, turn;
        if (debug == null) {
            // Independent: measure along the turned direction in the background meanwhile.
            final List<EdgeMap> sweepEdges = edges;
            final ScrewFit refFit = ref;
            java.util.concurrent.CompletableFuture<Measurement> other = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> measure(frames, sweepEdges, screws, refFit, screwRef, g, turned, screwDiameterMm, tap, diagTurned, tStart, tEdges));
            kept = measure(frames, edges, screws, ref, screwRef, g, base, screwDiameterMm, tap, diagKept, tStart, tEdges);
            turn = joined(other);
        } else {
            kept = measure(frames, edges, screws, ref, screwRef, g, base, screwDiameterMm, tap, diagKept, tStart, tEdges);
            turn = measure(frames, edges, screws, ref, screwRef, g, turned, screwDiameterMm, tap, diagTurned, tStart, tEdges);
        }
        double pKept = axisPenalty(kept, g, base), pTurn = axisPenalty(turn, g, turned);
        boolean useTurn = pTurn < pKept;
        if (debug != null) debug.printf(Locale.ROOT, "azsearch %+.2f gain %.3f penalty kept %.2f turned %.2f -> %s%n", bestAz,
                zero > 0 ? bestScore / zero : Double.NaN, pKept, pTurn, useTurn ? "turned" : "kept");
        Measurement m = useTurn ? turn : kept;
        String note = search + fmt(" %s (penalty kept %.2f turned %.2f)", useTurn ? "used" : "rejected", pKept, pTurn);
        diag.setLength(0);
        diag.append(useTurn ? diagTurned : diagKept);
        return m.withDiagnostics(m.diagnostics() + note);
    }

    /** The value of a background task; its own exception (not a wrapper) when it failed. */
    private static <T> T joined(java.util.concurrent.CompletableFuture<T> task) {
        try {
            return task.join();
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error err) throw err;
            throw e;
        }
    }

    /**
     * How poorly a measurement agrees with the sweep direction it was found along: the horizontal angle (degrees)
     * between the fitted axis and that direction, plus 10 for doubts and 5 per side without a value.
     */
    private static double axisPenalty(Measurement m, double[] g, double[] mUsed) {
        if (m.axis() == null) return 1e9;
        double[] n0 = Geo.unit(Geo.cross(g, mUsed));
        double[] a = Geo.unit(Geo.sub(m.axis(), Geo.scale(g, Geo.dot(m.axis(), g))));
        double ang = Geo.deg(StrictMath.acos(Math.min(1, Math.abs(Geo.dot(a, n0)))));
        int found = (Double.isFinite(m.leftMm()) ? 1 : 0) + (Double.isFinite(m.rightMm()) ? 1 : 0);
        return (m.ok() ? 0 : 10) + 5 * (2 - found) + ang;
    }

    /** Everything after the sweep direction: rosettes or plates on both sides, axis, zero screw, lengths. */
    private static Measurement measure(List<ScanFrame> frames, List<EdgeMap> edges, List<ScrewFit> screws, ScrewFit ref,
            double[] screwRef, double[] g, double[] mRaw, double screwDiameterMm, Tap tap, StringBuilder diag,
            long tStart, long tEdges) {
        double[] n0 = Geo.unit(Geo.cross(g, mRaw));
        double[] m0 = Geo.unit(Geo.cross(n0, g));
        double[] up0 = Geo.cross(m0, n0);

        long tScrews = System.nanoTime();
        // Rosette candidates on both sides.
        RosetteFinder.Track[] chosen = new RosetteFinder.Track[2];
        List<List<RosetteFinder.Track>> sideTracks = new ArrayList<>();
        List<List<Integer>> sideUse = new ArrayList<>();
        for (int side = -1; side <= 1; side += 2) {
            List<Integer> use = RosetteFinder.sideFrames(frames, screwRef, n0, m0, side);
            sideUse.add(use);
            if (use.size() < 3) {
                // Too few views of this side: no value there; the other side may still be measured.
                sideTracks.add(new ArrayList<>());
                diag.append(fmt(" | %s sideFrames=%d", side < 0 ? "left" : "right", use.size()));
                continue;
            }
            List<RosetteFinder.Peak> peaks = RosetteFinder.sweep(frames, edges, use, screwRef, n0, up0, m0, side, 6000);
            List<RosetteFinder.Track> grouped = RosetteFinder.group(peaks);
            sideTracks.add(grouped);
            if (debug != null) {
                debug.printf(Locale.ROOT, "side %d frames=%d peaks=%d tracks=%d%n", side, use.size(), peaks.size(), grouped.size());
                for (int i = 0; i < Math.min(8, grouped.size()); i++) {
                    RosetteFinder.Track t = grouped.get(i);
                    StringBuilder sb = new StringBuilder();
                    for (RosetteFinder.Peak p : t.peaks) sb.append(String.format(Locale.ROOT, " %.0f:%.0f", p.s(), p.score()));
                    debug.printf(Locale.ROOT, "  b=%.1f c=%.1f r=%.1f max=%.0f |%s%n", t.b, t.c, t.r, t.max, sb);
                }
            }
        }
        long tSweep = System.nanoTime();
        // Heights of the faceplate screws along up0 (gravity up) relative to the reference screw, mm. The cylinder axis
        // lies AXIS_ABOVE_MIN..MAX above the fixing screw; a lever-handle rosette pair (72-92 mm above the cylinder)
        // fails this gate, so it can never be measured instead of the cylinder.
        double[] screwB = new double[screws.size()];
        for (int k = 0; k < screws.size(); k++) {
            screwB[k] = Geo.dot(Geo.sub(screws.get(k).fit().circle().center(), screwRef), up0) * 1000;
        }

        if (debug != null) {
            StringBuilder sbB = new StringBuilder();
            for (double b : screwB) sbB.append(fmt(" %.1f", b));
            debug.printf(Locale.ROOT, "axes n0=%.5f,%.5f,%.5f screwB=%s screwRef=%.6f,%.6f,%.6f g=%.5f,%.5f,%.5f%n", n0[0], n0[1], n0[2], sbB,
                    screwRef[0], screwRef[1], screwRef[2], g[0], g[1], g[2]);
        }
        // 1) Round rosettes on both sides on one gated axis.
        List<RosetteFinder.Track[]> pairs = new ArrayList<>();
        for (RosetteFinder.Track l : strong(sideTracks.get(0))) {
            for (RosetteFinder.Track r : strong(sideTracks.get(1))) {
                if (Math.abs(l.b - r.b) <= 6 && Math.abs(l.c - r.c) <= 6 && gated(0.5 * (l.b + r.b), screwB)) {
                    pairs.add(new RosetteFinder.Track[]{l, r});
                }
            }
        }
        pairs.sort((x, y) -> Double.compare(y[0].max + y[1].max, x[0].max + x[1].max));
        if (!pairs.isEmpty()) {
            RosetteFinder.Track[] pick = pairs.get(0);
            double top = pick[0].max + pick[1].max;
            for (RosetteFinder.Track[] a : pairs) {
                double db = 0.5 * (pick[0].b + pick[1].b) - 0.5 * (a[0].b + a[1].b);
                if (a[0].max + a[1].max >= 0.5 * top && db > 30) pick = a;
            }
            chosen[0] = pick[0];
            chosen[1] = pick[1];
            diag.append(fmt(" | rosettePairs=%d axisB=%.1f", pairs.size(), 0.5 * (pick[0].b + pick[1].b)));
        }

        // 2) Per side: the chosen rosette, else an escutcheon or square rosette (straight vertical rims), else a
        //    single gated round rosette.
        boolean[] missing = new boolean[2];
        Circle3[] faces = new Circle3[2];
        boolean[] plate = new boolean[2];
        PlateFinder.Lines[] plateLines = new PlateFinder.Lines[2];
        double[] faceRms = new double[2], faceSigN = new double[2];
        // Best round fit of a side that failed the gates: shown as an uncertain value instead of none.
        Circle3[] weak = new Circle3[2];
        double[] weakRms = new double[2], weakSigN = new double[2];
        for (int k = 0; k < 2; k++) {
            int side = k == 0 ? -1 : 1;
            if (sideUse.get(k).size() < 3) {
                missing[k] = true;
                continue;
            }
            List<ScanFrame> sideFrameList = new ArrayList<>();
            for (int i : sideUse.get(k)) sideFrameList.add(frames.get(i));
            RosetteFinder.Track rt = chosen[k];
            if (rt == null) {
                for (RosetteFinder.Track t : strong(sideTracks.get(k))) {
                    if (gated(t.b, screwB) && (rt == null || t.max > rt.max)) rt = t;
                }
            }
            // Round rosette first; it must cover most of its rim with a tight fit, else straight rims (plate).
            String rosetteNote = "none";
            if (rt != null) {
                RosetteFinder.Track merged = new RosetteFinder.Track();
                for (RosetteFinder.Track t : sideTracks.get(k)) {
                    if (Math.abs(t.b - rt.b) < 6 && Math.abs(t.c - rt.c) < 6 && Math.abs(t.r - rt.r) < 3) {
                        for (RosetteFinder.Peak p : t.peaks) merged.add(p);
                    }
                }
                RosetteFinder.Peak outer = RosetteFinder.outerPeak(merged, side);
                Circle3 c0 = outer == null ? null : RosetteFinder.toCircle(outer.s(), merged.b, merged.c, merged.r, screwRef, n0, up0, m0, side);
                List<ScanFrame> fitFrames = c0 == null ? List.of() : faceFrames(frames, sideUse.get(k), c0);
                CircleFit.Result fit = null;
                if (fitFrames.size() >= 3) {
                    c0 = fineSearch(c0, fitFrames, n0, side);
                    fit = CircleFit.refine(c0, fitFrames, 180, new double[]{6, 4, 3, 2.5, 2.5}, 3, 0.0008);
                }
                double coverage = fit == null ? 0 : fit.used() / (180.0 * Math.max(1, fit.frames()));
                if (fit != null && debug != null) {
                    StringBuilder ids = new StringBuilder();
                    for (ScanFrame f : fitFrames) ids.append(ids.length() == 0 ? "" : ",").append(f.index);
                    double[] cc = fit.circle().center(), nn = fit.circle().normal();
                    debug.printf(Locale.ROOT, "rosettefit %d %.7f %.7f %.7f %.7f %.7f %.7f %.7f %s%n", side, cc[0], cc[1], cc[2],
                            nn[0], nn[1], nn[2], fit.circle().radius(), ids);
                }
                if (fit != null) {
                    rosetteNote = fmt("s0=%.1f r=%.2fmm frames=%d used=%d cover=%.2f rms=%.2fpx sigN=%.2fdeg", outer.s(),
                            fit.circle().radius() * 1000, fit.frames(), fit.used(), coverage, fit.rmsPx(), fit.sigmaNormalDeg());
                }
                // Gates in pixels were tuned at REFERENCE_FX_PX; edge blur and pose error grow with the focal length.
                double maxRms = fit == null ? 0 : ROSETTE_MAX_RMS * Math.max(1, fitFrames.get(0).fx / REFERENCE_FX_PX);
                double contrast = fit == null || coverage < ROSETTE_MIN_COVERAGE || fit.rmsPx() > maxRms ? 0
                        : rimContrast(fit.circle(), fitFrames);
                if (fit != null) rosetteNote += fmt(" contrast=%.2f", contrast);
                if (fit != null && coverage >= ROSETTE_MIN_COVERAGE && fit.rmsPx() <= maxRms && contrast >= ROSETTE_MIN_CONTRAST) {
                    faces[k] = fit.circle();
                    faceRms[k] = fit.rmsPx();
                    faceSigN[k] = fit.sigmaNormalDeg();
                    diag.append(" | ").append(side < 0 ? "left" : "right").append(" rosette ").append(rosetteNote);
                    continue;
                }
                if (fit != null) {
                    weak[k] = fit.circle();
                    weakRms[k] = fit.rmsPx();
                    weakSigN[k] = fit.sigmaNormalDeg();
                }
            }
            List<PlateFinder.Lines> profile = PlateFinder.sweep(frames, edges, sideUse.get(k), screwRef, n0, up0, m0, side);
            PlateFinder.Lines pl = PlateFinder.outer(profile);
            if (pl != null && !plateGated(pl, screwB)) pl = null;
            if (debug != null) {
                StringBuilder sb = new StringBuilder();
                for (PlateFinder.Lines x : profile) {
                    if (x != null) sb.append(String.format(Locale.ROOT, " %.0f:%.0f(%.0f/%.0f)", x.s(), x.score(), x.c1(), x.c2()));
                }
                debug.printf(Locale.ROOT, "plate side %d:%s%n", side, sb);
            }
            PlateFinder.Plate fit = pl == null ? null : PlateFinder.refine(pl, sideFrameList, screwRef, n0, up0, m0, side, null);
            if (fit != null && (fit.used() < PLATE_MIN_USED || fit.frames() < PLATE_MIN_FRAMES)) {
                // A few short straight edges (a door gap, a round rosette seen at an angle) are no plate.
                rosetteNote += fmt(" weakPlate used=%d frames=%d", fit.used(), fit.frames());
                fit = null;
            }
            if (fit == null) {
                diag.append(" | ").append(side < 0 ? "left" : "right").append(" rejected rosette ").append(rosetteNote);
                missing[k] = true;
                continue;
            }
            plate[k] = true;
            plateLines[k] = new PlateFinder.Lines(fit.sMm(), fit.c1(), fit.c2(), fit.bLo() - 4, fit.bHi() + 4, pl.score());
            faces[k] = new Circle3(fit.point(), fit.normal(), fit.halfWidthMm() / 1000);
            faceRms[k] = fit.rmsPx();
            faceSigN[k] = fit.sigmaNormalDeg();
            diag.append(fmt(" | %s plate s0=%.1f s=%.2f width=%.1fmm b=%.0f..%.0f frames=%d used=%d rms=%.2fpx sigN=%.2fdeg (rosette %s)",
                    side < 0 ? "left" : "right", pl.s(), fit.sMm(), 2 * fit.halfWidthMm(), fit.bLo(), fit.bHi(),
                    fit.frames(), fit.used(), fit.rmsPx(), fit.sigmaNormalDeg(), rosetteNote));
        }

        // A side that failed the gates keeps its best round fit as an uncertain value (with one side alone the
        // strongest circle there was the wrong object in synthetic scans, up to 12 mm off): a value with its doubt
        // is shown instead of none. Each doubt below goes into the failure text; ok means no doubt.
        List<String> unsure = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            if (!missing[k]) continue;
            String where = k == 0 ? "Linke" : "Rechte";
            if (weak[k] != null) {
                faces[k] = weak[k];
                faceRms[k] = weakRms[k];
                faceSigN[k] = weakSigN[k];
                unsure.add(where + " Rosette unsicher erkannt.");
            } else {
                unsure.add(where + " Rosette nicht gefunden.");
            }
        }
        if (faces[0] == null && faces[1] == null) {
            return Measurement.failed("Rosetten auf beiden Türseiten nicht gefunden. Scanne erneut und schwenke ganz nach links und ganz nach rechts.", diag.toString());
        }
        long tFaces = System.nanoTime();
        // Axis: face normals (both pointing right), plus the line through both rim centres when both are round.
        // The formal normal sigma ignores systematic errors (a knob hiding part of the rim, a chamfer); inflate it
        // with the fit rms so a clean, well-covered rim dominates.
        double[] axis;
        double faceAngle = Double.NaN;
        if (faces[0] != null && faces[1] != null) {
            double[] nl = orient(faces[0].normal(), n0), nr = orient(faces[1].normal(), n0);
            double sl = Geo.rad(Math.max(0.05, finite(faceSigN[0], 1)) * Math.max(1, faceRms[0] / 0.15));
            double sr = Geo.rad(Math.max(0.05, finite(faceSigN[1], 1)) * Math.max(1, faceRms[1] / 0.15));
            double[] axisSum = Geo.add(Geo.scale(nl, 1 / (sl * sl)), Geo.scale(nr, 1 / (sr * sr)));
            double[] line = Geo.sub(faces[1].center(), faces[0].center());
            if (!plate[0] && !plate[1]) {
                double sLine = StrictMath.atan(0.001 / Math.max(Geo.norm(line), 1e-3));
                axisSum = Geo.add(axisSum, Geo.scale(Geo.unit(line), 1 / (sLine * sLine)));
            }
            axis = Geo.unit(axisSum);
            double angleLR = Geo.angleDeg(nl, nr);
            faceAngle = angleLR;
            diag.append(fmt(" | angle(nL,nR)=%.2fdeg angle(axis,line)=%.2fdeg", angleLR, Geo.angleDeg(axis, line)));
            if (angleLR > MAX_FACE_ANGLE_DEG) unsure.add(notParallel(angleLR));
        } else {
            axis = orient((faces[0] != null ? faces[0] : faces[1]).normal(), n0);
            diag.append(fmt(" | axis from one side, angle(axis,n0)=%.2fdeg", Geo.angleDeg(axis, n0)));
        }
        // Both faces are parallel to the door: refit with the common normal so a tilted single-side fit cannot shift
        // its face along the axis.
        for (int k = 0; k < 2; k++) {
            if (faces[k] == null) continue;
            int side = k == 0 ? -1 : 1;
            double[] nk = Geo.scale(axis, Geo.dot(axis, faces[k].normal()) < 0 ? -1 : 1);
            if (plate[k]) {
                List<ScanFrame> sideFrameList = new ArrayList<>();
                for (int i : sideUse.get(k)) sideFrameList.add(frames.get(i));
                PlateFinder.Plate fixed = PlateFinder.refine(plateLines[k], sideFrameList, screwRef, n0, up0, m0, side, axis);
                if (fixed != null) {
                    diag.append(fmt(" | %s fixed shift=%.3fmm rms=%.2fpx", k == 0 ? "left" : "right",
                            Geo.dot(axis, Geo.sub(fixed.point(), faces[k].center())) * 1000, fixed.rmsPx()));
                    faces[k] = new Circle3(fixed.point(), nk, fixed.halfWidthMm() / 1000);
                }
                continue;
            }
            Circle3 seed = new Circle3(faces[k].center(), nk, faces[k].radius());
            List<ScanFrame> ff = faceFrames(frames, sideUse.get(k), seed);
            CircleFit.Result fixed = ff.size() < 3 ? null : CircleFit.refine(seed, ff, 180, new double[]{3, 2.5, 2.5}, 3, 0.0008, true);
            if (fixed != null) {
                diag.append(fmt(" | %s fixed shift=%.3fmm rms=%.2fpx", k == 0 ? "left" : "right",
                        Geo.dot(axis, Geo.sub(fixed.circle().center(), faces[k].center())) * 1000, fixed.rmsPx()));
                faces[k] = fixed.circle();
            }
        }

        // A fitting ends at its outermost round edge. A second rim of the same size further out means the fit took its
        // foot on the door: on a real door a stepped security rosette was fitted at its foot (16.6 mm from the screw),
        // and its top edge 14 mm further out had rim contrast 1.8-2.1 (per-side or common axis). From 6 mm out, correct
        // fits stay at or under 1.16 (that door's left rosette, the accepted rosettes of two demo-lock scans, all
        // synthetic scenes); at 4 mm a correct fit's own chamfer reached 1.56. No value for such a side rather than one
        // short by the step.
        boolean[] stepped = new boolean[2];
        for (int k = 0; k < 2; k++) {
            if (plate[k] || faces[k] == null) continue;
            double[] out = Geo.scale(axis, k == 0 ? -1 : 1);
            List<ScanFrame> seen = new ArrayList<>();
            for (ScanFrame f : frames) if (Geo.dot(out, Geo.sub(f.center(), faces[k].center())) > OUTER_RIM_VIEW_M) seen.add(f);
            double best = 0;
            int bestMm = 0;
            // The offsets are independent: all at once, compared in order as before.
            int nMm = (OUTER_RIM_TO_MM - OUTER_RIM_FROM_MM) / 2 + 1;
            Circle3 face = faces[k];
            double[] contrasts = new double[nMm];
            java.util.stream.IntStream.range(0, nMm).parallel().forEach(z -> {
                int mm = OUTER_RIM_FROM_MM + 2 * z;
                Circle3 c = new Circle3(Geo.add(face.center(), Geo.scale(out, mm / 1000.0)), face.normal(), face.radius());
                contrasts[z] = rimContrast(c, seen);
            });
            for (int z = 0; z < nMm; z++) {
                int mm = OUTER_RIM_FROM_MM + 2 * z;
                double contrast = contrasts[z];
                if (contrast > best) {
                    best = contrast;
                    bestMm = mm;
                }
            }
            diag.append(fmt(" | %s outerRim max=%.2f at +%dmm", k == 0 ? "left" : "right", best, bestMm));
            stepped[k] = best >= OUTER_RIM_MIN_CONTRAST;
        }
        if (stepped[0] || stepped[1]) {
            String where = stepped[0] && stepped[1] ? "Auf beiden Seiten" : stepped[0] ? "Links" : "Rechts";
            unsure.add(where + " hat der Beschlag eine Stufe oder Kappe: der Wert kann zu kurz sein.");
        }

        // A cap on the rosette (a raised part of any outline, e.g. the oval emergency-release cap of a bathroom set) is
        // the outer face. Edges of all side views, cast onto a plane beyond the face, meet in one outline only at the
        // height of a real edge. The outermost wide outline (at least CAP_MIN_WIDTH_MM across, inside the rosette, and
        // clearly above its surroundings in the profile) counts as a cap when it lies at most CAP_MAX_MM out; a wide outline further out is a knob, and a narrow one a
        // profile cylinder or a thumb turn: then the face stays.
        long tCap = System.nanoTime();
        if (CAP_SEARCH) {
            for (int k = 0; k < 2; k++) {
                if (plate[k] || faces[k] == null) continue;
                double[] out = Geo.scale(axis, k == 0 ? -1 : 1);
                double cap = capOffsetMm(frames, edges, sideUse.get(k), faces[k], out, k == 0 ? "left" : "right", diag);
                if (cap > 0) faces[k] = new Circle3(Geo.add(faces[k].center(), Geo.scale(out, cap / 1000)), faces[k].normal(),
                        faces[k].radius());
            }
        }

        long capNs = System.nanoTime() - tCap;

        // Reference screw: below the cylinder axis by the gate, and of all such screws the one whose ARCore-scale head
        // size is closest to the entered diameter (other faceplate screws may be smaller or larger).
        double axisB = Double.NaN, plateLo = -1e9, plateHi = 1e9;
        int round = 0;
        for (int k = 0; k < 2; k++) {
            if (faces[k] == null) continue;
            if (!plate[k]) {
                double b = Geo.dot(Geo.sub(faces[k].center(), screwRef), up0) * 1000;
                axisB = round == 0 ? b : 0.5 * (axisB + b);
                round++;
            } else {
                plateLo = Math.max(plateLo, plateLines[k].bLo());
                plateHi = Math.min(plateHi, plateLines[k].bHi());
            }
        }
        ScrewFit screw = null;
        double bestKey = Double.MAX_VALUE;
        for (int k = 0; k < screws.size(); k++) {
            boolean ok = round > 0 ? axisB - screwB[k] >= AXIS_ABOVE_MIN && axisB - screwB[k] <= AXIS_ABOVE_MAX
                    : screwB[k] >= plateLo - AXIS_ABOVE_MAX && screwB[k] <= plateHi - AXIS_ABOVE_MIN;
            if (!ok) continue;
            double key = Math.abs(2000 * screws.get(k).fit().circle().radius() - screwDiameterMm) / screwDiameterMm;
            if (key < bestKey) {
                bestKey = key;
                screw = screws.get(k);
            }
        }
        if (tap != null) {
            ScrewFit tapped = null;
            double bestRay = TAP_MAX_M;
            for (ScrewFit s : screws) {
                double d = rayDistance(tap, s.fit().circle().center());
                if (d < bestRay) {
                    bestRay = d;
                    tapped = s;
                }
            }
            if (tapped != null) {
                diag.append(fmt(" | zero screw from tap %.1fmm%s", bestRay * 1000, tapped == screw ? "" : " (overrides size choice)"));
                screw = tapped;
            } else {
                diag.append(" | tap matched no screw");
            }
        }
        if (screw == null) {
            screw = ref;
            unsure.add("Stulpschraube unter dem Zylinder nicht sicher erkannt.");
        }
        double[] sc = screw.fit().circle().center();
        if (debug != null) {
            double[] fc = (faces[0] != null ? faces[0] : faces[1]).center();
            for (ScrewFit s : screws) {
                double[] d = Geo.sub(s.fit().circle().center(), sc), dA = Geo.sub(s.fit().circle().center(), fc);
                double below = Geo.dot(Geo.sub(fc, s.fit().circle().center()), up0) * 1000;
                debug.printf(Locale.ROOT, "screwlist %s r=%.2f rms=%.2f obs=%d axial=%+.2f depth=%+.2f belowAxis=%.1f distAxis=%.1f ray=%.1f at %.5f %.5f %.5f%n",
                        s == screw ? "ZERO" : "-", s.fit().circle().radius() * 1000, s.fit().rmsPx(), s.observations(),
                        Geo.dot(d, axis) * 1000, Geo.dot(d, m0) * 1000, below, Geo.norm(Geo.sub(dA, Geo.scale(axis, Geo.dot(dA, axis)))) * 1000,
                        tap == null ? Double.NaN : rayDistance(tap, s.fit().circle().center()) * 1000,
                        s.fit().circle().center()[0], s.fit().circle().center()[1], s.fit().circle().center()[2]);
            }
        }
        double[] toScrew = Geo.sub(sc, (faces[0] != null ? faces[0] : faces[1]).center());
        double screwAxisDist = Geo.norm(Geo.sub(toScrew, Geo.scale(axis, Geo.dot(toScrew, axis))));
        double arLeft = faces[0] == null ? Double.NaN : Geo.dot(axis, Geo.sub(sc, faces[0].center())) * 1000;
        double arRight = faces[1] == null ? Double.NaN : Geo.dot(axis, Geo.sub(faces[1].center(), sc)) * 1000;
        // Lengths keep ARCore's metric scale. The screw head (fixed 9.2 mm) only confirms that the right screw is the
        // zero point: its fitted size scattered 0.93 to 1.06 of the true one over five scans of one door, which put the
        // left value between 33.2 and 36.0 mm, while ARCore's scale kept it between 33.7 and 35.8 mm (COLMAP poses).
        double headRatio = screwDiameterMm / (2000 * screw.fit().circle().radius());
        diag.append(fmt(" | screwAxisDist=%.1fmm head=%.2fmm ratio=%.4f arcore=%.2f/%.2f", screwAxisDist * 1000,
                2000 * screw.fit().circle().radius(), headRatio, arLeft, arRight));
        long tEnd = System.nanoTime();
        diag.append(fmt(" | ms edges=%d screws=%d sweep=%d faces=%d refit=%d cap=%d", (tEdges - tStart) / 1000000,
                (tScrews - tEdges) / 1000000, (tSweep - tScrews) / 1000000, (tFaces - tSweep) / 1000000, (tEnd - tFaces) / 1000000,
                capNs / 1000000));
        if (headRatio < MIN_SCALE || headRatio > MAX_SCALE) {
            unsure.add(String.format(Locale.GERMAN, "Der Nullpunkt-Schraubenkopf misst %.1f mm statt %.1f mm: vermutlich die falsche Schraube. Tippe die Stulpschraube an.",
                    2000 * screw.fit().circle().radius(), screwDiameterMm));
        }
        double scale = 1;
        double left = arLeft, right = arRight;
        if (outside(left) || outside(right)) unsure.add("Maße unplausibel.");
        int overview = overviewFrame(frames, m0, sc, faces);
        return new Measurement(unsure.isEmpty(), unsure.isEmpty() ? null : String.join(" ", unsure), left, right,
                arLeft, arRight, scale, screw.fit().circle(), faces[0], faces[1], axis, overview, diag.toString(), faceAngle);
    }

    /** Cylinder axis height above the fixing screw (gravity up), mm. */
    static final double AXIS_ABOVE_MIN = 8, AXIS_ABOVE_MAX = 75;
    static final int MIN_FRAME_WIDTH = 1200;
    /** A real round rosette shows most of its rim (a knob hides some); spurious circles from straight plate rims do not. */
    static final double ROSETTE_MIN_COVERAGE = 0.4, ROSETTE_MAX_RMS = 1.0;
    /** Focal length (px) the pixel gates were tuned at: synthetic 1280 px frames. */
    static final double REFERENCE_FX_PX = 986;
    /**
     * Edge strength on the fitted rim over the strength 2 and 3.5 mm beside it (medians). Real rims: 2.4 to 10 (real
     * scans 3.8 and 4.6); circles fitted to noise or to a square rosette's sides: 1.0 to 1.7.
     */
    static final double ROSETTE_MIN_CONTRAST = 2.0;
    /** A plate needs long straight rims in many frames (real plates: 400+ points in 13+ frames; false ones 45 / 5). */
    static final int PLATE_MIN_USED = 150, PLATE_MIN_FRAMES = 6;
    /**
     * Screw head size measured by ARCore over the entered one. ARCore's scale error is a few per cent; beyond this
     * the wrong screw was taken as reference (8 mm screw for 9.2 mm: 1.13 gave lengths 3.6 mm too long).
     */
    static final double MIN_SCALE = 0.90, MAX_SCALE = 1.10;
    /** The tapped screw: the fitted head centre nearest to the tap ray, at most this far from it (metres). */
    static final double TAP_MAX_M = 0.008;
    /** Both fittings sit on the parallel door faces: beyond this the fits disagree (also counts against the sweep direction). */
    static final double MAX_FACE_ANGLE_DEG = 3;
    /**
     * From here the values are shown as uncertain. Eight accepted scans of one door: six between 0.0 and 1.3 degrees, and
     * the two above (1.7 and 2.1) were the furthest off on the left (4 and 5 mm against a folding rule).
     */
    static final double WARN_FACE_ANGLE_DEG = 1.5;
    static boolean CAP_SEARCH = true;
    static final double CAP_FROM_MM = 3, CAP_TO_MM = 60, CAP_STEP_MM = 0.5, CAP_MAX_MM = 16, CAP_CELL_MM = 0.75;
    static final double CAP_MIN_WIDTH_MM = 22;
    static final int CAP_MIN_CELLS = 40;
    /**
     * A cap outline has to stand out of the profile by this many cells and this share of its own count (see
     * prominence). Last-bit differences between runtimes moved counts by up to 1.6 per cent and made ripples of 1 to 11
     * cells on a slope (0.2 to 1.3 per cent); the caps of the scans rise by 3.4 per cent (ZIP 204124) and more.
     */
    static final double CAP_MIN_RISE_CELLS = 8, CAP_MIN_RISE_SHARE = 0.025;

    /**
     * Offset (mm, along out) of a cap on the face, or 0. Per plane offset d: every side view's edges inside the rosette
     * are cast onto the plane; a cell counts when at least a third of the views (3 or more) have an edge in it.
     */
    private static double capOffsetMm(List<ScanFrame> frames, List<EdgeMap> edges, List<Integer> use, Circle3 face,
            double[] out, String name, StringBuilder diag) {
        double[] n = Geo.unit(out);
        double[] e1 = Geo.unit(Geo.cross(n, Math.abs(n[0]) < 0.9 ? new double[]{1, 0, 0} : new double[]{0, 1, 0}));
        double[] e2 = Geo.cross(n, e1);
        double rMax = face.radius() * 1000 - 1;
        int cells = (int) Math.ceil(2 * rMax / CAP_CELL_MM);
        double nx = n[0], ny = n[1], nz = n[2];
        double ax = e1[0], ay = e1[1], az = e1[2], bx = e2[0], by = e2[1], bz = e2[2];
        // Rays per view, once, as ScanFrame.ray and Geo.dot written out (the same operations in the same order, so
        // the same values, without temporary arrays); flat {x, y, z, dot(ray, n)}. Rays the plane test below would
        // skip at every offset (it does not depend on the plane) are left out.
        List<double[]> origins = new ArrayList<>();
        List<double[]> rays = new ArrayList<>();
        for (int fi : use) {
            ScanFrame f = frames.get(fi);
            EdgeMap e = edges.get(fi);
            double[] o = f.center();
            if (Geo.dot(Geo.sub(o, face.center()), n) < 0.03) continue;
            double[] rm = f.rotation;
            double cx = f.cx, cy = f.cy, fx = f.fx, fy = f.fy;
            double[] r = new double[4 * e.count];
            int k = 0;
            for (int i = 0; i < e.count; i++) {
                double x = (e.u[i] - cx) / fx, y = -(e.v[i] - cy) / fy, z = -1;
                double d0 = rm[0] * x + rm[1] * y + rm[2] * z, d1 = rm[3] * x + rm[4] * y + rm[5] * z, d2 = rm[6] * x + rm[7] * y + rm[8] * z;
                double len = Math.sqrt(d0 * d0 + d1 * d1 + d2 * d2);
                if (!(len > 0)) throw new IllegalArgumentException("zero vector");
                double inv = 1 / len;
                d0 = d0 * inv;
                d1 = d1 * inv;
                d2 = d2 * inv;
                double dn = d0 * nx + d1 * ny + d2 * nz;
                if (dn > -1e-6) continue;
                r[k++] = d0;
                r[k++] = d1;
                r[k++] = d2;
                r[k++] = dn;
            }
            origins.add(o);
            rays.add(java.util.Arrays.copyOf(r, k));
        }
        int views = origins.size();
        if (views < 4) return 0;
        int need = Math.max(3, (int) Math.ceil(views / 3.0));
        // The same rays flat for Native.capCounts.
        double[] originsF = new double[3 * views];
        int[] start = new int[views + 1];
        for (int vi = 0; vi < views; vi++) {
            System.arraycopy(origins.get(vi), 0, originsF, 3 * vi, 3);
            start[vi + 1] = start[vi] + rays.get(vi).length;
        }
        double[] raysF = new double[start[views]];
        for (int vi = 0; vi < views; vi++) System.arraycopy(rays.get(vi), 0, raysF, start[vi], rays.get(vi).length);
        int steps = (int) Math.round((CAP_TO_MM - CAP_FROM_MM) / CAP_STEP_MM) + 1;
        double[] score = new double[steps], width = new double[steps];
        java.util.stream.IntStream.range(0, steps).parallel().forEach(s -> {
            double d = CAP_FROM_MM + s * CAP_STEP_MM;
            double[] p = Geo.add(face.center(), Geo.scale(n, d / 1000));
            double px = p[0], py = p[1], pz = p[2];
            int[] count = new int[cells * cells];
            if (!Native.AVAILABLE || Native.capCounts(new double[]{px, py, pz, nx, ny, nz, ax, ay, az, bx, by, bz, rMax,
                    CAP_CELL_MM}, views, originsF, raysF, start, cells, count) != 0) {
            java.util.Arrays.fill(count, 0);
            int[] last = new int[cells * cells];
            java.util.Arrays.fill(last, -1);
            for (int vi = 0; vi < views; vi++) {
                double[] o = origins.get(vi);
                double ox = o[0], oy = o[1], oz = o[2];
                double h = Geo.dot(Geo.sub(p, o), n);
                double[] r = rays.get(vi);
                for (int k = 0; k < r.length; k += 4) {
                    double t = h / r[k + 3];
                    if (t <= 0) continue;
                    // Geo.sub(Geo.add(o, Geo.scale(ray, t)), p) and Geo.dot written out.
                    double x0 = ox + r[k] * t - px, x1 = oy + r[k + 1] * t - py, x2 = oz + r[k + 2] * t - pz;
                    double a = (x0 * ax + x1 * ay + x2 * az) * 1000, b = (x0 * bx + x1 * by + x2 * bz) * 1000;
                    if (a * a + b * b > rMax * rMax) continue;
                    int ia = (int) ((a + rMax) / CAP_CELL_MM), ib = (int) ((b + rMax) / CAP_CELL_MM);
                    if (ia < 0 || ib < 0 || ia >= cells || ib >= cells) continue;
                    int c = ia * cells + ib;
                    if (last[c] == vi) continue;
                    last[c] = vi;
                    count[c]++;
                }
            }
            }
            // Strong cells and the outline's width across its narrow direction (5 to 95 percent).
            List<double[]> pts = new ArrayList<>();
            for (int c = 0; c < count.length; c++) {
                if (count[c] < need) continue;
                pts.add(new double[]{(c / cells + 0.5) * CAP_CELL_MM - rMax, (c % cells + 0.5) * CAP_CELL_MM - rMax});
            }
            score[s] = pts.size();
            width[s] = pts.size() < 3 ? 0 : narrowWidth(pts);
        });
        int outer = -1;
        for (int s = 0; s < steps; s++) {
            boolean peak = (s == 0 || score[s] >= score[s - 1]) && (s == steps - 1 || score[s] >= score[s + 1]);
            if (peak && score[s] >= CAP_MIN_CELLS && width[s] >= CAP_MIN_WIDTH_MM
                    && prominence(score, s) >= Math.max(CAP_MIN_RISE_CELLS, CAP_MIN_RISE_SHARE * score[s])) outer = s;
        }
        if (debug != null) {
            StringBuilder sb = new StringBuilder("cap " + name + " views=" + views + " need=" + need);
            for (int s = 0; s < steps; s += 2) sb.append(fmt(" %.0f:%d/%.0f", CAP_FROM_MM + s * CAP_STEP_MM, (int) score[s], width[s]));
            debug.println(sb);
        }
        if (outer < 0) return 0;
        double d = CAP_FROM_MM + outer * CAP_STEP_MM;
        // Sub-step peak from the neighbours.
        if (outer > 0 && outer < steps - 1) {
            double l = score[outer - 1], m = score[outer], r = score[outer + 1], den = l - 2 * m + r;
            if (den < 0) d += CAP_STEP_MM * 0.5 * (l - r) / den;
        }
        diag.append(fmt(" | %s cap %s at +%.1fmm (%d cells, rise %d, width %.0fmm)", name, d <= CAP_MAX_MM ? "used" : "knob",
                d, (int) score[outer], (int) prominence(score, outer), width[outer]));
        return d <= CAP_MAX_MM ? d : 0;
    }

    /**
     * How far peak s of the cap profile rises above its surroundings: its score minus the higher of the lowest scores
     * on the way to higher ground (or to the end of the profile) on either side; at an end of the profile only the
     * inner side counts. A ripple on a slope rises by a few cells (ZIP 20261221-134153: 3 cells decided between a cap
     * at 5.9 and at 6.8 mm), a real outline by dozens.
     */
    private static double prominence(double[] score, int s) {
        double lMin = score[s], rMin = score[s];
        for (int j = s - 1; j >= 0 && score[j] <= score[s]; j--) lMin = Math.min(lMin, score[j]);
        for (int k = s + 1; k < score.length && score[k] <= score[s]; k++) rMin = Math.min(rMin, score[k]);
        double base = s == 0 ? rMin : s == score.length - 1 ? lMin : Math.max(lMin, rMin);
        return score[s] - base;
    }

    /** Extent (mm) of the points across their principal direction, 5th to 95th percentile. */
    private static double narrowWidth(List<double[]> pts) {
        double ma = 0, mb = 0;
        for (double[] q : pts) { ma += q[0]; mb += q[1]; }
        ma /= pts.size();
        mb /= pts.size();
        double saa = 0, sab = 0, sbb = 0;
        for (double[] q : pts) {
            double a = q[0] - ma, b = q[1] - mb;
            saa += a * a; sab += a * b; sbb += b * b;
        }
        double ang = 0.5 * StrictMath.atan2(2 * sab, saa - sbb);
        double ca = -StrictMath.sin(ang), cb = StrictMath.cos(ang);   // minor direction
        double[] proj = new double[pts.size()];
        for (int i = 0; i < proj.length; i++) proj[i] = (pts.get(i)[0] - ma) * ca + (pts.get(i)[1] - mb) * cb;
        java.util.Arrays.sort(proj);
        return proj[(int) (0.95 * (proj.length - 1))] - proj[(int) (0.05 * (proj.length - 1))];
    }

    /** Outer rim check: rims of the face's size from 6 to 20 mm further out, seen from frames 2 cm or more outside. */
    static final int OUTER_RIM_FROM_MM = 6;
    static final int OUTER_RIM_TO_MM = 20;
    static final double OUTER_RIM_VIEW_M = 0.02;
    static final double OUTER_RIM_MIN_CONTRAST = 1.6;

    /** A known length outside 5..150 mm. */
    private static boolean outside(double mm) {
        return Double.isFinite(mm) && (mm < 5 || mm > 150);
    }

    private static boolean gated(double axisB, double[] screwB) {
        for (double b : screwB) if (axisB - b >= AXIS_ABOVE_MIN && axisB - b <= AXIS_ABOVE_MAX) return true;
        return false;
    }

    /** Rim edge strength over the strength beside the rim; see ROSETTE_MIN_CONTRAST. */
    static double rimContrast(Circle3 circle, List<ScanFrame> frames) {
        if (Native.AVAILABLE) {
            Native.Frames nf = Native.Frames.of(frames);
            double[] c = circle.center(), n = circle.normal(), out = new double[1];
            if (Native.rimContrast(nf.geo(), nf.wh(), nf.gray(), nf.n(), new double[]{c[0], c[1], c[2], n[0], n[1], n[2],
                    circle.radius()}, Native.trig(180), out) == 0) return out[0];
        }
        List<Double> rim = new ArrayList<>(), beside = new ArrayList<>();
        double[] offsets = {0, -0.002, 0.002, -0.0035, 0.0035};
        for (ScanFrame f : frames) {
            for (int k = 0; k < 180; k++) {
                double th = 2 * Math.PI * k / 180;
                for (double dr : offsets) {
                    double r = circle.radius() + dr;
                    double[] p = f.project(CircleFit.point(circle.center(), circle.normal(), r, th));
                    double[] q = f.project(CircleFit.point(circle.center(), circle.normal(), r, th + 1e-3));
                    if (p == null || q == null || !f.inside(p[0], p[1], 10)) continue;
                    double tu = q[0] - p[0], tv = q[1] - p[1], tl = StrictMath.hypot(tu, tv);
                    if (tl < 1e-9) continue;
                    // Strongest step within 0.5 mm (at least 1 px) across the rim.
                    double window = Math.max(1, 0.0005 * f.fx / p[2]);
                    double s = stepAcross(f, p[0], p[1], tv / tl, -tu / tl, window);
                    if (Double.isNaN(s)) continue;
                    (dr == 0 ? rim : beside).add(s);
                }
            }
        }
        if (rim.size() < 24 || beside.isEmpty()) return 0;
        return median(rim) / Math.max(0.5, median(beside));
    }

    private static double stepAcross(ScanFrame f, double u, double v, double nx, double ny, double window) {
        int half = (int) Math.ceil(window / 0.5) + 2;
        double[] profile = new double[2 * half + 1];
        for (int i = 0; i < profile.length; i++) {
            double t = (i - half) * 0.5;
            profile[i] = f.sample(u + t * nx, v + t * ny);
            if (Double.isNaN(profile[i])) return Double.NaN;
        }
        double best = 0;
        for (int i = 1; i < profile.length - 1; i++) {
            if (Math.abs((i - half) * 0.5) <= window) best = Math.max(best, Math.abs(profile[i + 1] - profile[i - 1]));
        }
        return best;
    }

    private static double median(List<Double> v) {
        List<Double> s = new ArrayList<>(v);
        Collections.sort(s);
        return s.get(s.size() / 2);
    }

    /** A plate must reach the height band above some screw where a cylinder can sit. */
    private static boolean plateGated(PlateFinder.Lines pl, double[] screwB) {
        for (double b : screwB) if (pl.bHi() >= b + AXIS_ABOVE_MIN && pl.bLo() <= b + AXIS_ABOVE_MAX) return true;
        return false;
    }

    private static List<RosetteFinder.Track> strong(List<RosetteFinder.Track> tracks) {
        double max = 0;
        for (RosetteFinder.Track t : tracks) max = Math.max(max, t.max);
        List<RosetteFinder.Track> out = new ArrayList<>();
        for (RosetteFinder.Track t : tracks) if (t.max >= 0.25 * max) out.add(t);
        return out;
    }

    /** Frames that see the rosette face from its outer side and not too obliquely. */
    private static List<ScanFrame> faceFrames(List<ScanFrame> frames, List<Integer> use, Circle3 c) {
        List<ScanFrame> out = new ArrayList<>();
        for (int i : use) {
            ScanFrame f = frames.get(i);
            double[] toCam = Geo.unit(Geo.sub(f.center(), c.center()));
            if (Geo.dot(toCam, c.normal()) < StrictMath.cos(Geo.rad(75))) continue;
            double[] q = f.project(c.center());
            if (q == null || !f.inside(q[0], q[1], 20)) continue;
            out.add(f);
        }
        return out;
    }

    /** Small search over axial position and radius maximising edge support, before the least-squares fit. */
    private static Circle3 fineSearch(Circle3 c0, List<ScanFrame> frames, double[] n0, int side) {
        List<Circle3> cand = new ArrayList<>();
        for (double ds = -2.5; ds <= 2.5 + 1e-9; ds += 0.25) {
            for (double dr = -2; dr <= 2 + 1e-9; dr += 0.5) {
                cand.add(new Circle3(Geo.add(c0.center(), Geo.scale(n0, side * ds / 1000)), c0.normal(), c0.radius() + dr / 1000));
            }
        }
        double[] scores = CircleFit.supportAll(cand, frames, 90);
        Circle3 best = c0;
        double bestScore = -1;
        for (int i = 0; i < cand.size(); i++) {
            if (scores[i] > bestScore) {
                bestScore = scores[i];
                best = cand.get(i);
            }
        }
        return best;
    }

    private static int overviewFrame(List<ScanFrame> frames, double[] m0, double[] screw, Circle3[] faces) {
        int best = -1;
        double bestDot = -2;
        for (int i = 0; i < frames.size(); i++) {
            ScanFrame f = frames.get(i);
            boolean ok = true;
            for (double[] p : new double[][]{screw, faces[0] == null ? null : faces[0].center(),
                    faces[1] == null ? null : faces[1].center()}) {
                if (p == null) continue;
                double[] q = f.project(p);
                if (q == null || !f.inside(q[0], q[1], 10)) {
                    ok = false;
                    break;
                }
            }
            double d = -Geo.dot(f.forward(), m0);
            if (ok && d > bestDot) {
                bestDot = d;
                best = i;
            }
        }
        return best >= 0 ? best : frames.size() / 2;
    }

    private static double[] gravity(List<ScanFrame> frames) {
        double[] sum = new double[3];
        int n = 0;
        for (ScanFrame f : frames) {
            if (f.up == null) continue;
            sum = Geo.add(sum, f.up);
            n++;
        }
        return n == 0 ? null : Geo.unit(sum);
    }

    static boolean AZ_SEARCH = true;
    static double AZ_RANGE = 15, AZ_STEP = 3;
    static int AZ_EDGES = 1500;

    /**
     * azimuthTotal per azimuth, cached by azimuth (rounded to 0.001 degrees); the uncached ones are computed in
     * parallel and cached in order.
     */
    private static double[] azimuthScores(List<ScanFrame> frames, List<EdgeMap> edges, double[] screw, double[] g,
            double[] m, List<Double> azs, java.util.Map<Double, Double> cache) {
        List<Double> todo = new ArrayList<>();
        java.util.Set<Double> queued = new java.util.HashSet<>();
        for (double az : azs) {
            double key = azimuthKey(az);
            if (!cache.containsKey(key) && queued.add(key)) todo.add(az);
        }
        double[] fresh = new double[todo.size()];
        java.util.stream.IntStream.range(0, todo.size()).parallel()
                .forEach(j -> fresh[j] = azimuthTotal(frames, edges, screw, g, m, todo.get(j)));
        for (int j = 0; j < todo.size(); j++) cache.put(azimuthKey(todo.get(j)), fresh[j]);
        double[] out = new double[azs.size()];
        for (int i = 0; i < out.length; i++) out[i] = cache.get(azimuthKey(azs.get(i)));
        return out;
    }

    private static double azimuthKey(double az) {
        return Math.round(az * 1000) / 1000.0;
    }

    /** Sum over both sides of the strongest rosette rim peak with the initial axis turned by az about gravity. */
    private static double azimuthTotal(List<ScanFrame> frames, List<EdgeMap> edges, double[] screw, double[] g,
            double[] m, double az) {
        double[] mm = Geo.mul(Geo.axisAngle(g, Geo.rad(az)), m);
        double[] n0 = Geo.unit(Geo.cross(g, mm));
        double[] m0 = Geo.unit(Geo.cross(n0, g));
        double[] up0 = Geo.cross(m0, n0);
        double total = 0;
        for (int side = -1; side <= 1; side += 2) {
            List<Integer> use = RosetteFinder.sideFrames(frames, screw, n0, m0, side);
            if (use.size() < 3) continue;
            total += RosetteFinder.strongest(frames, edges, use, screw, n0, up0, m0, side, AZ_EDGES);
        }
        return total;
    }


    private static double rayDistance(Tap tap, double[] p) {
        double[] v = Geo.sub(p, tap.origin());
        double t = Geo.dot(v, tap.direction());
        if (t <= 0) return Double.POSITIVE_INFINITY;
        return Geo.norm(Geo.sub(v, Geo.scale(tap.direction(), t)));
    }

    private static double[] towardCameras(List<ScanFrame> frames, double[] point, double[] normal) {
        double[] mean = new double[3];
        for (ScanFrame f : frames) mean = Geo.add(mean, Geo.unit(Geo.sub(f.center(), point)));
        return Geo.dot(mean, normal) >= 0 ? Geo.unit(normal) : Geo.scale(Geo.unit(normal), -1);
    }

    private static double[] orient(double[] v, double[] ref) {
        return Geo.dot(v, ref) >= 0 ? Geo.unit(v) : Geo.scale(Geo.unit(v), -1);
    }

    private static double finite(double v, double fallback) {
        return Double.isFinite(v) ? v : fallback;
    }

    private static String fmt(String f, Object... args) {
        return String.format(Locale.ROOT, f, args);
    }
}
