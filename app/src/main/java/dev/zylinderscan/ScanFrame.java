package dev.zylinderscan;

/**
 * One captured camera image with its ARCore geometry, in the local anchor frame (metres).
 *
 * Conventions (ARCore Camera.getPose(), relative to the CPU image readout):
 *   camera axes: +x right along image rows, +y up (against image v), -z viewing direction.
 *   pixel (u, v) of a camera-space point p with p.z < 0:  u = cx + fx * p.x / -p.z,  v = cy - fy * p.y / -p.z.
 *   rotation (row-major 3x3) and translation map camera to anchor: X = R p + t.
 *   up: unit gravity-up vector in anchor coordinates (ARCore world +Y), or null when unknown.
 * gray holds luminance (the Y plane), row-major, width * height bytes, no padding.
 */
final class ScanFrame {
    final int index;
    final long timestampNs;
    final int width;
    final int height;
    final byte[] gray;
    final double fx, fy, cx, cy;
    final double[] rotation;
    final double[] translation;
    final double[] up;

    ScanFrame(int index, long timestampNs, int width, int height, byte[] gray,
            double fx, double fy, double cx, double cy, double[] rotation, double[] translation, double[] up) {
        if (gray.length < width * height) throw new IllegalArgumentException("gray buffer too small");
        this.index = index;
        this.timestampNs = timestampNs;
        this.width = width;
        this.height = height;
        this.gray = gray;
        this.fx = fx;
        this.fy = fy;
        this.cx = cx;
        this.cy = cy;
        this.rotation = rotation.clone();
        this.translation = translation.clone();
        this.up = up == null ? null : Geo.unit(up);
    }

    /** Builds the rotation from an ARCore quaternion [x, y, z, w]. */
    static double[] rotationFromQuaternion(double[] xyzw) {
        return Geo.quatToMat(xyzw[0], xyzw[1], xyzw[2], xyzw[3]);
    }

    double[] center() { return translation.clone(); }

    /** Viewing direction (camera -z) in anchor coordinates. */
    double[] forward() { return new double[]{-rotation[2], -rotation[5], -rotation[8]}; }

    double[] toCamera(double[] world) { return Geo.mulT(rotation, Geo.sub(world, translation)); }

    /** Direction (not point) from anchor into camera coordinates. */
    double[] toCameraDirection(double[] dir) { return Geo.mulT(rotation, dir); }

    double[] toWorld(double[] camera) { return Geo.add(Geo.mul(rotation, camera), translation); }

    /** Pixel {u, v, depth} of a world point, or null when it is behind the camera. */
    double[] project(double[] world) {
        double[] p = toCamera(world);
        double depth = -p[2];
        if (depth <= 1e-6) return null;
        return new double[]{cx + fx * p[0] / depth, cy - fy * p[1] / depth, depth};
    }

    /** Unit ray direction in anchor coordinates through pixel (u, v). */
    double[] ray(double u, double v) {
        return Geo.unit(Geo.mul(rotation, new double[]{(u - cx) / fx, -(v - cy) / fy, -1}));
    }

    boolean inside(double u, double v, double margin) {
        return u >= margin && v >= margin && u <= width - 1 - margin && v <= height - 1 - margin;
    }

    /** Bilinear luminance sample; NaN outside the image. */
    double sample(double u, double v) {
        if (!(u >= 0 && v >= 0 && u <= width - 1 && v <= height - 1)) return Double.NaN;
        int x = Math.min((int) u, width - 2), y = Math.min((int) v, height - 2);
        double fu = u - x, fv = v - y;
        int i = y * width + x;
        double a = gray[i] & 0xff, b = gray[i + 1] & 0xff, c = gray[i + width] & 0xff, d = gray[i + width + 1] & 0xff;
        return (a * (1 - fu) + b * fu) * (1 - fv) + (c * (1 - fu) + d * fu) * fv;
    }
}
