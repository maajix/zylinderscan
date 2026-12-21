package dev.zylinderscan;

/** Thinned edge points of one frame, found on a 2x2-averaged copy; coordinates in full-resolution pixels. */
final class EdgeMap {
    final int count;
    final float[] u, v, nx, ny, mag;

    private EdgeMap(int count, float[] u, float[] v, float[] nx, float[] ny, float[] mag) {
        this.count = count;
        this.u = u;
        this.v = v;
        this.nx = nx;
        this.ny = ny;
        this.mag = mag;
    }

    /** Sobel gradient on the half-resolution image, non-maximum suppression, magnitude threshold in DN per half-res pixel. */
    static EdgeMap detect(ScanFrame f, float threshold) {
        return detect(f, threshold, 0, 0, f.width / 2, f.height / 2);
    }

    /**
     * As detect(f, threshold), but only inside the half-resolution box [x0, x1) x [y0, y1) (clamped to the image);
     * the outer two pixels of the box carry no edges. The whole box gives exactly detect(f, threshold).
     */
    static EdgeMap detect(ScanFrame f, float threshold, int x0, int y0, int x1, int y1) {
        x0 = Math.max(0, x0);
        y0 = Math.max(0, y0);
        x1 = Math.min(f.width / 2, x1);
        y1 = Math.min(f.height / 2, y1);
        int w = x1 - x0, h = y1 - y0, fullW = f.width;
        if (w < 5 || h < 5) return new EdgeMap(0, new float[0], new float[0], new float[0], new float[0], new float[0]);
        if (Native.AVAILABLE) {
            int cap = Math.max(1024, w * h / 6);
            float[] ou = new float[cap], ov = new float[cap], onx = new float[cap], ony = new float[cap], om = new float[cap];
            int n = Native.edges(f.gray, f.width, threshold, x0, y0, x1, y1, ou, ov, onx, ony, om);
            if (n >= 0) return new EdgeMap(n, ou, ov, onx, ony, om);
        }
        byte[] g = f.gray;
        float[] img = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = 2 * (y + y0) * fullW;
            for (int x = 0; x < w; x++) {
                int i = row + 2 * (x + x0);
                img[y * w + x] = ((g[i] & 0xff) + (g[i + 1] & 0xff) + (g[i + fullW] & 0xff) + (g[i + fullW + 1] & 0xff)) * 0.25f;
            }
        }
        float[] gx = new float[w * h], gy = new float[w * h], m = new float[w * h];
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x;
                float a = img[i - w - 1], b = img[i - w], c = img[i - w + 1], d = img[i - 1], e = img[i + 1];
                float p = img[i + w - 1], q = img[i + w], r = img[i + w + 1];
                float sx = (c + 2 * e + r - a - 2 * d - p) * 0.125f;
                float sy = (p + 2 * q + r - a - 2 * b - c) * 0.125f;
                gx[i] = sx;
                gy[i] = sy;
                m[i] = (float) Math.sqrt(sx * sx + sy * sy);
            }
        }
        int cap = Math.max(1024, w * h / 6);
        float[] ou = new float[cap], ov = new float[cap], onx = new float[cap], ony = new float[cap], om = new float[cap];
        int n = 0;
        for (int y = 2; y < h - 2; y++) {
            for (int x = 2; x < w - 2; x++) {
                int i = y * w + x;
                float mm = m[i];
                if (mm < threshold) continue;
                float ax = Math.abs(gx[i]), ay = Math.abs(gy[i]);
                int o;
                if (ax > 2.414f * ay) o = 1;
                else if (ay > 2.414f * ax) o = w;
                else o = gx[i] * gy[i] > 0 ? w + 1 : w - 1;
                if (mm < m[i - o] || mm <= m[i + o]) continue;
                if (n == cap) break;
                ou[n] = 2 * (x + x0) + 0.5f;
                ov[n] = 2 * (y + y0) + 0.5f;
                onx[n] = gx[i] / mm;
                ony[n] = gy[i] / mm;
                om[n] = mm;
                n++;
            }
        }
        return new EdgeMap(n, ou, ov, onx, ony, om);
    }

    /** Keeps at most max points, evenly strided. */
    EdgeMap subsample(int max) {
        if (count <= max) return trimmed();
        float[] su = new float[max], sv = new float[max], snx = new float[max], sny = new float[max], sm = new float[max];
        double step = (double) count / max;
        for (int k = 0; k < max; k++) {
            int i = (int) (k * step);
            su[k] = u[i];
            sv[k] = v[i];
            snx[k] = nx[i];
            sny[k] = ny[i];
            sm[k] = mag[i];
        }
        return new EdgeMap(max, su, sv, snx, sny, sm);
    }

    private EdgeMap trimmed() {
        return new EdgeMap(count, java.util.Arrays.copyOf(u, count), java.util.Arrays.copyOf(v, count),
                java.util.Arrays.copyOf(nx, count), java.util.Arrays.copyOf(ny, count), java.util.Arrays.copyOf(mag, count));
    }
}
