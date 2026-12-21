package dev.zylinderscan;

/** Small vector and matrix helpers. Vectors are double[3], matrices row-major double[9]. */
final class Geo {
    // The analysis uses StrictMath and these fixed factors instead of Math.sin, Math.toRadians and the like: Math may
    // differ in the last bit between Java runtimes and phones, and one bit could flip a decision (ZIP 20261221-134153:
    // right side 32.41 mm on a Pixel 7a, 32.57 on a PC, 33.50 on the emulator). StrictMath gives the same bits everywhere.
    private static final double DEG_TO_RAD = 0.017453292519943295, RAD_TO_DEG = 57.29577951308232;

    /** Degrees to radians, as Math.toRadians on Java 9+, the same on every runtime. */
    static double rad(double deg) {
        return deg * DEG_TO_RAD;
    }

    /** Radians to degrees, as Math.toDegrees on Java 9+, the same on every runtime. */
    static double deg(double rad) {
        return rad * RAD_TO_DEG;
    }

    private Geo() {}

    static double[] v(double x, double y, double z) { return new double[]{x, y, z}; }
    static double[] add(double[] a, double[] b) { return new double[]{a[0] + b[0], a[1] + b[1], a[2] + b[2]}; }
    static double[] sub(double[] a, double[] b) { return new double[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]}; }
    static double[] scale(double[] a, double s) { return new double[]{a[0] * s, a[1] * s, a[2] * s}; }
    static double[] axpy(double[] a, double s, double[] b) { return new double[]{a[0] + s * b[0], a[1] + s * b[1], a[2] + s * b[2]}; }
    static double dot(double[] a, double[] b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }
    static double[] cross(double[] a, double[] b) {
        return new double[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }
    static double norm(double[] a) { return Math.sqrt(dot(a, a)); }
    static double[] unit(double[] a) {
        double n = norm(a);
        if (!(n > 0)) throw new IllegalArgumentException("zero vector");
        return scale(a, 1 / n);
    }
    static double angleDeg(double[] a, double[] b) {
        double c = dot(a, b) / (norm(a) * norm(b));
        return Geo.deg(StrictMath.acos(Math.max(-1, Math.min(1, c))));
    }

    static double[] mul(double[] m, double[] x) {
        return new double[]{m[0] * x[0] + m[1] * x[1] + m[2] * x[2],
                m[3] * x[0] + m[4] * x[1] + m[5] * x[2],
                m[6] * x[0] + m[7] * x[1] + m[8] * x[2]};
    }
    static double[] mulT(double[] m, double[] x) {
        return new double[]{m[0] * x[0] + m[3] * x[1] + m[6] * x[2],
                m[1] * x[0] + m[4] * x[1] + m[7] * x[2],
                m[2] * x[0] + m[5] * x[1] + m[8] * x[2]};
    }
    static double[] matMul(double[] a, double[] b) {
        double[] r = new double[9];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
            r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j];
        }
        return r;
    }
    static double[] transpose(double[] m) {
        return new double[]{m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]};
    }

    /** Rotation matrix from a unit quaternion stored as [x, y, z, w] (ARCore order). */
    static double[] quatToMat(double x, double y, double z, double w) {
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        x /= n; y /= n; z /= n; w /= n;
        return new double[]{
                1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
                2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
                2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)};
    }

    /** Rotation by angle (rad) about a unit axis (Rodrigues). */
    static double[] axisAngle(double[] axis, double angle) {
        double[] k = unit(axis);
        double c = StrictMath.cos(angle), s = StrictMath.sin(angle), t = 1 - c;
        return new double[]{
                t * k[0] * k[0] + c, t * k[0] * k[1] - s * k[2], t * k[0] * k[2] + s * k[1],
                t * k[0] * k[1] + s * k[2], t * k[1] * k[1] + c, t * k[1] * k[2] - s * k[0],
                t * k[0] * k[2] - s * k[1], t * k[1] * k[2] + s * k[0], t * k[2] * k[2] + c};
    }

    /** Two unit vectors that complete n to a right-handed orthonormal basis (e1, e2, n). */
    static double[][] basis(double[] n) {
        double[] u = unit(n);
        double[] helper = Math.abs(u[0]) < 0.7 ? v(1, 0, 0) : v(0, 1, 0);
        double[] e1 = unit(cross(helper, u));
        double[] e2 = cross(u, e1);
        return new double[][]{e1, e2};
    }

    /** Solves A x = b in place by Gaussian elimination with partial pivoting; null if singular. */
    static double[] solve(double[][] a, double[] b) {
        int n = b.length;
        double[][] m = new double[n][];
        for (int i = 0; i < n; i++) m[i] = a[i].clone();
        double[] x = b.clone();
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int r = col + 1; r < n; r++) if (Math.abs(m[r][col]) > Math.abs(m[pivot][col])) pivot = r;
            if (Math.abs(m[pivot][col]) < 1e-300) return null;
            double[] tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp;
            double tb = x[col]; x[col] = x[pivot]; x[pivot] = tb;
            for (int r = col + 1; r < n; r++) {
                double f = m[r][col] / m[col][col];
                if (f == 0) continue;
                for (int c = col; c < n; c++) m[r][c] -= f * m[col][c];
                x[r] -= f * x[col];
            }
        }
        for (int r = n - 1; r >= 0; r--) {
            double s = x[r];
            for (int c = r + 1; c < n; c++) s -= m[r][c] * x[c];
            x[r] = s / m[r][r];
        }
        return x;
    }

    /** Closest points of two rays; returns {midpoint xyz, gap, s, t} or null when nearly parallel. */
    static double[] closestRays(double[] o1, double[] d1, double[] o2, double[] d2) {
        double[] w = sub(o1, o2);
        double a = dot(d1, d1), b = dot(d1, d2), c = dot(d2, d2), d = dot(d1, w), e = dot(d2, w);
        double den = a * c - b * b;
        if (den < 1e-12 * a * c) return null;
        double s = (b * e - c * d) / den, t = (a * e - b * d) / den;
        double[] p1 = axpy(o1, s, d1), p2 = axpy(o2, t, d2);
        double[] mid = scale(add(p1, p2), 0.5);
        return new double[]{mid[0], mid[1], mid[2], norm(sub(p1, p2)), s, t};
    }

    static double median(double[] values, int count) {
        double[] c = java.util.Arrays.copyOf(values, count);
        java.util.Arrays.sort(c);
        if (count == 0) return Double.NaN;
        return count % 2 == 1 ? c[count / 2] : 0.5 * (c[count / 2 - 1] + c[count / 2]);
    }
}
