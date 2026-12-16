package dev.zylinderscan;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * Ray-casting renderer for a parametric lock scene modelled on the demo lock: blue painted door block,
 * stainless faceplate with Phillips screws, round stainless rosettes, Euro profile cylinder with a thumb-turn
 * knob on one side, lever-handle rosette above, dark base plate on a wooden table.
 *
 * Scene frame (millimetres): origin = centre of the faceplate screw head on the faceplate surface,
 * +X = cylinder axis towards the viewer's right, +Y = gravity up, +Z = faceplate outward normal.
 * Pixels are always rendered with the true camera. Frames are reported relative to an anchor = first camera
 * pose (like the app); pose, scale and intrinsics errors only change the reported ScanFrame geometry.
 *
 * Self-check: java -ea -cp DIR dev.zylinderscan.SyntheticScan [outDir] [width] [gamma]
 */
final class SyntheticScan {
    private SyntheticScan() {}

    /** Lock geometry in millimetres. */
    static final class Scene implements Cloneable {
        double doorThicknessMm = 40;
        double offsetMm = 0;            // door centre minus screw centre along X
        double leftThicknessMm = 9;     // rosette or escutcheon thickness on the left side
        double rightThicknessMm = 9;
        double axisYMm = 45;            // cylinder axis height above the screw centre
        double backsetMm = 35;          // cylinder axis depth behind the faceplate surface
        double rosetteRadiusMm = 26;
        double chamferMm = 0.4;         // 45 degree chamfer on the outer rosette rim
        double filletMm = 0;            // quarter-round outer rosette rim; replaces the chamfer when > 0
        double protrusionMm = 3;        // cylinder body beyond the rosette face
        double handleDistanceMm = 72;   // lever axis above the cylinder axis
        double screwDiameterMm = 9.2;   // reference screw at the origin
        double otherScrewDiameterMm = Double.NaN; // the other faceplate screws; NaN: same as screwDiameterMm
        double screwRimBandMm = 0.5;    // brighter outer band of the screw head
        boolean escutcheon;             // both sides: 45 x 200 mm rounded plates instead of rosettes
        boolean escutcheonLeft;         // plate on the left side only
        boolean escutcheonRight;        // plate on the right side only
        boolean squareRosette;          // 50 x 50 mm rosettes with 4 mm corner radius instead of round ones
        boolean knobLeft;
        boolean knobRight = true;

        double doorLeftX() { return -doorThicknessMm / 2 + offsetMm; }
        double doorRightX() { return doorThicknessMm / 2 + offsetMm; }
        double leftFaceX() { return doorLeftX() - leftThicknessMm; }
        double rightFaceX() { return doorRightX() + rightThicknessMm; }
        /** Ground truth: screw centre to the outer face along the axis. */
        double leftMm() { return -leftFaceX(); }
        double rightMm() { return rightFaceX(); }
        boolean escutcheonOn(int sign) { return escutcheon || (sign < 0 ? escutcheonLeft : escutcheonRight); }
        double otherScrewDiameter() { return Double.isNaN(otherScrewDiameterMm) ? screwDiameterMm : otherScrewDiameterMm; }
        /** Distance from the flat outer face to where the rosette rim starts to round off. */
        double rimInsetMm() { return filletMm > 0 ? filletMm : chamferMm; }

        private String fitting(int sign) {
            return escutcheonOn(sign) ? "plate" : squareRosette ? "square" : String.format(Locale.ROOT, "round r%.0f", rosetteRadiusMm);
        }

        Scene copy() {
            try {
                return (Scene) clone();
            } catch (CloneNotSupportedException e) {
                throw new AssertionError(e);
            }
        }

        String describe() {
            return String.format(Locale.ROOT, "T=%.0f offset=%.0f tL=%.0f tR=%.0f axisY=%.0f backset=%.0f left=%s right=%s "
                    + "rim=%s screws=%.1f/%.1f knob=%s",
                    doorThicknessMm, offsetMm, leftThicknessMm, rightThicknessMm, axisYMm, backsetMm, fitting(-1), fitting(1),
                    filletMm > 0 ? "fillet " + filletMm : "chamfer " + chamferMm, screwDiameterMm, otherScrewDiameter(),
                    knobLeft ? (knobRight ? "both" : "left") : (knobRight ? "right" : "none"));
        }
    }

    /** Camera path, image formation and errors of the reported geometry. */
    static final class Capture implements Cloneable {
        int width = 1920;
        int height = 1080;
        int frames = 40;
        long seed = 1;
        double focalFactor = 0.77;      // fx = fy = focalFactor * width
        double azimuthFromDeg = -70;    // negative: camera on the viewer's left
        double azimuthToDeg = 70;
        double radiusMinM = 0.22;
        double radiusMaxM = 0.32;
        double heightMm = 30;           // mean camera height above the look-at point
        double rollDeg = 5;
        // Errors of the reported geometry only.
        double poseRotationSigmaDeg;
        double poseTranslationSigmaMm;
        double scaleError = 1;          // reported translations are multiplied by this
        double focalError = 1;          // reported fx, fy are multiplied by this
        double principalErrorXPx;
        double principalErrorYPx;
        double upSigmaDeg;
        // Image formation.
        int supersample = 2;
        double blurSigmaPx = 0.6;
        double noiseDn = 1.5;
        double gamma = 2.2;             // output tone curve 255 * x^(1/gamma); 1 = linear
        int threads = Runtime.getRuntime().availableProcessors();

        Capture size(int w) {
            width = w;
            height = w * 9 / 16;
            return this;
        }

        Capture copy() {
            try {
                return (Capture) clone();
            } catch (CloneNotSupportedException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** True camera: rotation camera->scene (row-major), position in scene millimetres, true intrinsics. */
    record Cam(double[] rotation, double[] position, double fx, double fy, double cx, double cy, double azimuthDeg) {}

    /**
     * Rendered scan. Anchor-frame values (screwCenter, leftFaceCenter, rightFaceCenter) are as reported by the
     * frames: metres, global scale error included, per-frame noise excluded. axis is the unit +X direction
     * (towards the viewer's right), faceNormal the unit +Z direction, both in anchor coordinates.
     */
    record Result(List<ScanFrame> frames, double leftMm, double rightMm,
            double[] sceneToAnchorRotation, double[] sceneToAnchorTranslation, double scale,
            double[] screwCenter, double[] axis, double[] faceNormal, double[] up,
            double[] leftFaceCenter, double[] rightFaceCenter,
            Scene scene, Capture capture, List<Cam> cameras) {
        /** Scene point (mm) in reported anchor coordinates (m): scale * (R p / 1000 + t). */
        double[] toAnchor(double[] sceneMm) {
            return Geo.scale(Geo.add(Geo.mul(sceneToAnchorRotation, Geo.scale(sceneMm, 0.001)),
                    sceneToAnchorTranslation), scale);
        }

        int faceOnFrame() {
            int best = 0;
            for (int i = 1; i < cameras.size(); i++) {
                if (Math.abs(cameras.get(i).azimuthDeg()) < Math.abs(cameras.get(best).azimuthDeg())) best = i;
            }
            return best;
        }
    }

    static Result render(Scene scene, Capture capture) {
        List<Cam> cams = plan(scene, capture);
        Renderer renderer = new Renderer(scene);
        double[] tone = tone(capture.gamma);
        int threads = Math.max(1, Math.min(capture.threads, cams.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<byte[]>> jobs = new ArrayList<>();
            for (int i = 0; i < cams.size(); i++) {
                int index = i;
                jobs.add(pool.submit(() -> renderImage(renderer, cams.get(index), capture, index, tone)));
            }
            List<byte[]> images = new ArrayList<>();
            for (Future<byte[]> job : jobs) images.add(job.get());
            return report(scene, capture, cams, images);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * render() with an on-disk pixel cache. The key covers the renderer's class files and every Scene and
     * Capture field except threads, so any code or parameter change re-renders.
     */
    static Result renderCached(Scene scene, Capture capture, Path dir) {
        List<Cam> cams = plan(scene, capture);
        Path file = dir.resolve(cacheKey(scene, capture) + ".bin");
        if (Files.isRegularFile(file)) {
            try (java.io.DataInputStream in = new java.io.DataInputStream(
                    new java.io.BufferedInputStream(Files.newInputStream(file), 1 << 20))) {
                int n = in.readInt(), w = in.readInt(), h = in.readInt();
                if (n == cams.size() && w == capture.width && h == capture.height) {
                    List<byte[]> images = new ArrayList<>();
                    for (int i = 0; i < n; i++) {
                        byte[] b = new byte[w * h];
                        in.readFully(b);
                        images.add(b);
                    }
                    return report(scene, capture, cams, images);
                }
            } catch (IOException e) {
                System.err.println("render cache unreadable, re-rendering: " + e);
            }
        }
        Result r = render(scene, capture);
        try {
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, "render", ".tmp");
            try (java.io.DataOutputStream out = new java.io.DataOutputStream(
                    new java.io.BufferedOutputStream(Files.newOutputStream(tmp), 1 << 20))) {
                out.writeInt(r.frames().size());
                out.writeInt(capture.width);
                out.writeInt(capture.height);
                for (ScanFrame f : r.frames()) out.write(f.gray, 0, f.width * f.height);
            }
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            System.err.println("render cache not written: " + e);
        }
        return r;
    }

    private static String cacheKey(Scene scene, Capture capture) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            List<Class<?>> classes = new ArrayList<>(List.of(SyntheticScan.class.getDeclaredClasses()));
            classes.add(SyntheticScan.class);
            classes.sort(java.util.Comparator.comparing(Class::getName));
            for (Class<?> k : classes) {
                String name = k.getName().substring(k.getName().lastIndexOf('.') + 1) + ".class";
                try (java.io.InputStream in = SyntheticScan.class.getResourceAsStream(name)) {
                    if (in != null) md.update(in.readAllBytes());
                }
            }
            StringBuilder b = new StringBuilder();
            for (Object o : new Object[]{scene, capture}) {
                java.lang.reflect.Field[] fields = o.getClass().getDeclaredFields();
                java.util.Arrays.sort(fields, java.util.Comparator.comparing(java.lang.reflect.Field::getName));
                for (java.lang.reflect.Field f : fields) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getName().equals("threads")) continue;
                    b.append(f.getName()).append('=').append(f.get(o)).append(';');
                }
            }
            md.update(b.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte x : md.digest()) hex.append(String.format("%02x", x));
            return hex.substring(0, 24);
        } catch (IOException | ReflectiveOperationException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Same pixels and true cameras as base, re-reported with the geometry errors of errors. */
    static Result rewrap(Result base, Capture errors) {
        List<byte[]> images = new ArrayList<>();
        for (ScanFrame f : base.frames()) images.add(f.gray);
        Capture c = base.capture().copy();
        c.poseRotationSigmaDeg = errors.poseRotationSigmaDeg;
        c.poseTranslationSigmaMm = errors.poseTranslationSigmaMm;
        c.scaleError = errors.scaleError;
        c.focalError = errors.focalError;
        c.principalErrorXPx = errors.principalErrorXPx;
        c.principalErrorYPx = errors.principalErrorYPx;
        c.upSigmaDeg = errors.upSigmaDeg;
        c.seed = errors.seed;
        return report(base.scene(), c, base.cameras(), images);
    }

    // ---------------------------------------------------------------- camera path

    static List<Cam> plan(Scene s, Capture c) {
        Random rnd = new Random(c.seed);
        int n = c.frames;
        double rMid = 500 * (c.radiusMinM + c.radiusMaxM), rHalf = 500 * (c.radiusMaxM - c.radiusMinM);
        double r0 = rMid + 0.4 * rHalf * (2 * rnd.nextDouble() - 1);
        double rAmp = rHalf - Math.abs(r0 - rMid);
        double[] ph = new double[8];
        for (int i = 0; i < ph.length; i++) ph[i] = 2 * Math.PI * rnd.nextDouble();
        double rollBase = 0.6 * c.rollDeg * (2 * rnd.nextDouble() - 1);
        double fx = c.focalFactor * c.width;
        double cx = (c.width - 1) / 2.0 + 0.0022 * c.width, cy = (c.height - 1) / 2.0 - 0.0014 * c.width;
        double[] look0 = {0, s.axisYMm / 2, -s.backsetMm / 2};
        List<Cam> cams = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double f = n == 1 ? 0.5 : i / (double) (n - 1);
            // Non-uniform sweep speed, endpoints pinned.
            double sweep = f + 0.05 * (Math.sin(2 * Math.PI * f + ph[0]) - Math.sin(ph[0]));
            double az = c.azimuthFromDeg + (c.azimuthToDeg - c.azimuthFromDeg) * sweep + 0.3 * rnd.nextGaussian();
            double r = r0 + rAmp * Math.sin(1.3 * Math.PI * f + ph[1]);
            double height = c.heightMm + 10 * Math.sin(2 * Math.PI * 1.1 * f + ph[2]) + rnd.nextGaussian();
            double[] look = {
                    look0[0] + 6 * Math.sin(2 * Math.PI * 0.9 * f + ph[3]) + 1.5 * rnd.nextGaussian(),
                    look0[1] + 5 * Math.sin(2 * Math.PI * 1.2 * f + ph[4]) + 1.5 * rnd.nextGaussian(),
                    look0[2] + 6 * Math.sin(2 * Math.PI * 0.7 * f + ph[5]) + 1.5 * rnd.nextGaussian()};
            double a = Math.toRadians(az);
            double[] pos = {look[0] + r * Math.sin(a), look0[1] + height, look[2] + r * Math.cos(a)};
            double roll = rollBase + 0.35 * c.rollDeg * Math.sin(2 * Math.PI * 0.8 * f + ph[6]) + 0.2 * rnd.nextGaussian();
            roll = Math.max(-c.rollDeg, Math.min(c.rollDeg, roll));
            cams.add(new Cam(lookAt(pos, look, Math.toRadians(roll)), pos, fx, fx, cx, cy, az));
        }
        return cams;
    }

    /** Portrait-held phone: camera +x along world up (+Y), -z towards the target, rotated by roll about z. */
    static double[] lookAt(double[] pos, double[] target, double roll) {
        double[] fwd = Geo.unit(Geo.sub(target, pos));
        double[] up = {0, 1, 0};
        double[] x = Geo.unit(Geo.axpy(up, -Geo.dot(up, fwd), fwd));
        double[] z = Geo.scale(fwd, -1);
        double[] y = Geo.cross(z, x);
        double c = Math.cos(roll), sn = Math.sin(roll);
        double[] xr = Geo.add(Geo.scale(x, c), Geo.scale(y, sn));
        double[] yr = Geo.add(Geo.scale(x, -sn), Geo.scale(y, c));
        double[] m = {xr[0], yr[0], z[0], xr[1], yr[1], z[1], xr[2], yr[2], z[2]};
        double[] i = Geo.matMul(Geo.transpose(m), m);
        for (int k = 0; k < 9; k++) {
            if (Math.abs(i[k] - (k % 4 == 0 ? 1 : 0)) > 1e-9) throw new AssertionError("camera basis not orthonormal");
        }
        if (Math.abs(Geo.dot(Geo.cross(xr, yr), z) - 1) > 1e-9) throw new AssertionError("camera basis not right-handed");
        return m;
    }

    private static Result report(Scene s, Capture c, List<Cam> cams, List<byte[]> images) {
        Cam first = cams.get(0);
        double[] rsa = Geo.transpose(first.rotation());
        double[] tsa = Geo.scale(Geo.mul(rsa, first.position()), -0.001);
        double[] trueUp = Geo.mul(rsa, Geo.v(0, 1, 0));
        Random err = new Random(c.seed * 0x9E3779B97F4A7C15L + 17);
        List<ScanFrame> frames = new ArrayList<>();
        for (int i = 0; i < cams.size(); i++) {
            Cam k = cams.get(i);
            double[] rot = Geo.matMul(rsa, k.rotation());
            double[] t = Geo.scale(Geo.add(Geo.mul(rsa, Geo.scale(k.position(), 0.001)), tsa), c.scaleError);
            if (c.poseRotationSigmaDeg > 0) {
                double[] axis = Geo.unit(Geo.v(err.nextGaussian(), err.nextGaussian(), err.nextGaussian()));
                rot = Geo.matMul(rot, Geo.axisAngle(axis, Math.toRadians(c.poseRotationSigmaDeg * err.nextGaussian())));
            }
            if (c.poseTranslationSigmaMm > 0) {
                double sd = c.poseTranslationSigmaMm / 1000;
                t = Geo.add(t, Geo.v(sd * err.nextGaussian(), sd * err.nextGaussian(), sd * err.nextGaussian()));
            }
            double[] up = trueUp;
            if (c.upSigmaDeg > 0) {
                double[] axis = Geo.unit(Geo.v(err.nextGaussian(), err.nextGaussian(), err.nextGaussian()));
                up = Geo.mul(Geo.axisAngle(axis, Math.toRadians(c.upSigmaDeg * err.nextGaussian())), trueUp);
            }
            frames.add(new ScanFrame(i, 1_000_000_000_000L + i * 200_000_000L, c.width, c.height, images.get(i),
                    k.fx() * c.focalError, k.fy() * c.focalError, k.cx() + c.principalErrorXPx, k.cy() + c.principalErrorYPx,
                    rot, t, up));
        }
        double[] axis = Geo.mul(rsa, Geo.v(1, 0, 0));
        double[] normal = Geo.mul(rsa, Geo.v(0, 0, 1));
        Result partial = new Result(frames, s.leftMm(), s.rightMm(), rsa, tsa, c.scaleError, null, axis, normal,
                trueUp, null, null, s, c, cams);
        return new Result(frames, s.leftMm(), s.rightMm(), rsa, tsa, c.scaleError,
                partial.toAnchor(Geo.v(0, 0, 0)), axis, normal, trueUp,
                partial.toAnchor(Geo.v(s.leftFaceX(), s.axisYMm, -s.backsetMm)),
                partial.toAnchor(Geo.v(s.rightFaceX(), s.axisYMm, -s.backsetMm)), s, c, cams);
    }

    // ---------------------------------------------------------------- image formation

    private static byte[] renderImage(Renderer rd, Cam cam, Capture c, int frameIndex, double[] tone) {
        int w = c.width, h = c.height, ss = Math.max(1, c.supersample);
        float[] lin = new float[w * h];
        Tracer tr = new Tracer(rd);
        double[] m = cam.rotation();
        double px = cam.position()[0], py = cam.position()[1], pz = cam.position()[2];
        double inv = 1.0 / (ss * ss);
        for (int v = 0; v < h; v++) {
            for (int u = 0; u < w; u++) {
                double acc = 0;
                for (int j = 0; j < ss; j++) {
                    double yc = -(v + (j + 0.5) / ss - 0.5 - cam.cy()) / cam.fy();
                    for (int i = 0; i < ss; i++) {
                        double xc = (u + (i + 0.5) / ss - 0.5 - cam.cx()) / cam.fx();
                        double dx = m[0] * xc + m[1] * yc - m[2];
                        double dy = m[3] * xc + m[4] * yc - m[5];
                        double dz = m[6] * xc + m[7] * yc - m[8];
                        double n = 1 / Math.sqrt(dx * dx + dy * dy + dz * dz);
                        acc += tr.radiance(px, py, pz, dx * n, dy * n, dz * n);
                    }
                }
                lin[v * w + u] = (float) (acc * inv);
            }
        }
        if (c.blurSigmaPx > 0) blur(lin, w, h, c.blurSigmaPx);
        java.util.SplittableRandom noise = new java.util.SplittableRandom(c.seed * 1_000_003L + frameIndex);
        byte[] out = new byte[w * h];
        for (int i = 0; i < out.length; i++) {
            double x = Math.min(1, Math.max(0, lin[i])) * (tone.length - 2);
            int k = (int) x;
            double g = tone[k] + (x - k) * (tone[k + 1] - tone[k]);
            if (c.noiseDn > 0) g += c.noiseDn * noise.nextGaussian();
            out[i] = (byte) Math.max(0, Math.min(255, (int) Math.round(g)));
        }
        return out;
    }

    /** 255 * x^(1/gamma) on a fine grid for linear interpolation. */
    private static double[] tone(double gamma) {
        double[] t = new double[1 << 16];
        for (int i = 0; i < t.length; i++) t[i] = 255 * Math.pow(Math.min(1.0, i / (double) (t.length - 2)), 1 / gamma);
        return t;
    }

    private static void blur(float[] img, int w, int h, double sigma) {
        int r = (int) Math.ceil(3 * sigma);
        double[] k = new double[2 * r + 1];
        double sum = 0;
        for (int i = -r; i <= r; i++) sum += k[i + r] = Math.exp(-i * i / (2 * sigma * sigma));
        for (int i = 0; i < k.length; i++) k[i] /= sum;
        float[] tmp = new float[img.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double a = 0;
                for (int i = -r; i <= r; i++) a += k[i + r] * img[y * w + Math.max(0, Math.min(w - 1, x + i))];
                tmp[y * w + x] = (float) a;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                double a = 0;
                for (int i = -r; i <= r; i++) a += k[i + r] * tmp[Math.max(0, Math.min(h - 1, y + i)) * w + x];
                img[y * w + x] = (float) a;
            }
        }
    }

    // ---------------------------------------------------------------- geometry

    private static final double EPS = 1e-7;
    private static final int DOOR = 1, STEEL = 2, CORE = 3, KNOB = 4, HANDLE = 5, WOOD = 6, WALL = 7, BASE = 8;

    private static final class Ray {
        double ox, oy, oz, dx, dy, dz, ix, iy, iz;

        void set(double ox, double oy, double oz, double dx, double dy, double dz) {
            this.ox = ox; this.oy = oy; this.oz = oz;
            this.dx = dx; this.dy = dy; this.dz = dz;
            ix = 1 / dx; iy = 1 / dy; iz = 1 / dz;
        }
    }

    private static final class Hit {
        double t, nx, ny, nz, cy, cz;
        int mat;

        /** Records a hit with the normal turned towards the ray origin. */
        void set(Ray r, double t, double nx, double ny, double nz, int mat) {
            double n = Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (nx * r.dx + ny * r.dy + nz * r.dz > 0) n = -n;
            this.t = t;
            this.nx = nx / n; this.ny = ny / n; this.nz = nz / n;
            this.mat = mat;
        }
    }

    private abstract static class Prim {
        final int mat;
        double x0 = Double.NEGATIVE_INFINITY, y0 = Double.NEGATIVE_INFINITY, z0 = Double.NEGATIVE_INFINITY;
        double x1 = Double.POSITIVE_INFINITY, y1 = Double.POSITIVE_INFINITY, z1 = Double.POSITIVE_INFINITY;

        Prim(int mat) { this.mat = mat; }

        void trace(Ray r, Hit h) {
            if (slab(r, x0, y0, z0, x1, y1, z1, h.t)) hit(r, h);
        }

        abstract void hit(Ray r, Hit h);
    }

    /** True when the ray overlaps the box for some t in (EPS, tMax). NaN cases fall through as overlap. */
    private static boolean slab(Ray r, double x0, double y0, double z0, double x1, double y1, double z1, double tMax) {
        double tn = EPS, tf = tMax;
        double a = (x0 - r.ox) * r.ix, b = (x1 - r.ox) * r.ix;
        if (a > b) { double t = a; a = b; b = t; }
        if (a > tn) tn = a;
        if (b < tf) tf = b;
        if (tn > tf) return false;
        a = (y0 - r.oy) * r.iy; b = (y1 - r.oy) * r.iy;
        if (a > b) { double t = a; a = b; b = t; }
        if (a > tn) tn = a;
        if (b < tf) tf = b;
        if (tn > tf) return false;
        a = (z0 - r.oz) * r.iz; b = (z1 - r.oz) * r.iz;
        if (a > b) { double t = a; a = b; b = t; }
        if (a > tn) tn = a;
        if (b < tf) tf = b;
        return tn <= tf;
    }

    private static final class Group extends Prim {
        final Prim[] parts;

        Group(List<Prim> parts) {
            super(0);
            this.parts = parts.toArray(new Prim[0]);
            x0 = y0 = z0 = Double.POSITIVE_INFINITY;
            x1 = y1 = z1 = Double.NEGATIVE_INFINITY;
            for (Prim p : parts) {
                x0 = Math.min(x0, p.x0); y0 = Math.min(y0, p.y0); z0 = Math.min(z0, p.z0);
                x1 = Math.max(x1, p.x1); y1 = Math.max(y1, p.y1); z1 = Math.max(z1, p.z1);
            }
        }

        @Override void hit(Ray r, Hit h) {
            for (Prim p : parts) p.trace(r, h);
        }
    }

    private static final class Box extends Prim {
        Box(int mat, double ax, double ay, double az, double bx, double by, double bz) {
            super(mat);
            x0 = Math.min(ax, bx); y0 = Math.min(ay, by); z0 = Math.min(az, bz);
            x1 = Math.max(ax, bx); y1 = Math.max(ay, by); z1 = Math.max(az, bz);
        }

        @Override void trace(Ray r, Hit h) { hit(r, h); }

        @Override void hit(Ray r, Hit h) {
            double tn = Double.NEGATIVE_INFINITY, tf = Double.POSITIVE_INFINITY;
            int axis = -1;
            if (r.dx == 0) {
                if (r.ox < x0 || r.ox > x1) return;
            } else {
                double a = (x0 - r.ox) * r.ix, b = (x1 - r.ox) * r.ix;
                if (a > b) { double t = a; a = b; b = t; }
                if (a > tn) { tn = a; axis = 0; }
                if (b < tf) tf = b;
            }
            if (r.dy == 0) {
                if (r.oy < y0 || r.oy > y1) return;
            } else {
                double a = (y0 - r.oy) * r.iy, b = (y1 - r.oy) * r.iy;
                if (a > b) { double t = a; a = b; b = t; }
                if (a > tn) { tn = a; axis = 1; }
                if (b < tf) tf = b;
            }
            if (r.dz == 0) {
                if (r.oz < z0 || r.oz > z1) return;
            } else {
                double a = (z0 - r.oz) * r.iz, b = (z1 - r.oz) * r.iz;
                if (a > b) { double t = a; a = b; b = t; }
                if (a > tn) { tn = a; axis = 2; }
                if (b < tf) tf = b;
            }
            if (axis < 0 || tn > tf || tn <= EPS || tn >= h.t) return;
            h.set(r, tn, axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0, mat);
        }
    }

    /** Infinite plane: coordinate axis (1 = Y, 2 = Z) equals c. */
    private static final class Plane extends Prim {
        final int axis;
        final double c;

        Plane(int mat, int axis, double c) {
            super(mat);
            this.axis = axis;
            this.c = c;
        }

        @Override void trace(Ray r, Hit h) { hit(r, h); }

        @Override void hit(Ray r, Hit h) {
            double d = axis == 1 ? r.dy : r.dz, o = axis == 1 ? r.oy : r.oz;
            if (d == 0) return;
            double t = (c - o) / d;
            if (t <= EPS || t >= h.t) return;
            h.set(r, t, 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0, mat);
        }
    }

    /** Solid of revolution about the line (y = cy, z = cz) parallel to X; closed profile polyline (x_i, r_i). */
    private static final class Lathe extends Prim {
        final double cy, cz;
        final double[] px, pr;

        Lathe(int mat, double cy, double cz, double[] px, double[] pr) {
            super(mat);
            this.cy = cy;
            this.cz = cz;
            this.px = px;
            this.pr = pr;
            double rmax = 0;
            x0 = Double.POSITIVE_INFINITY;
            x1 = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < px.length; i++) {
                x0 = Math.min(x0, px[i]);
                x1 = Math.max(x1, px[i]);
                rmax = Math.max(rmax, pr[i]);
            }
            y0 = cy - rmax; y1 = cy + rmax;
            z0 = cz - rmax; z1 = cz + rmax;
        }

        @Override void hit(Ray r, Hit h) {
            double ay = r.oy - cy, az = r.oz - cz;
            for (int i = 0; i + 1 < px.length; i++) {
                double xa = px[i], ra = pr[i], xb = px[i + 1], rb = pr[i + 1];
                if (xa == xb) {
                    if (r.dx == 0) continue;
                    double t = (xa - r.ox) / r.dx;
                    if (t <= EPS || t >= h.t) continue;
                    double y = ay + t * r.dy, z = az + t * r.dz, q = y * y + z * z;
                    double lo = Math.min(ra, rb), hi = Math.max(ra, rb);
                    if (q < lo * lo || q > hi * hi) continue;
                    h.set(r, t, 1, 0, 0, mat);
                    h.cy = cy;
                    h.cz = cz;
                    continue;
                }
                double k = (rb - ra) / (xb - xa);
                double m = ra + k * (r.ox - xa), n = k * r.dx;
                double qa = r.dy * r.dy + r.dz * r.dz - n * n;
                double qb = ay * r.dy + az * r.dz - m * n;
                double qc = ay * ay + az * az - m * m;
                double lo = Math.min(xa, xb), hi = Math.max(xa, xb);
                if (Math.abs(qa) < 1e-14) {
                    if (qb != 0) cone(r, h, -qc / (2 * qb), lo, hi, k, m, n, ay, az);
                    continue;
                }
                double disc = qb * qb - qa * qc;
                if (disc < 0) continue;
                double sq = Math.sqrt(disc);
                double t1 = (-qb - sq) / qa, t2 = (-qb + sq) / qa;
                if (t1 > t2) { double t = t1; t1 = t2; t2 = t; }
                if (!cone(r, h, t1, lo, hi, k, m, n, ay, az)) cone(r, h, t2, lo, hi, k, m, n, ay, az);
            }
        }

        private boolean cone(Ray r, Hit h, double t, double lo, double hi, double k, double m, double n, double ay, double az) {
            if (t <= EPS || t >= h.t) return false;
            double x = r.ox + t * r.dx;
            if (x < lo || x > hi) return false;
            double rad = m + n * t;
            if (rad < 0) return false;
            h.set(r, t, -rad * k, ay + t * r.dy, az + t * r.dz, mat);
            h.cy = cy;
            h.cz = cz;
            return true;
        }
    }

    /** Prism along X with a rounded-rectangle cross-section in the YZ plane (escutcheon plate). */
    private static final class Plate extends Prim {
        final double cy, cz, hy, hz, rc;

        Plate(int mat, double xa, double xb, double ya, double yb, double za, double zb, double rc) {
            super(mat);
            x0 = Math.min(xa, xb); x1 = Math.max(xa, xb);
            y0 = ya; y1 = yb; z0 = za; z1 = zb;
            cy = (ya + yb) / 2; cz = (za + zb) / 2;
            hy = (yb - ya) / 2; hz = (zb - za) / 2;
            this.rc = rc;
        }

        private boolean inside(double y, double z) {
            double qy = Math.abs(y) - (hy - rc), qz = Math.abs(z) - (hz - rc);
            if (qy <= 0 || qz <= 0) return Math.abs(y) <= hy && Math.abs(z) <= hz;
            return qy * qy + qz * qz <= rc * rc;
        }

        private void record(Ray r, Hit h, double t, double nx, double ny, double nz) {
            h.set(r, t, nx, ny, nz, mat);
            h.cy = cy;
            h.cz = cz;
        }

        @Override void hit(Ray r, Hit h) {
            double oy = r.oy - cy, oz = r.oz - cz;
            if (r.dx != 0) {
                for (int e = 0; e < 2; e++) {
                    double t = ((e == 0 ? x0 : x1) - r.ox) / r.dx;
                    if (t > EPS && t < h.t && inside(oy + t * r.dy, oz + t * r.dz)) record(r, h, t, 1, 0, 0);
                }
            }
            for (int sgn = -1; sgn <= 1; sgn += 2) {
                if (r.dy != 0) {
                    double t = (sgn * hy - oy) / r.dy;
                    double x = r.ox + t * r.dx, z = oz + t * r.dz;
                    if (t > EPS && t < h.t && x >= x0 && x <= x1 && Math.abs(z) <= hz - rc) record(r, h, t, 0, sgn, 0);
                }
                if (r.dz != 0) {
                    double t = (sgn * hz - oz) / r.dz;
                    double x = r.ox + t * r.dx, y = oy + t * r.dy;
                    if (t > EPS && t < h.t && x >= x0 && x <= x1 && Math.abs(y) <= hy - rc) record(r, h, t, 0, 0, sgn);
                }
            }
            double qa = r.dy * r.dy + r.dz * r.dz;
            if (qa == 0) return;
            for (int sy = -1; sy <= 1; sy += 2) {
                for (int sz = -1; sz <= 1; sz += 2) {
                    double ky = sy * (hy - rc), kz = sz * (hz - rc);
                    double ay = oy - ky, az = oz - kz;
                    double qb = ay * r.dy + az * r.dz, qc = ay * ay + az * az - rc * rc;
                    double disc = qb * qb - qa * qc;
                    if (disc < 0) continue;
                    double sq = Math.sqrt(disc);
                    for (int e = 0; e < 2; e++) {
                        double t = (-qb + (e == 0 ? -sq : sq)) / qa;
                        if (t <= EPS || t >= h.t) continue;
                        double x = r.ox + t * r.dx, y = ay + t * r.dy, z = az + t * r.dz;
                        if (x < x0 || x > x1 || y * sy < 0 || z * sz < 0) continue;
                        record(r, h, t, 0, y, z);
                        break;
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- scene and shading

    /** Immutable scene geometry shared by all render threads. */
    private static final class Renderer {
        final Scene s;
        final Prim[] top;
        final double yc, zc, screwR;
        /** Faceplate screws: x, y (mm), Phillips cross angle (rad) and head radius (mm); the first is the reference. */
        final double[][] screws;

        Renderer(Scene s) {
            this.s = s;
            yc = s.axisYMm;
            zc = -s.backsetMm;
            screwR = s.screwDiameterMm / 2;
            double otherR = s.otherScrewDiameter() / 2;
            screws = new double[][]{{0, 0, 0.35, screwR}, {0, -38, 1.2, otherR}, {0, 150, -0.4, otherR}};
            double xl = s.doorLeftX(), xr = s.doorRightX(), fl = s.leftFaceX(), fr = s.rightFaceX();
            List<Prim> all = new ArrayList<>();
            all.add(new Box(DOOR, xl, -120, -300, xr, 200, 0));
            all.add(new Box(BASE, -130, -150, -340, 130, -120, 60));
            all.add(new Plane(WOOD, 1, -150));
            all.add(new Plane(WALL, 2, -1500));
            all.add(side(-1, xl, fl));
            all.add(side(1, xr, fr));
            double c0 = fl - s.protrusionMm, c1 = fr + s.protrusionMm;
            all.add(new Group(List.of(
                    new Lathe(CORE, yc, zc, new double[]{c0, c0, c1, c1}, new double[]{0, 8.5, 8.5, 0}),
                    new Box(CORE, c0, yc - 24.5, zc - 5, c1, yc, zc + 5))));
            top = all.toArray(new Prim[0]);
        }

        private Prim side(int sign, double doorX, double faceX) {
            List<Prim> parts = new ArrayList<>();
            double r = s.rosetteRadiusMm, hy = yc + s.handleDistanceMm;
            if (s.escutcheonOn(sign)) {
                parts.add(new Plate(STEEL, doorX, faceX, yc - 55, yc + 145, zc - 22.5, zc + 22.5, 8));
            } else if (s.squareRosette) {
                parts.add(new Plate(STEEL, doorX, faceX, yc - 25, yc + 25, zc - 25, zc + 25, 4));
                parts.add(new Plate(STEEL, doorX, faceX, hy - 25, hy + 25, zc - 25, zc + 25, 4));
            } else {
                parts.add(rosette(sign, doorX, faceX, yc, r));
                parts.add(rosette(sign, doorX, faceX, hy, r));
            }
            parts.add(new Lathe(HANDLE, hy, zc,
                    new double[]{faceX, faceX, faceX + sign * 52, faceX + sign * 54, faceX + sign * 54},
                    new double[]{0, 9, 9, 7, 0}));
            parts.add(new Box(HANDLE, faceX + sign * 38, hy - 6.5, zc - 125, faceX + sign * 54, hy + 6.5, zc));
            if (sign < 0 ? s.knobLeft : s.knobRight) {
                double k1 = faceX + sign * 4, k2 = faceX + sign * 34;
                parts.add(new Lathe(CORE, yc, zc, new double[]{faceX, faceX, k1 + sign, k1 + sign},
                        new double[]{0, 6, 6, 0}));
                parts.add(new Lathe(KNOB, yc, zc,
                        new double[]{k1, k1, k1 + sign * 1.5, k2 - sign * 1.5, k2, k2},
                        new double[]{0, 13.5, 15, 15, 13.5, 0}));
            }
            return new Group(parts);
        }

        /** Round rosette from the door face out to faceX; outer rim chamfered, or rounded when filletMm > 0. */
        private Prim rosette(int sign, double doorX, double faceX, double y, double r) {
            double f = s.filletMm;
            if (f > 0) {
                int n = 16;                      // chord error f * (1 - cos(pi / 64)) = 0.002 mm at f = 1.5
                double[] px = new double[n + 4], pr = new double[n + 4];
                px[0] = doorX;
                px[1] = doorX;
                pr[1] = r;
                for (int i = 0; i <= n; i++) {
                    double phi = 0.5 * Math.PI * i / n;
                    px[2 + i] = i == n ? faceX : faceX - sign * f * (1 - Math.sin(phi));
                    pr[2 + i] = r - f * (1 - Math.cos(phi));
                }
                px[n + 3] = faceX;
                return new Lathe(STEEL, y, zc, px, pr);
            }
            double c = s.chamferMm;
            return new Lathe(STEEL, y, zc, new double[]{doorX, doorX, faceX - sign * c, faceX, faceX},
                    new double[]{0, r, r, r - c, 0});
        }
    }

    private static final class Tracer {
        private static final double[] L1 = Geo.unit(Geo.v(-0.35, 0.65, 0.68));
        private static final double[] L2 = Geo.unit(Geo.v(0.6, 0.3, 0.75));
        private static final double I1 = 0.62, I2 = 0.30, AMBIENT = 0.30;
        final Renderer rd;
        final Ray ray = new Ray();
        final Hit hit = new Hit();
        double albedo, ks;
        int shininess;

        Tracer(Renderer rd) { this.rd = rd; }

        /** Nearest hit along the ray; returns false on a miss. Result in ray/hit. */
        boolean cast(double ox, double oy, double oz, double dx, double dy, double dz) {
            ray.set(ox, oy, oz, dx, dy, dz);
            hit.t = Double.POSITIVE_INFINITY;
            hit.mat = 0;
            for (Prim p : rd.top) p.trace(ray, hit);
            return hit.mat != 0;
        }

        double radiance(double ox, double oy, double oz, double dx, double dy, double dz) {
            if (!cast(ox, oy, oz, dx, dy, dz)) return 0.45 + 0.1 * dy;
            double x = ox + hit.t * dx, y = oy + hit.t * dy, z = oz + hit.t * dz;
            material(x, y, z);
            double nx = hit.nx, ny = hit.ny, nz = hit.nz;
            double d1 = nx * L1[0] + ny * L1[1] + nz * L1[2];
            double d2 = nx * L2[0] + ny * L2[1] + nz * L2[2];
            double light = AMBIENT + I1 * Math.max(0, d1) + I2 * Math.max(0, d2);
            double spec = 0;
            if (ks > 0) {
                if (d1 > 0) spec += I1 * blinn(nx, ny, nz, L1, dx, dy, dz);
                if (d2 > 0) spec += I2 * blinn(nx, ny, nz, L2, dx, dy, dz);
            }
            return albedo * light + ks * spec;
        }

        private static double ipow(double c, int e) {
            double r = 1;
            while (e > 0) {
                if ((e & 1) != 0) r *= c;
                c *= c;
                e >>= 1;
            }
            return r;
        }

        private double blinn(double nx, double ny, double nz, double[] l, double dx, double dy, double dz) {
            double hx = l[0] - dx, hy = l[1] - dy, hz = l[2] - dz;
            double n = Math.sqrt(hx * hx + hy * hy + hz * hz);
            double c = (nx * hx + ny * hy + nz * hz) / n;
            return c > 0 ? ipow(c, shininess) : 0;
        }

        private void set(double albedo, double ks, int shininess) {
            this.albedo = albedo;
            this.ks = ks;
            this.shininess = shininess;
        }

        private void material(double x, double y, double z) {
            switch (hit.mat) {
                case DOOR -> {
                    if (hit.nz > 0.5) edgeFace(x, y);
                    else if (Math.abs(hit.nx) > 0.5) paint(y, z);
                    else if (Math.abs(hit.ny) > 0.5) paint(x, z);
                    else paint(x, y);
                }
                case STEEL -> {
                    if (Math.abs(hit.nx) > 0.9) {
                        double rr = Math.sqrt((y - hit.cy) * (y - hit.cy) + (z - hit.cz) * (z - hit.cz));
                        set(0.40 * (1 + 0.05 * noise1(rr * 7) + 0.025 * noise1(rr * 0.9 + 5)), 0.30, 14);
                    } else {
                        set(0.40 * (1 + 0.04 * noise1(x * 6)), 0.30, 14);
                    }
                }
                case CORE -> {
                    boolean keyway = Math.abs(hit.nx) > 0.9 && Math.abs(z - rd.zc) < 1.1 && y > rd.yc - 7 && y < rd.yc + 5;
                    if (keyway) set(0.03, 0.02, 10);
                    else set(0.34 * (1 + 0.03 * noise1(x * 4 + y)), 0.20, 12);
                }
                case KNOB -> {
                    if (Math.abs(hit.nx) > 0.9) set(0.45 * (1 + 0.05 * noise1(Math.sqrt((y - hit.cy) * (y - hit.cy) + (z - hit.cz) * (z - hit.cz)) * 9)), 0.40, 20);
                    else set(0.45 * (1 + 0.04 * noise1(x * 8)), 0.40, 20);
                }
                case HANDLE -> set(0.45, 0.45, 24);
                case WOOD -> {
                    double g = Math.sin(2 * Math.PI * (z / 14 + 1.5 * noise2(x / 120, z / 60)));
                    set(0.27 * (1 + 0.14 * g + 0.04 * noise2(x / 3, z / 1.5)), 0.05, 8);
                }
                case WALL -> set(0.5 * (1 + 0.04 * noise2(x / 60, y / 60)), 0, 1);
                case BASE -> set(0.07, 0.10, 20);
                default -> set(0.5, 0, 1);
            }
        }

        private void paint(double a, double b) {
            set(0.12 * (1 + 0.05 * noise2(a / 1.3, b / 1.3) + 0.04 * noise2(a / 17 + 3, b / 17)), 0.12, 40);
        }

        /** Door edge at Z = 0: faceplate, screw heads, bolt, paint. */
        private void edgeFace(double x, double y) {
            for (double[] sc : rd.screws) {
                double a = x - sc[0], b = y - sc[1], q = a * a + b * b, r = sc[3];
                if (q < r * r) {
                    screw(a, b, Math.sqrt(q), sc[2], r);
                    return;
                }
            }
            double yy = Math.max(-68, Math.min(168, y));
            double d = Math.sqrt(x * x + (y - yy) * (y - yy)) - 12;
            if (d > 0.4) {
                paint(x, y);
            } else if (d > 0) {
                set(0.03, 0.02, 10);
            } else if (Math.abs(x) <= 6 && y >= 12 && y <= 50) {
                boolean gap = Math.abs(x) > 5.2 || y < 12.8 || y > 49.2;
                if (gap) set(0.04, 0.02, 10);
                else set(0.20 * (1 + 0.04 * noise1(y * 3)), 0.20, 14);
            } else {
                set(0.33 * (1 + 0.06 * noise1(x * 5) + 0.03 * noise1(x * 0.8 + 11)), 0.25, 12);
            }
        }

        private void screw(double a, double b, double rr, double angle, double r) {
            if (rr >= r - rd.s.screwRimBandMm) {
                set(0.55, 0.40, 20);
                return;
            }
            double c = Math.cos(angle), s = Math.sin(angle);
            double p = c * a + s * b, q = -s * a + c * b;
            boolean cross = (Math.abs(p) < 0.5 && Math.abs(q) < 2.9) || (Math.abs(q) < 0.5 && Math.abs(p) < 2.9) || rr < 1.0;
            if (cross) set(0.05, 0.05, 10);
            else set(0.40 * (1 + 0.05 * noise2(a * 2, b * 2)), 0.30, 16);
        }
    }

    // ---------------------------------------------------------------- app ZIP format

    /** Writes the scan in the app ZIP format (README): frames/<n>/color.jpg + frame.json, scan.json. */
    static void writeZip(Result r, Path zipPath, Double screwDiameterMm, boolean withGravity) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (OutputStream file = Files.newOutputStream(zipPath); ZipOutputStream zip = new ZipOutputStream(file)) {
            for (int n = 0; n < r.frames().size(); n++) {
                ScanFrame f = r.frames().get(n);
                BufferedImage img = new BufferedImage(f.width, f.height, BufferedImage.TYPE_3BYTE_BGR);
                byte[] bgr = ((java.awt.image.DataBufferByte) img.getRaster().getDataBuffer()).getData();
                for (int i = 0; i < f.width * f.height; i++) bgr[3 * i] = bgr[3 * i + 1] = bgr[3 * i + 2] = f.gray[i];
                ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
                try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(jpeg)) {
                    writer.setOutput(out);
                    ImageWriteParam p = writer.getDefaultWriteParam();
                    p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    p.setCompressionQuality(0.96f);
                    writer.write(null, new IIOImage(img, null, null), p);
                }
                zip.putNextEntry(new ZipEntry("frames/" + n + "/color.jpg"));
                zip.write(jpeg.toByteArray());
                zip.closeEntry();
                String json = "{\"frame_timestamp_ns\":\"" + f.timestampNs + "\",\"image_timestamp_ns\":\"" + f.timestampNs
                        + "\",\"width\":" + f.width + ",\"height\":" + f.height
                        + ",\"focal_length_px\":" + floats(f.fx, f.fy)
                        + ",\"principal_point_px\":" + floats(f.cx, f.cy)
                        + ",\"camera_to_anchor_translation_m\":" + floats(f.translation)
                        + ",\"camera_to_anchor_rotation_xyzw\":" + floats(quaternion(f.rotation))
                        + (withGravity && f.up != null ? ",\"gravity_up_in_anchor\":" + floats(f.up) : "") + "}";
                zip.putNextEntry(new ZipEntry("frames/" + n + "/frame.json"));
                zip.write(json.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            String scan = "{\"version\":1,\"device\":\"SyntheticScan\",\"screw_head_diameter_mm\":"
                    + (screwDiameterMm == null ? "null" : Float.toString(screwDiameterMm.floatValue()))
                    + ",\"frames\":" + r.frames().size() + ",\"depth_frames\":0,\"complete\":true}";
            zip.putNextEntry(new ZipEntry("scan.json"));
            zip.write(scan.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } finally {
            writer.dispose();
        }
    }

    /** Float precision like the app's JSONArray(float[]). */
    private static String floats(double... v) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) b.append(i == 0 ? "" : ",").append((float) v[i]);
        return b.append(']').toString();
    }

    /** Unit quaternion [x, y, z, w] of a row-major rotation matrix (inverse of Geo.quatToMat). */
    static double[] quaternion(double[] m) {
        double tr = m[0] + m[4] + m[8], x, y, z, w;
        if (tr > 0) {
            double s = Math.sqrt(tr + 1) * 2;
            w = 0.25 * s; x = (m[7] - m[5]) / s; y = (m[2] - m[6]) / s; z = (m[3] - m[1]) / s;
        } else if (m[0] > m[4] && m[0] > m[8]) {
            double s = Math.sqrt(1 + m[0] - m[4] - m[8]) * 2;
            w = (m[7] - m[5]) / s; x = 0.25 * s; y = (m[1] + m[3]) / s; z = (m[2] + m[6]) / s;
        } else if (m[4] > m[8]) {
            double s = Math.sqrt(1 + m[4] - m[0] - m[8]) * 2;
            w = (m[2] - m[6]) / s; x = (m[1] + m[3]) / s; y = 0.25 * s; z = (m[5] + m[7]) / s;
        } else {
            double s = Math.sqrt(1 + m[8] - m[0] - m[4]) * 2;
            w = (m[3] - m[1]) / s; x = (m[2] + m[6]) / s; y = (m[5] + m[7]) / s; z = 0.25 * s;
        }
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        return new double[]{x / n, y / n, z / n, w / n};
    }

    // ---------------------------------------------------------------- self-check

    /** Scene hit {x, y, z, material} (mm) of the true camera ray through pixel (u, v), or null on a miss. */
    private static double[] traceTrue(Renderer rd, Cam cam, double u, double v) {
        double[] m = cam.rotation();
        double xc = (u - cam.cx()) / cam.fx(), yc = -(v - cam.cy()) / cam.fy();
        double[] d = Geo.unit(Geo.v(m[0] * xc + m[1] * yc - m[2], m[3] * xc + m[4] * yc - m[5], m[6] * xc + m[7] * yc - m[8]));
        Tracer tr = new Tracer(rd);
        double[] p = cam.position();
        if (!tr.cast(p[0], p[1], p[2], d[0], d[1], d[2])) return null;
        return new double[]{p[0] + tr.hit.t * d[0], p[1] + tr.hit.t * d[1], p[2] + tr.hit.t * d[2], tr.hit.mat};
    }

    /** Projects scene points through the reported frame and re-casts the true ray: must hit the same point. */
    private static int checkRays(Result r) {
        Renderer rd = new Renderer(r.scene());
        Scene s = r.scene();
        List<double[]> points = new ArrayList<>();
        points.add(Geo.v(0, 0, 0));
        for (int k = 0; k < 8; k++) {
            double a = Math.toRadians(45 * k + 10);
            points.add(Geo.v(4.0 * Math.cos(a), 4.0 * Math.sin(a), 0));
            points.add(Geo.v(s.leftFaceX(), s.axisYMm + 20 * Math.sin(a), -s.backsetMm + 20 * Math.cos(a)));
            points.add(Geo.v(s.rightFaceX(), s.axisYMm + 20 * Math.sin(a), -s.backsetMm + 20 * Math.cos(a)));
        }
        int matched = 0, occluded = 0, failures = 0;
        for (int i = 0; i < r.frames().size(); i++) {
            ScanFrame f = r.frames().get(i);
            Cam cam = r.cameras().get(i);
            for (double[] p : points) {
                double[] uv = f.project(r.toAnchor(p));
                if (uv == null || !f.inside(uv[0], uv[1], 1)) continue;
                double[] q = traceTrue(rd, cam, uv[0], uv[1]);
                double dp = Geo.norm(Geo.sub(p, cam.position()));
                double dq = q == null ? Double.POSITIVE_INFINITY : Geo.norm(Geo.sub(Geo.v(q[0], q[1], q[2]), cam.position()));
                if (q != null && Geo.norm(Geo.sub(Geo.v(q[0], q[1], q[2]), p)) < 1e-6) {
                    matched++;
                } else if (dq < dp - 1e-3) {
                    occluded++;
                } else {
                    failures++;
                    System.out.printf(Locale.ROOT, "  ray check FAIL frame %d point (%.1f, %.1f, %.1f)%n", i, p[0], p[1], p[2]);
                }
            }
        }
        System.out.printf(Locale.ROOT, "ray consistency: %d points hit exactly, %d occluded, %d failures%n",
                matched, occluded, failures);
        return failures > 0 || matched < 10 ? 1 : 0;
    }

    /**
     * Subpixel edge position (px, along the unit image direction du, dv) near (u0, v0): centroid of the
     * 1 px luminance difference of the dominant polarity around its peak within +-1.5 px.
     */
    static double edgeOffset(ScanFrame f, double u0, double v0, double du, double dv) {
        double step = 0.05;
        int n = (int) Math.round(6 / step) + 1;
        double[] s = new double[n], g = new double[n];
        for (int k = 0; k < n; k++) {
            s[k] = -3 + k * step;
            g[k] = f.sample(u0 + (s[k] + 0.5) * du, v0 + (s[k] + 0.5) * dv) - f.sample(u0 + (s[k] - 0.5) * du, v0 + (s[k] - 0.5) * dv);
        }
        int best = -1;
        for (int k = 0; k < n; k++) {
            if (Math.abs(s[k]) <= 1.5 && (best < 0 || Math.abs(g[k]) > Math.abs(g[best]))) best = k;
        }
        double sign = Math.signum(g[best]), sw = 0, sum = 0;
        for (int k = 0; k < n; k++) {
            if (Math.abs(s[k] - s[best]) <= 1.5 && sign * g[k] > 0) {
                sw += sign * g[k];
                sum += sign * g[k] * s[k];
            }
        }
        return sum / sw;
    }

    /** Rendered edges must sit where ScanFrame.project puts the scene edge (screw rim, rosette silhouettes). */
    private static int checkEdges(Result r) {
        Renderer rd = new Renderer(r.scene());
        Scene s = r.scene();
        int failures = 0;
        int face = r.faceOnFrame(), last = r.frames().size() - 1;
        // 36 radial profiles; offsets o(t) = a + b cos t + c sin t: a = radius error, (b, c) = centre shift.
        double a0 = 0, b0 = 0, c0 = 0, worst = 0, mean = 0;
        int count = 0;
        double[] offs = new double[36];
        for (int k = 0; k < 36; k++) {
            double a = Math.toRadians(10 * k + 5);
            double[] p = Geo.v(s.screwDiameterMm / 2 * Math.cos(a), s.screwDiameterMm / 2 * Math.sin(a), 0);
            offs[k] = edgeAt(r, face, Geo.v(0, 0, 0), p, -1, -1, rd);
            if (Double.isNaN(offs[k])) {
                System.out.println("screw rim profile not measurable at " + (10 * k + 5) + " deg");
                return 1;
            }
            a0 += offs[k] / 36;
            b0 += offs[k] * Math.cos(a) / 18;
            c0 += offs[k] * Math.sin(a) / 18;
            count++;
        }
        double rms = 0;
        for (int k = 0; k < 36; k++) {
            double a = Math.toRadians(10 * k + 5), res = offs[k] - a0 - b0 * Math.cos(a) - c0 * Math.sin(a);
            rms += res * res / 36;
        }
        System.out.printf(Locale.ROOT, "screw rim (face-on frame %d): %d profiles, radius error %+.3f px, centre shift %.3f px, "
                + "residual rms %.3f px%n", face, count, a0, Math.hypot(b0, c0), Math.sqrt(rms));
        if (Math.abs(a0) > 0.08 || Math.hypot(b0, c0) > 0.1) failures++;
        for (int side = 0; side < 2; side++) {
            int frame = side == 0 ? 0 : last;
            double faceX = side == 0 ? s.leftFaceX() : s.rightFaceX(), sign = side == 0 ? -1 : 1;
            double[] c = Geo.v(faceX, s.axisYMm, -s.backsetMm);
            worst = 0;
            mean = 0;
            count = 0;
            for (int deg = -60; deg <= 80; deg += 10) {
                double a = Math.toRadians(deg), rr = s.rosetteRadiusMm;
                double[] p = Geo.v(faceX - sign * s.rimInsetMm(), s.axisYMm + rr * Math.sin(a), -s.backsetMm - rr * Math.cos(a));
                double off = edgeAt(r, frame, c, p, STEEL, DOOR, rd);
                if (Double.isNaN(off)) continue;
                worst = Math.max(worst, Math.abs(off));
                mean += off;
                count++;
            }
            System.out.printf(Locale.ROOT, "%s rosette silhouette (frame %d, azimuth %.0f deg): %d profiles, mean offset %+.3f px, worst %.3f px%n",
                    side == 0 ? "left" : "right", frame, r.cameras().get(frame).azimuthDeg(), count, mean / count, worst);
            if (count < 5 || worst > 0.2) failures++;
        }
        return failures;
    }

    /** Edge offset (px) at the projection of p along the image direction from centre c; NaN if not cleanly visible. */
    private static double edgeAt(Result r, int frame, double[] c, double[] p, int innerMat, int outerMat, Renderer rd) {
        ScanFrame f = r.frames().get(frame);
        Cam cam = r.cameras().get(frame);
        double[] uc = f.project(r.toAnchor(c)), up = f.project(r.toAnchor(p));
        if (uc == null || up == null || !f.inside(up[0], up[1], 5)) return Double.NaN;
        double du = up[0] - uc[0], dv = up[1] - uc[1], n = Math.hypot(du, dv);
        du /= n;
        dv /= n;
        if (innerMat > 0) {
            double[] in = traceTrue(rd, cam, up[0] - 2.5 * du, up[1] - 2.5 * dv);
            double[] out = traceTrue(rd, cam, up[0] + 2.5 * du, up[1] + 2.5 * dv);
            if (in == null || out == null || in[3] != innerMat || out[3] != outerMat) return Double.NaN;
        }
        return edgeOffset(f, up[0], up[1], du, dv);
    }

    private static void writePortrait(ScanFrame f, Path out) throws IOException {
        ImageIO.write(AnalyzeZip.rotate(AnalyzeZip.image(f), AnalyzeZip.quarterTurns(f)), "png", out.toFile());
    }

    /** Writes the scan as app ZIP, reads it back and compares geometry and pixels. */
    private static int zipRoundTrip(Result r, Path zipPath) throws IOException {
        writeZip(r, zipPath, 9.2, true);
        ScanZipReader.Scan back = ScanZipReader.read(zipPath);
        if (back.frames().size() != r.frames().size()) {
            System.out.println("zip round trip FAIL: frame count " + back.frames().size());
            return 1;
        }
        double rot = 0, tr = 0, up = 0, intr = 0, pixMean = 0;
        int pixMax = 0;
        for (int i = 0; i < r.frames().size(); i++) {
            ScanFrame a = r.frames().get(i), b = back.frames().get(i);
            for (int k = 0; k < 9; k++) rot = Math.max(rot, Math.abs(a.rotation[k] - b.rotation[k]));
            tr = Math.max(tr, Geo.norm(Geo.sub(a.translation, b.translation)));
            up = Math.max(up, b.up == null ? 1 : Geo.norm(Geo.sub(a.up, b.up)));
            intr = Math.max(intr, Math.max(Math.max(Math.abs(a.fx - b.fx), Math.abs(a.fy - b.fy)),
                    Math.max(Math.abs(a.cx - b.cx), Math.abs(a.cy - b.cy))));
            if (a.width != b.width || a.height != b.height || a.timestampNs != b.timestampNs || a.index != b.index) {
                System.out.println("zip round trip FAIL: frame header " + i);
                return 1;
            }
            long sum = 0;
            for (int k = 0; k < a.width * a.height; k++) {
                int d = Math.abs((a.gray[k] & 0xff) - (b.gray[k] & 0xff));
                sum += d;
                pixMax = Math.max(pixMax, d);
            }
            pixMean = Math.max(pixMean, sum / (double) (a.width * a.height));
        }
        System.out.printf(Locale.ROOT, "zip round trip (%s, %d frames, %.1f MB): max |dR| %.1e, |dt| %.1e m, |dup| %.1e, "
                        + "|dK| %.1e px, pixels mean %.2f max %d DN, diameter %s%n",
                zipPath, back.frames().size(), Files.size(zipPath) / 1e6, rot, tr, up, intr, pixMean, pixMax,
                back.screwDiameterMm());
        boolean ok = rot < 1e-6 && tr < 1e-6 && up < 1e-6 && intr < 1e-3 && pixMean < 2
                && Double.valueOf(9.2).equals(back.screwDiameterMm() == null ? null : Math.round(back.screwDiameterMm() * 1e4) / 1e4);
        return ok ? 0 : 1;
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        Path outDir = Path.of(args.length > 0 ? args[0] : "/tmp/zs-synth");
        int width = args.length > 1 ? Integer.parseInt(args[1]) : 1920;
        double gamma = args.length > 2 ? Double.parseDouble(args[2]) : 2.2;
        Files.createDirectories(outDir);
        Scene scene = new Scene();
        int failures = 0;

        // Noise-free, linear-tone three-view capture (azimuth -70, ~0, +70) for the geometric checks. Without
        // the rim chamfer and the bright screw rim band every checked edge is a single step, so its centroid
        // must sit exactly on the projected scene edge.
        Scene sharp = scene.copy();
        sharp.chamferMm = 0;
        sharp.screwRimBandMm = 0;
        Capture clean = new Capture().size(width);
        clean.frames = 3;
        clean.noiseDn = 0;
        clean.gamma = 1;
        long t0 = System.nanoTime();
        Result check = render(sharp, clean);
        System.out.printf(Locale.ROOT, "check render: 3 frames %dx%d in %.1f s%n", clean.width, clean.height,
                (System.nanoTime() - t0) / 1e9);
        failures += checkRays(check);
        failures += checkEdges(check);

        // Default capture for viewing, ZIP round trip and the ground-truth overlay.
        Capture capture = new Capture().size(width);
        capture.gamma = gamma;
        t0 = System.nanoTime();
        Result r = render(scene, capture);
        System.out.printf(Locale.ROOT, "default render: %d frames %dx%d in %.1f s (%d threads)%n", r.frames().size(),
                capture.width, capture.height, (System.nanoTime() - t0) / 1e9, capture.threads);
        int face = r.faceOnFrame(), last = r.frames().size() - 1;
        writePortrait(r.frames().get(0), outDir.resolve("synth-left.png"));
        writePortrait(r.frames().get(face), outDir.resolve("synth-face.png"));
        writePortrait(r.frames().get(last), outDir.resolve("synth-right.png"));
        failures += zipRoundTrip(r, outDir.resolve("synthetic.zip"));

        double sc = r.scale();
        List<CylinderAnalyzer.Circle3> truth = List.of(
                new CylinderAnalyzer.Circle3(r.screwCenter(), r.faceNormal(), sc * scene.screwDiameterMm / 2000),
                new CylinderAnalyzer.Circle3(r.leftFaceCenter(), r.axis(), sc * scene.rosetteRadiusMm / 1000),
                new CylinderAnalyzer.Circle3(r.rightFaceCenter(), r.axis(), sc * scene.rosetteRadiusMm / 1000));
        List<String> lines = List.of(String.format(Locale.GERMANY, "Sollwerte: links %.1f mm, rechts %.1f mm",
                scene.leftMm(), scene.rightMm()));
        double[] axisPoint = r.toAnchor(Geo.v(0, scene.axisYMm, -scene.backsetMm));
        AnalyzeZip.writeOverlay(r.frames().get(face), truth, axisPoint, r.axis(), lines, outDir.resolve("truth-face.png"));
        AnalyzeZip.writeOverlay(r.frames().get(0), truth, axisPoint, r.axis(), lines, outDir.resolve("truth-left.png"));
        System.out.println("wrote " + outDir + "/{synth-left,synth-face,synth-right,truth-face,truth-left}.png");
        System.out.println(failures == 0 ? "SyntheticScan self-check passed." : "SyntheticScan self-check FAILED (" + failures + ")");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static double hash(int x, int y) {
        int h = x * 374761393 + y * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        h ^= h >>> 16;
        return (h & 0xffffff) / (double) 0x800000 - 1;
    }

    /** Smooth value noise in [-1, 1]. */
    static double noise2(double x, double y) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        double fx = x - ix, fy = y - iy;
        double sx = fx * fx * (3 - 2 * fx), sy = fy * fy * (3 - 2 * fy);
        double a = hash(ix, iy), b = hash(ix + 1, iy), c = hash(ix, iy + 1), d = hash(ix + 1, iy + 1);
        double top = a + (b - a) * sx, bottom = c + (d - c) * sx;
        return top + (bottom - top) * sy;
    }

    static double noise1(double x) { return noise2(x, 0.37); }
}
