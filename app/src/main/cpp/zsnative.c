// Native kernels of the analysis. Every function computes the same IEEE double operations in the same order as the
// Java code it replaces (built with -ffp-contract=off and without fast-math), so results are bit-identical; see
// Native.java for the Java side and the fallback.
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>

typedef union { double d; uint64_t u; } dbits;

static inline int32_t hi_word(double x) { dbits b; b.d = x; return (int32_t) (b.u >> 32); }

static inline double with_hi(double x, int32_t hi) {
    dbits b;
    b.d = x;
    b.u = ((uint64_t) (uint32_t) hi << 32) | (b.u & 0xffffffffu);
    return b.d;
}

// java.lang.Math.hypot: fdlibm e_hypot (OpenJDK FdLibm.Hypot, Android StrictMath.hypot).
static double fd_hypot(double x, double y) {
    double a = fabs(x), b = fabs(y);
    if (!isfinite(a) || !isfinite(b)) {
        if (isinf(a) || isinf(b)) return INFINITY;
        return a + b;
    }
    if (b > a) { double t = a; a = b; b = t; }
    int32_t ha = hi_word(a), hb = hi_word(b);
    if ((ha - hb) > 0x3c00000) return a + b;
    int k = 0;
    if (a > 0x1.00000ffffffffp500) {
        ha -= 0x25800000;
        hb -= 0x25800000;
        a = a * 0x1.0p-600;
        b = b * 0x1.0p-600;
        k += 600;
    }
    double t1, t2;
    if (b < 0x1.0p-500) {
        if (b < 0x1.0p-1022) {
            if (b == 0.0) return a;
            t1 = 0x1.0p1022;
            b *= t1;
            a *= t1;
            k -= 1022;
        } else {
            ha += 0x25800000;
            hb += 0x25800000;
            a = a * 0x1.0p600;
            b = b * 0x1.0p600;
            k -= 600;
        }
    }
    double w = a - b;
    if (w > b) {
        t1 = with_hi(0.0, ha);
        t2 = a - t1;
        w = sqrt(t1 * t1 - (b * (-b) - t2 * (a + t1)));
    } else {
        double y1, y2;
        a = a + a;
        y1 = with_hi(0.0, hb);
        y2 = b - y1;
        t1 = with_hi(0.0, ha + 0x00100000);
        t2 = a - t1;
        w = sqrt(t1 * y1 - (w * (-w) - (t1 * y2 + t2 * b)));
    }
    if (k != 0) return ldexp(1.0, k) * w;
    return w;
}

// Java's (int) cast of a double.
static inline int32_t j_d2i(double d) {
    if (d != d) return 0;
    if (d >= 2147483647.0) return INT32_MAX;
    if (d <= -2147483648.0) return INT32_MIN;
    return (int32_t) d;
}

// (int) Math.floor((x - min) / 1.5). Multiplying by 2/3 is within 2e-10 of the quotient for |q| < 1e6; a product
// further than 1e-9 from an integer therefore has the same floor as the correctly rounded quotient. Others divide.
static inline int32_t cell_of(double x, double min) {
    double y = x - min;
    double q = y * (2.0 / 3.0);
    double f = floor(q);
    double d = q - f;
    if (d > 1e-9 && d < 1 - 1e-9 && fabs(q) < 1e6) return (int32_t) f;
    return j_d2i(floor(y / 1.5));
}

// ---------------------------------------------------------------- RosetteFinder.votesAt

#define ROW 9
#define R_MIN 19
#define B_MIN (-150.0)
#define C_MIN (-118.0)
#define CELL 1.5

typedef struct {
    size_t cells, layers;
    uint16_t *acc;      // votes [layers * cells]
    int32_t *best, *box;
} Scratch;

static pthread_key_t scratch_key;
static pthread_once_t scratch_once = PTHREAD_ONCE_INIT;

static void scratch_free(void *p) {
    Scratch *s = (Scratch *) p;
    if (!s) return;
    free(s->acc);
    free(s->best);
    free(s->box);
    free(s);
}

static void scratch_init(void) { pthread_key_create(&scratch_key, scratch_free); }

static Scratch *scratch_get(size_t cells, size_t layers) {
    pthread_once(&scratch_once, scratch_init);
    Scratch *s = (Scratch *) pthread_getspecific(scratch_key);
    if (s && s->cells == cells && s->layers == layers) return s;
    scratch_free(s);
    pthread_setspecific(scratch_key, NULL);
    s = (Scratch *) calloc(1, sizeof(Scratch));
    if (!s) return NULL;
    s->cells = cells;
    s->layers = layers;
    s->acc = (uint16_t *) malloc(cells * layers * sizeof(uint16_t));
    s->best = (int32_t *) malloc(cells * 4);
    s->box = (int32_t *) calloc(cells, 4);
    if (!s->acc || !s->best || !s->box) {
        scratch_free(s);
        return NULL;
    }
    pthread_setspecific(scratch_key, s);
    return s;
}

// Fixed point for the vote cells: 22 fraction bits, so quotients up to 2^9 cells fit an int32.
#define FX_BITS 22
#define FX_ONE (1 << FX_BITS)
#define FX_MASK (FX_ONE - 1)
// A cell index from the fixed-point quotient is only trusted further than FX_NEAR units (1.5e-5 cells) from a cell
// border; the approximation is within 32 units of the correctly rounded quotient (see vote_plane).
#define FX_NEAR 64
// A centre further than this many cells outside the grid cannot vote: the largest radius is 42 mm = 28 cells.
#define REACH 30
#define LINE 6
#define DIR 3

// What the votes of a row have in common on every plane. A row's edge point moves along a straight line with s and its
// normal keeps its direction, so both are worked out once per row and not once per row and plane.
// lines: {on, qb at s = 0, qb per mm, the same for qc, smallest |s - on|}, q in cells; dirs: {sign, normal b, normal c}
// in fixed point per mm radius. sign: that of s - on for which both rays meet the plane; 0: never; 2: always exact.
static void votes_prep(const double *rows, int nRows, double *lines, int32_t *dirs) {
    for (int k = 0; k < nRows; k++) {
        const double *o = rows + (size_t) ROW * k;
        double *q = lines + (size_t) LINE * k;
        int32_t *w = dirs + (size_t) DIR * k;
        double sb = o[4] / o[3], sc = o[5] / o[3], db = o[7] / o[6] - sb, dc = o[8] / o[6] - sc;
        double dl = sqrt(db * db + dc * dc);
        memset(q, 0, LINE * sizeof(double));
        w[0] = 2;
        w[1] = w[2] = 0;
        if ((o[3] > 0 && o[6] < 0) || (o[3] < 0 && o[6] > 0)) {
            w[0] = 0;
            continue;
        }
        if (!(o[3] * o[6] > 0 && dl > 1e-5 && fabs(sb) < 1e3 && fabs(sc) < 1e3
                && fabs(o[0]) < 4096 && fabs(o[1]) < 4096 && fabs(o[2]) < 4096)) continue;
        double sg = o[3] > 0 ? 1.0 : -1.0, f = sg / dl * (2.0 / 3.0) * (double) FX_ONE;
        q[0] = o[0];
        q[1] = (o[1] - o[0] * sb - B_MIN) * (2.0 / 3.0);
        q[2] = sb * (2.0 / 3.0);
        q[3] = (o[2] - o[0] * sc - C_MIN) * (2.0 / 3.0);
        q[4] = sc * (2.0 / 3.0);
        q[5] = 1e-4 / dl;
        w[0] = o[3] > 0 ? 1 : -1;
        w[1] = (int32_t) lrint(-dc * f);
        w[2] = (int32_t) lrint(db * f);
    }
}

// The votes of one row in direction sg exactly as the Java loop computes them.
static void votes_exact(double s, const double *o, double sg, int nb, int nc, int nr, uint16_t *acc) {
    double t = (s - o[0]) / o[3];
    if (t <= 0) return;
    double b = o[1] + t * o[4], c = o[2] + t * o[5];
    double t2 = (s - o[0]) / o[6];
    if (t2 <= 0) return;
    double b2 = o[1] + t2 * o[7], c2 = o[2] + t2 * o[8];
    double tb = b2 - b, tc = c2 - c, tl = fd_hypot(tb, tc);
    if (tl < 1e-9) return;
    double ub = -tc / tl, uc = tb / tl;
    size_t cells = (size_t) nb * nc;
    for (int ri = 0; ri < nr; ri++) {
        double r = sg * (double) (R_MIN + ri);
        int32_t i = cell_of(b + r * ub, B_MIN), j = cell_of(c + r * uc, C_MIN);
        if (i < 0 || j < 0 || i >= nb || j >= nc) continue;
        acc[(size_t) ri * cells + (size_t) i * nc + j]++;
    }
}

// Votes of all rows on the plane at s into acc; per cell the best count over the radii (each with its two neighbours)
// into best. Counts do not depend on the order of the votes. Returns 0 when a count could pass 16 bits.
//
// Java computes per vote q = fl(fl(fl(b + fl(r * ub)) + 150) / 1.5) and takes floor(q). Here q is approximated in
// fixed point as A + r * K, A from the row's line at s, K its rounded normal. In units of 2^-22 cells: rounding A and K
// is at most 0.5 + 42 * 0.5; the normal is within 1e-7 of Java's (the row's line at least 1e-4 mm long, positions below
// 4 m, slopes below 1000), which is 10 units at 42 mm; A adds less than 0.1. So the approximation is within 32 units of
// q. Where it lies further than FX_NEAR units from every integer, both have the same floor; otherwise the row's votes
// in that direction are computed exactly.
static int vote_plane(double s, const double *rows, int nRows, const double *lines, const int32_t *dirs, int nb, int nc,
        int nr, uint16_t *acc, int32_t *best) {
    size_t cells = (size_t) nb * nc;
    memset(acc, 0, cells * nr * sizeof(uint16_t));
    const int32_t endB = nb << FX_BITS, endC = nc << FX_BITS, margin = 1 << 12;
    uint32_t idx[64];
    int32_t ib[64], ic[64];
    // A row adds at most one vote to a count: its two directions vote on opposite sides of the edge point.
    int check = 65535;
    for (int k = 0; k < nRows; k++) {
        if (k == check) {
            uint16_t most = 0;
            for (size_t i = 0; i < cells * nr; i++) most = acc[i] > most ? acc[i] : most;
            if (most > 60000) return 0;
            check = k + (65535 - most);
        }
        const double *o = rows + (size_t) ROW * k, *q = lines + (size_t) LINE * k;
        const int32_t *w = dirs + (size_t) DIR * k;
        if (w[0] == 0) continue;
        double ds = s - q[0];
        if (w[0] == 2 || fabs(ds) < q[5]) {
            votes_exact(s, o, -1.0, nb, nc, nr, acc);
            votes_exact(s, o, 1.0, nb, nc, nr, acc);
            continue;
        }
        if (ds * (double) w[0] < 0) continue;
        double ab = q[1] + s * q[2], ac = q[3] + s * q[4];
        if (!(ab > -REACH && ab < nb + REACH && ac > -REACH && ac < nc + REACH)) continue;
        int32_t Ab = (int32_t) (ab * (double) FX_ONE + (ab < 0 ? -0.5 : 0.5));
        int32_t Ac = (int32_t) (ac * (double) FX_ONE + (ac < 0 ? -0.5 : 0.5));
        for (int h = -1; h <= 1; h += 2) {
            int32_t Kb = h * w[1], Kc = h * w[2];
            int32_t b0 = Ab + R_MIN * Kb, b1 = b0 + (nr - 1) * Kb, c0 = Ac + R_MIN * Kc, c1 = c0 + (nr - 1) * Kc;
            int32_t bl = b0 < b1 ? b0 : b1, bh = b0 < b1 ? b1 : b0, cl = c0 < c1 ? c0 : c1, ch = c0 < c1 ? c1 : c0;
            // q is linear in r: the end radii decide for all of them.
            if (bh < -margin || bl > endB + margin || ch < -margin || cl > endC + margin) continue;
            int inside = bl > margin && bh < endB - margin && cl > margin && ch < endC - margin;
            uint32_t near = 0;
            if (inside) {
                for (int ri = 0; ri < nr; ri++) {
                    int32_t qb = b0 + ri * Kb, qc = c0 + ri * Kc;
                    near |= (uint32_t) (((qb + FX_NEAR) & FX_MASK) < 2 * FX_NEAR) | (uint32_t) (((qc + FX_NEAR) & FX_MASK) < 2 * FX_NEAR);
                    idx[ri] = (uint32_t) ri * (uint32_t) cells + (uint32_t) (qb >> FX_BITS) * (uint32_t) nc + (uint32_t) (qc >> FX_BITS);
                }
                if (!near) for (int ri = 0; ri < nr; ri++) acc[idx[ri]]++;
            } else {
                for (int ri = 0; ri < nr; ri++) {
                    int32_t qb = b0 + ri * Kb, qc = c0 + ri * Kc;
                    near |= (uint32_t) (((qb + FX_NEAR) & FX_MASK) < 2 * FX_NEAR) | (uint32_t) (((qc + FX_NEAR) & FX_MASK) < 2 * FX_NEAR);
                    ib[ri] = qb >> FX_BITS;
                    ic[ri] = qc >> FX_BITS;
                }
                if (!near) {
                    for (int ri = 0; ri < nr; ri++) {
                        if ((uint32_t) ib[ri] >= (uint32_t) nb || (uint32_t) ic[ri] >= (uint32_t) nc) continue;
                        acc[(size_t) ri * cells + (size_t) ib[ri] * nc + ic[ri]]++;
                    }
                }
            }
            if (near) votes_exact(s, o, (double) h, nb, nc, nr, acc);
        }
    }
    memset(best, 0, cells * 4);
    for (int ri = 0; ri < nr; ri++) {
        const uint16_t *a = acc + (size_t) ri * cells;
        const uint16_t *lo = ri > 0 ? a - cells : NULL, *hi = ri < nr - 1 ? a + cells : NULL;
        if (lo && hi) {
            for (size_t i = 0; i < cells; i++) { int32_t v = (int32_t) a[i] + lo[i] + hi[i]; best[i] = v > best[i] ? v : best[i]; }
        } else {
            const uint16_t *n = lo ? lo : hi;
            for (size_t i = 0; i < cells; i++) { int32_t v = (int32_t) a[i] + (n ? n[i] : 0); best[i] = v > best[i] ? v : best[i]; }
        }
    }
    return 1;
}

// The first radius bin whose smoothed count is the cell's best (0 for a cell without votes).
static int best_radius(const uint16_t *acc, size_t cells, int nr, size_t cell, int32_t best) {
    for (int ri = 0; ri < nr && best > 0; ri++) {
        const uint16_t *a = acc + (size_t) ri * cells + cell;
        int32_t v = a[0];
        if (ri > 0) v += *(a - cells);
        if (ri < nr - 1) v += *(a + cells);
        if (v == best) return ri;
    }
    return 0;
}

// Returns the number of peaks written to out as {b, c, r, score} (at most 5, strongest first, ties in cell order),
// or with maxOnly the strongest peak's score (0 without one) in out[0] and 1. Returns -1 when memory ran out or a count
// could overflow (the caller then uses the Java loop).
static int votes_at(double s, const double *rows, int nRows, const double *lines, const int32_t *dirs, int nb, int nc,
        int nr, int maxOnly, double *out) {
    size_t cells = (size_t) nb * nc;
    Scratch *sc = scratch_get(cells, (size_t) nr);
    if (!sc) return -1;
    int32_t *best = sc->best, *box = sc->box;
    if (!vote_plane(s, rows, nRows, lines, dirs, nb, nc, nr, sc->acc, best)) return -1;
    int32_t top = 0;
    for (int ib = 1; ib < nb - 1; ib++) {
        for (int ic = 1; ic < nc - 1; ic++) {
            int32_t sum = 0;
            for (int db = -1; db <= 1; db++) for (int dc = -1; dc <= 1; dc++) sum += best[(ib + db) * nc + ic + dc];
            box[ib * nc + ic] = sum;
            if (sum > top) top = sum;
        }
    }
    if (maxOnly) {
        out[0] = top >= 20 ? (double) top : 0;
        return 1;
    }
    int nms = (int) lround(16 / CELL);
    int count = 0;
    double pk[5][4];
    for (int ib = 1; ib < nb - 1; ib++) {
        for (int ic = 1; ic < nc - 1; ic++) {
            int32_t v = box[ib * nc + ic];
            if (v < 20) continue;
            if (v < box[(ib - 1) * nc + ic] || v < box[(ib + 1) * nc + ic] || v < box[ib * nc + ic - 1] || v < box[ib * nc + ic + 1]) continue;
            int max = 1;
            for (int db = -nms; db <= nms && max; db++) {
                for (int dc = -nms; dc <= nms; dc++) {
                    int jb = ib + db, jc = ic + dc;
                    if (jb < 0 || jc < 0 || jb >= nb || jc >= nc || (db == 0 && dc == 0)) continue;
                    int32_t o = box[jb * nc + jc];
                    if (o > v || (o == v && (jb * nc + jc) < ib * nc + ic)) {
                        max = 0;
                        break;
                    }
                }
            }
            if (!max) continue;
            double wb = 0, wc = 0, ws = 0;
            for (int db = -1; db <= 1; db++) {
                for (int dc = -1; dc <= 1; dc++) {
                    double w = (double) best[(ib + db) * nc + ic + dc];
                    wb += w * (double) db;
                    wc += w * (double) dc;
                    ws += w;
                }
            }
            double b = B_MIN + ((double) ib + 0.5 + wb / ws) * CELL, c = C_MIN + ((double) ic + 0.5 + wc / ws) * CELL;
            double score = (double) v;
            // Stable top five by score (a later equal score goes after the earlier one).
            int at = count < 5 ? count : 5;
            while (at > 0 && pk[at - 1][3] < score) at--;
            if (at >= 5) continue;
            int last = count < 5 ? count : 4;
            for (int m = last; m > at; m--) memcpy(pk[m], pk[m - 1], sizeof(pk[0]));
            pk[at][0] = b;
            pk[at][1] = c;
            pk[at][2] = (double) (R_MIN + best_radius(sc->acc, cells, nr, (size_t) ib * nc + ic, best[ib * nc + ic]));
            pk[at][3] = score;
            if (count < 5) count++;
        }
    }
    memcpy(out, pk, sizeof(double) * 4 * count);
    return count;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_votesPrep(JNIEnv *env, jclass cls, jdoubleArray jrows, jint nRows,
        jdoubleArray jlines, jintArray jdirs) {
    (void) cls;
    double *rows = (double *) (*env)->GetPrimitiveArrayCritical(env, jrows, NULL);
    double *lines = rows ? (double *) (*env)->GetPrimitiveArrayCritical(env, jlines, NULL) : NULL;
    int32_t *dirs = lines ? (int32_t *) (*env)->GetPrimitiveArrayCritical(env, jdirs, NULL) : NULL;
    if (dirs) votes_prep(rows, nRows, lines, dirs);
    if (dirs) (*env)->ReleasePrimitiveArrayCritical(env, jdirs, dirs, 0);
    if (lines) (*env)->ReleasePrimitiveArrayCritical(env, jlines, lines, 0);
    if (rows) (*env)->ReleasePrimitiveArrayCritical(env, jrows, rows, JNI_ABORT);
    return dirs ? 0 : -1;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_votes(JNIEnv *env, jclass cls, jdouble s, jdoubleArray jrows,
        jint nRows, jdoubleArray jlines, jintArray jdirs, jint nb, jint nc, jint nr, jboolean maxOnly, jdoubleArray jout) {
    (void) cls;
    if (nr < 1 || nr > 64 || nb < 3 || nc < 3 || nb > 400 || nc > 400) return -1;
    double out[20];
    double *rows = (double *) (*env)->GetPrimitiveArrayCritical(env, jrows, NULL);
    double *lines = rows ? (double *) (*env)->GetPrimitiveArrayCritical(env, jlines, NULL) : NULL;
    int32_t *dirs = lines ? (int32_t *) (*env)->GetPrimitiveArrayCritical(env, jdirs, NULL) : NULL;
    int n = dirs ? votes_at(s, rows, nRows, lines, dirs, nb, nc, nr, maxOnly, out) : -1;
    if (dirs) (*env)->ReleasePrimitiveArrayCritical(env, jdirs, dirs, JNI_ABORT);
    if (lines) (*env)->ReleasePrimitiveArrayCritical(env, jlines, lines, JNI_ABORT);
    if (rows) (*env)->ReleasePrimitiveArrayCritical(env, jrows, rows, JNI_ABORT);
    if (n > 0) (*env)->SetDoubleArrayRegion(env, jout, 0, maxOnly ? 1 : 4 * n, out);
    return n;
}


// ---------------------------------------------------------------- RosetteFinder.rows, one frame

// p: {cx, cy, fx, fy, rot[9], n0[3], up0[3], m0[3], on, ob, oc, side, sMid, bLo, bHi, cLo, cHi, maxEdges}
// Writes ROW values per kept edge to out (capacity cap rows) and returns their count; -1 for a zero ray (Java throws),
// -2 when out is too small.
static int rows_frame(const double *p, const float *u, const float *v, const float *nx, const float *ny, int count,
        double *out, int cap, int32_t *mine, double *mineD) {
    double cx = p[0], cy = p[1], fx = p[2], fy = p[3];
    const double *rm = p + 4;
    double na = p[13], nb0 = p[14], nc0 = p[15], ua = p[16], ub0 = p[17], uc0 = p[18], ma = p[19], mb = p[20], mc = p[21];
    double on = p[22], ob = p[23], oc = p[24], side = p[25], sMid = p[26];
    double bLo = p[27], bHi = p[28], cLo = p[29], cHi = p[30];
    int maxEdges = (int) p[31];
    int n = 0;
    for (int i = 0; i < count; i++) {
        double x = ((double) u[i] - cx) / fx, y = -((double) v[i] - cy) / fy, z = -1;
        double d0 = rm[0] * x + rm[1] * y + rm[2] * z, d1 = rm[3] * x + rm[4] * y + rm[5] * z, d2 = rm[6] * x + rm[7] * y + rm[8] * z;
        double len = sqrt(d0 * d0 + d1 * d1 + d2 * d2);
        if (!(len > 0)) return -1;
        double inv = 1 / len;
        d0 = d0 * inv;
        d1 = d1 * inv;
        d2 = d2 * inv;
        double dn = d0 * na + d1 * nb0 + d2 * nc0, db = d0 * ua + d1 * ub0 + d2 * uc0, dc = d0 * ma + d1 * mb + d2 * mc;
        if (side * dn >= -1e-3) continue;
        double t = (sMid - on) / dn;
        double b = ob + t * db, c = oc + t * dc;
        if (b < bLo || b > bHi || c < cLo || c > cHi) continue;
        mine[n] = i;
        mineD[3 * n] = dn;
        mineD[3 * n + 1] = db;
        mineD[3 * n + 2] = dc;
        n++;
    }
    int stride = (int) ceil((double) n / maxEdges);
    if (stride < 1) stride = 1;
    int rows = 0;
    for (int k = 0; k < n; k += stride) {
        int i = mine[k];
        float tu = u[i] - ny[i], tv = v[i] + nx[i];
        double x = ((double) tu - cx) / fx, y = -((double) tv - cy) / fy, z = -1;
        double d0 = rm[0] * x + rm[1] * y + rm[2] * z, d1 = rm[3] * x + rm[4] * y + rm[5] * z, d2 = rm[6] * x + rm[7] * y + rm[8] * z;
        double len = sqrt(d0 * d0 + d1 * d1 + d2 * d2);
        if (!(len > 0)) return -1;
        double inv = 1 / len;
        d0 = d0 * inv;
        d1 = d1 * inv;
        d2 = d2 * inv;
        if (rows >= cap) return -2;
        double *o = out + (size_t) ROW * rows++;
        o[0] = on;
        o[1] = ob;
        o[2] = oc;
        o[3] = mineD[3 * k];
        o[4] = mineD[3 * k + 1];
        o[5] = mineD[3 * k + 2];
        o[6] = d0 * na + d1 * nb0 + d2 * nc0;
        o[7] = d0 * ua + d1 * ub0 + d2 * uc0;
        o[8] = d0 * ma + d1 * mb + d2 * mc;
    }
    return rows;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_rowsFrame(JNIEnv *env, jclass cls, jdoubleArray jp, jfloatArray ju,
        jfloatArray jv, jfloatArray jnx, jfloatArray jny, jint count, jdoubleArray jout, jint offsetRows, jint capRows) {
    (void) cls;
    int32_t *mine = (int32_t *) malloc(sizeof(int32_t) * (count > 0 ? count : 1));
    double *mineD = (double *) malloc(sizeof(double) * 3 * (count > 0 ? count : 1));
    if (!mine || !mineD) { free(mine); free(mineD); return -3; }
    double p[32];
    (*env)->GetDoubleArrayRegion(env, jp, 0, 32, p);
    float *u = (float *) (*env)->GetPrimitiveArrayCritical(env, ju, NULL);
    float *v = (float *) (*env)->GetPrimitiveArrayCritical(env, jv, NULL);
    float *nx = (float *) (*env)->GetPrimitiveArrayCritical(env, jnx, NULL);
    float *ny = (float *) (*env)->GetPrimitiveArrayCritical(env, jny, NULL);
    double *out = (double *) (*env)->GetPrimitiveArrayCritical(env, jout, NULL);
    int r = -3;
    if (u && v && nx && ny && out) r = rows_frame(p, u, v, nx, ny, count, out + (size_t) ROW * offsetRows, capRows, mine, mineD);
    if (out) (*env)->ReleasePrimitiveArrayCritical(env, jout, out, 0);
    if (ny) (*env)->ReleasePrimitiveArrayCritical(env, jny, ny, JNI_ABORT);
    if (nx) (*env)->ReleasePrimitiveArrayCritical(env, jnx, nx, JNI_ABORT);
    if (v) (*env)->ReleasePrimitiveArrayCritical(env, jv, v, JNI_ABORT);
    if (u) (*env)->ReleasePrimitiveArrayCritical(env, ju, u, JNI_ABORT);
    free(mine);
    free(mineD);
    return r;
}

// ---------------------------------------------------------------- CylinderAnalyzer.capOffsetMm, one plane

// q: {px, py, pz, nx, ny, nz, ax, ay, az, bx, by, bz, rMax, cellMm}; origins: 3 per view; rays: {x, y, z, dn} per
// ray, views one after another (start[v] .. start[v + 1] in rays). count gets cells * cells view counts per cell.
static void cap_counts(const double *q, int views, const double *origins, const double *rays, const int32_t *start,
        int cells, int32_t *count, int32_t *last) {
    double px = q[0], py = q[1], pz = q[2], nx = q[3], ny = q[4], nz = q[5];
    double ax = q[6], ay = q[7], az = q[8], bx = q[9], by = q[10], bz = q[11], rMax = q[12], cellMm = q[13];
    memset(count, 0, sizeof(int32_t) * (size_t) cells * cells);
    for (size_t c = 0; c < (size_t) cells * cells; c++) last[c] = -1;
    for (int vi = 0; vi < views; vi++) {
        double ox = origins[3 * vi], oy = origins[3 * vi + 1], oz = origins[3 * vi + 2];
        double h = (px - ox) * nx + (py - oy) * ny + (pz - oz) * nz;
        for (int k = start[vi]; k < start[vi + 1]; k += 4) {
            double t = h / rays[k + 3];
            if (t <= 0) continue;
            double x0 = ox + rays[k] * t - px, x1 = oy + rays[k + 1] * t - py, x2 = oz + rays[k + 2] * t - pz;
            double a = (x0 * ax + x1 * ay + x2 * az) * 1000, b = (x0 * bx + x1 * by + x2 * bz) * 1000;
            if (a * a + b * b > rMax * rMax) continue;
            int32_t ia = j_d2i((a + rMax) / cellMm), ib = j_d2i((b + rMax) / cellMm);
            if (ia < 0 || ib < 0 || ia >= cells || ib >= cells) continue;
            int32_t c = ia * cells + ib;
            if (last[c] == vi) continue;
            last[c] = vi;
            count[c]++;
        }
    }
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_capCounts(JNIEnv *env, jclass cls, jdoubleArray jq, jint views,
        jdoubleArray jorigins, jdoubleArray jrays, jintArray jstart, jint cells, jintArray jcount) {
    (void) cls;
    double q[14];
    (*env)->GetDoubleArrayRegion(env, jq, 0, 14, q);
    int32_t *last = (int32_t *) malloc(sizeof(int32_t) * (size_t) cells * cells);
    if (!last) return -1;
    double *origins = (double *) (*env)->GetPrimitiveArrayCritical(env, jorigins, NULL);
    double *rays = (double *) (*env)->GetPrimitiveArrayCritical(env, jrays, NULL);
    int32_t *start = (int32_t *) (*env)->GetPrimitiveArrayCritical(env, jstart, NULL);
    int32_t *count = (int32_t *) (*env)->GetPrimitiveArrayCritical(env, jcount, NULL);
    int r = -1;
    if (origins && rays && start && count) {
        cap_counts(q, views, origins, rays, start, cells, count, last);
        r = 0;
    }
    if (count) (*env)->ReleasePrimitiveArrayCritical(env, jcount, count, 0);
    if (start) (*env)->ReleasePrimitiveArrayCritical(env, jstart, start, JNI_ABORT);
    if (rays) (*env)->ReleasePrimitiveArrayCritical(env, jrays, rays, JNI_ABORT);
    if (origins) (*env)->ReleasePrimitiveArrayCritical(env, jorigins, origins, JNI_ABORT);
    free(last);
    return r;
}

// ---------------------------------------------------------------- PoseRefiner.adjust, one Levenberg-Marquardt step

static void inv3_flat(const double *m, double *o) {
    double a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5], g = m[6], h = m[7], i = m[8];
    double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
    if (fabs(det) < 1e-30) det = 1e-30;
    double id = 1 / det;
    o[0] = (e * i - f * h) * id; o[1] = (c * h - b * i) * id; o[2] = (b * f - c * e) * id;
    o[3] = (f * g - d * i) * id; o[4] = (a * i - c * g) * id; o[5] = (c * d - a * f) * id;
    o[6] = (d * h - e * g) * id; o[7] = (b * g - a * h) * id; o[8] = (a * e - b * d) * id;
}

// PoseRefiner.cholSolve on a row-major n x n matrix; 0, or 1 when not positive definite. l: n * n scratch.
static int chol_solve(const double *a, const double *b, int n, double *l, int32_t *first, double *y, double *x) {
    memset(l, 0, sizeof(double) * (size_t) n * n);
#define A(i, j) a[(size_t) (i) * n + (j)]
#define L(i) (l + (size_t) (i) * n)
    for (int i = 0; i < n; i++) {
        int f = i;
        for (int k = 0; k < i; k++) {
            if (A(i, k) != 0 || A(k, i) != 0) { f = k; break; }
        }
        first[i] = f;
    }
    for (int i = 0; i < n; i++) {
        double *li = L(i);
        int fi = first[i];
        int j = fi;
        for (; j + 3 < i; j += 4) {
            double *l0 = L(j), *l1 = L(j + 1), *l2 = L(j + 2), *l3 = L(j + 3);
            double s0 = 0.5 * (A(i, j) + A(j, i)), s1 = 0.5 * (A(i, j + 1) + A(j + 1, i));
            double s2 = 0.5 * (A(i, j + 2) + A(j + 2, i)), s3 = 0.5 * (A(i, j + 3) + A(j + 3, i));
            int m01 = first[j] < first[j + 1] ? first[j] : first[j + 1];
            int m23 = first[j + 2] < first[j + 3] ? first[j + 2] : first[j + 3];
            int mm = m01 < m23 ? m01 : m23;
            int k0 = fi > mm ? fi : mm;
            for (int k = k0; k < j; k++) {
                double xk = li[k];
                s0 -= xk * l0[k];
                s1 -= xk * l1[k];
                s2 -= xk * l2[k];
                s3 -= xk * l3[k];
            }
            double v0 = s0 / l0[j];
            li[j] = v0;
            s1 -= v0 * l1[j];
            double v1 = s1 / l1[j + 1];
            li[j + 1] = v1;
            s2 -= v0 * l2[j];
            s2 -= v1 * l2[j + 1];
            double v2 = s2 / l2[j + 2];
            li[j + 2] = v2;
            s3 -= v0 * l3[j];
            s3 -= v1 * l3[j + 1];
            s3 -= v2 * l3[j + 2];
            li[j + 3] = s3 / l3[j + 3];
        }
        for (; j <= i; j++) {
            double *lj = L(j);
            double s = 0.5 * (A(i, j) + A(j, i));
            int k0 = fi > first[j] ? fi : first[j];
            for (int k = k0; k < j; k++) s -= li[k] * lj[k];
            if (i == j) {
                if (s <= 0) return 1;
                li[i] = sqrt(s);
            } else {
                li[j] = s / lj[j];
            }
        }
    }
    for (int i = 0; i < n; i++) {
        double s = b[i];
        double *li = L(i);
        for (int k = first[i]; k < i; k++) s -= li[k] * y[k];
        y[i] = s / li[i];
    }
    for (int i = n - 1; i >= 0; i--) {
        double s = y[i];
        for (int k = i + 1; k < n; k++) s -= L(k)[i] * x[k];
        x[i] = s / L(i)[i];
    }
#undef A
#undef L
    return 0;
}

// par: {lambda, huberPx, wr, wp}. intr: {fx, fy, cx, cy} per frame. Returns 0 (dx set), 1 (Cholesky failed), -1 (memory).
static int adjust_step(int n, int m, const double *intr, const double *rot, const double *cen, const double *pts,
        const int32_t *tstart, const int32_t *ofr, const double *opx, const double *dcs, const double *drs,
        const double *par, int fixPoses, double *dx, double *vInv, double *gpo, int32_t *wfo, int32_t *wcnt,
        int32_t *wseq, int32_t *wseqCnt, double *wvals) {
    double lambda = par[0], huber = par[1], wr = par[2], wp = par[3];
    int dim = 6 * n;
    double *s = (double *) calloc((size_t) dim * dim, sizeof(double));
    double *l = (double *) malloc(sizeof(double) * (size_t) dim * dim);
    double *g = (double *) calloc((size_t) dim, sizeof(double));
    double *y = (double *) malloc(sizeof(double) * (size_t) dim);
    double *rts = (double *) malloc(sizeof(double) * 9 * (size_t) n);
    int32_t *first = (int32_t *) malloc(sizeof(int32_t) * (size_t) dim);
    int maxLen = 1;
    for (int k = 0; k < m; k++) if (tstart[k + 1] - tstart[k] > maxLen) maxLen = tstart[k + 1] - tstart[k];
    double *wvk = (double *) malloc(sizeof(double) * 18 * (size_t) maxLen);
    if (!s || !l || !g || !y || !rts || !first || !wvk) {
        free(s); free(l); free(g); free(y); free(rts); free(first); free(wvk);
        return -1;
    }
    for (int i = 0; i < n; i++) {
        const double *r = rot + 9 * i;
        double *t = rts + 9 * i;
        t[0] = r[0]; t[1] = r[3]; t[2] = r[6]; t[3] = r[1]; t[4] = r[4]; t[5] = r[7]; t[6] = r[2]; t[7] = r[5]; t[8] = r[8];
    }
    for (int k = 0; k < m; k++) {
        double v[9] = {0, 0, 0, 0, 0, 0, 0, 0, 0}, gpk[3] = {0, 0, 0};
        int ts = tstart[k], len = tstart[k + 1] - ts;
        int32_t *wf = wfo + ts, *seq = wseq + ts;
        double *wb = wvals + 18 * (size_t) ts;
        memset(wb, 0, sizeof(double) * 18 * (size_t) len);
        int cnt = 0, nseq = 0;
        const double *xk = pts + 3 * k;
        for (int q = 0; q < len; q++) {
            int i = ofr[ts + q];
            const double *fi = intr + 4 * i;
            double fx = fi[0], fy = fi[1], cx = fi[2], cy = fi[3];
            const double *r = rot + 9 * i, *c = cen + 3 * i;
            double d0 = xk[0] - c[0], d1 = xk[1] - c[1], d2 = xk[2] - c[2];
            double p0 = r[0] * d0 + r[3] * d1 + r[6] * d2;
            double p1 = r[1] * d0 + r[4] * d1 + r[7] * d2;
            double p2 = r[2] * d0 + r[5] * d1 + r[8] * d2;
            if (p2 >= -1e-4) continue;
            double iz = 1 / p2;
            double u = cx - fx * p0 * iz, vv = cy + fy * p1 * iz;
            double r0 = u - opx[2 * (ts + q)], r1 = vv - opx[2 * (ts + q) + 1];
            double norm = fd_hypot(r0, r1);
            double w = norm <= huber ? 1 : huber / norm;
            double dp[2][3], px[3][3], jw[2][3], jx[2][3], jc[2][3], jcam[2][6];
            dp[0][0] = -fx * iz;
            dp[0][1] = 0;
            dp[0][2] = fx * p0 * iz * iz;
            dp[1][0] = 0;
            dp[1][1] = fy * iz;
            dp[1][2] = -fy * p1 * iz * iz;
            const double *rt = rts + 9 * i;
            px[0][0] = 0; px[0][1] = -p2; px[0][2] = p1;
            px[1][0] = p2; px[1][1] = 0; px[1][2] = -p0;
            px[2][0] = -p1; px[2][1] = p0; px[2][2] = 0;
            for (int a = 0; a < 2; a++) {
                for (int cc = 0; cc < 3; cc++) {
                    double sw = 0, sx = 0;
                    for (int b = 0; b < 3; b++) {
                        sw += dp[a][b] * px[b][cc];
                        sx += dp[a][b] * rt[b * 3 + cc];
                    }
                    jw[a][cc] = sw;
                    jx[a][cc] = sx;
                    jc[a][cc] = -sx;
                }
            }
            for (int a = 0; a < 2; a++) {
                for (int z = 0; z < 3; z++) { jcam[a][z] = jw[a][z]; jcam[a][3 + z] = jc[a][z]; }
            }
            int o = 6 * i;
            for (int a = 0; a < 6; a++) {
                double *sRow = s + (size_t) (o + a) * dim;
                for (int b = 0; b < 6; b++) sRow[o + b] += w * (jcam[0][a] * jcam[0][b] + jcam[1][a] * jcam[1][b]);
                g[o + a] += w * (jcam[0][a] * r0 + jcam[1][a] * r1);
            }
            for (int a = 0; a < 3; a++) {
                for (int b = 0; b < 3; b++) v[3 * a + b] += w * (jx[0][a] * jx[0][b] + jx[1][a] * jx[1][b]);
                gpk[a] += w * (jx[0][a] * r0 + jx[1][a] * r1);
            }
            seq[nseq++] = i;
            int slot = -1;
            for (int z = 0; z < cnt; z++) if (wf[z] == i) { slot = z; break; }
            if (slot < 0) wf[slot = cnt++] = i;
            int base = 18 * slot;
            for (int a = 0; a < 6; a++) {
                for (int b = 0; b < 3; b++) wb[base + 3 * a + b] += w * (jcam[0][a] * jx[0][b] + jcam[1][a] * jx[1][b]);
            }
        }
        for (int a = 0; a < 3; a++) v[4 * a] += 1e-9 + lambda * v[4 * a];
        inv3_flat(v, vInv + 9 * k);
        gpo[3 * k] = gpk[0];
        gpo[3 * k + 1] = gpk[1];
        gpo[3 * k + 2] = gpk[2];
        wcnt[k] = cnt;
        wseqCnt[k] = nseq;
    }
    for (int i = 0; i < n; i++) {
        for (int a = 0; a < 3; a++) {
            s[(size_t) (6 * i + a) * dim + 6 * i + a] += wr;
            g[6 * i + a] += wr * drs[3 * i + a];
            s[(size_t) (6 * i + 3 + a) * dim + 6 * i + 3 + a] += wp;
            g[6 * i + 3 + a] += wp * dcs[3 * i + a];
        }
    }
    for (int d = 0; d < dim; d++) s[(size_t) d * dim + d] += lambda * s[(size_t) d * dim + d] + 1e-12;
    if (fixPoses) {
        memset(s, 0, sizeof(double) * (size_t) dim * dim);
        for (int d = 0; d < dim; d++) s[(size_t) d * dim + d] = 1;
        memset(g, 0, sizeof(double) * (size_t) dim);
        for (int k = 0; k < m; k++) wcnt[k] = wseqCnt[k] = 0;
    }
    for (int k = 0; k < m; k++) {
        int ts = tstart[k], cnt = wcnt[k];
        const int32_t *wf = wfo + ts;
        const double *wb = wvals + 18 * (size_t) ts, *vi = vInv + 9 * k, *gpk = gpo + 3 * k;
        for (int z = 0; z < cnt; z++) {
            int o = 18 * z;
            for (int rr = 0; rr < 6; rr++) {
                for (int c = 0; c < 3; c++) {
                    wvk[o + 3 * rr + c] = wb[o + 3 * rr] * vi[c] + wb[o + 3 * rr + 1] * vi[3 + c] + wb[o + 3 * rr + 2] * vi[6 + c];
                }
            }
        }
        for (int za = 0; za < cnt; za++) {
            int oa = 6 * wf[za], ao = 18 * za;
            for (int rr = 0; rr < 6; rr++) {
                double acc = 0;
                for (int c = 0; c < 3; c++) acc += wvk[ao + 3 * rr + c] * gpk[c];
                g[oa + rr] -= acc;
            }
            for (int zb = 0; zb < cnt; zb++) {
                int ob = 6 * wf[zb], bo = 18 * zb;
                for (int rr = 0; rr < 6; rr++) {
                    double *sRow = s + (size_t) (oa + rr) * dim;
                    int ar = ao + 3 * rr;
                    for (int c = 0; c < 6; c++) {
                        int bc = bo + 3 * c;
                        double acc = 0;
                        for (int z = 0; z < 3; z++) acc += wvk[ar + z] * wb[bc + z];
                        sRow[ob + c] -= acc;
                    }
                }
            }
        }
    }
    int r = chol_solve(s, g, dim, l, first, y, dx);
    free(s); free(l); free(g); free(y); free(rts); free(first); free(wvk);
    return r;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_adjustStep(JNIEnv *env, jclass cls, jint n, jint m,
        jdoubleArray jintr, jdoubleArray jrot, jdoubleArray jcen, jdoubleArray jpts, jintArray jtstart, jintArray jofr,
        jdoubleArray jopx, jdoubleArray jdcs, jdoubleArray jdrs, jdoubleArray jpar, jboolean fixPoses, jdoubleArray jdx,
        jdoubleArray jvinv, jdoubleArray jgp, jintArray jwf, jintArray jwcnt, jintArray jwseq, jintArray jwseqCnt,
        jdoubleArray jwvals) {
    (void) cls;
    jarray arrs[19] = {jintr, jrot, jcen, jpts, jtstart, jofr, jopx, jdcs, jdrs, jpar, jdx, jvinv, jgp, jwf, jwcnt, jwseq,
        jwseqCnt, jwvals, NULL};
    void *p[18];
    int ok = 1;
    for (int i = 0; i < 18; i++) {
        p[i] = (*env)->GetPrimitiveArrayCritical(env, arrs[i], NULL);
        if (!p[i]) ok = 0;
    }
    int r = -1;
    if (ok) {
        r = adjust_step(n, m, (const double *) p[0], (const double *) p[1], (const double *) p[2], (const double *) p[3],
                (const int32_t *) p[4], (const int32_t *) p[5], (const double *) p[6], (const double *) p[7],
                (const double *) p[8], (const double *) p[9], fixPoses, (double *) p[10], (double *) p[11],
                (double *) p[12], (int32_t *) p[13], (int32_t *) p[14], (int32_t *) p[15], (int32_t *) p[16],
                (double *) p[17]);
    }
    for (int i = 17; i >= 0; i--) if (p[i]) (*env)->ReleasePrimitiveArrayCritical(env, arrs[i], p[i], i >= 10 ? 0 : JNI_ABORT);
    return r;
}

// ---------------------------------------------------------------- PoseRefiner.detect

static double j_min(double a, double b) {          // Math.min
    if (a != a) return a;
    if (a == 0.0 && b == 0.0 && signbit(b)) return b;
    return a <= b ? a : b;
}

static double j_max(double a, double b) {          // Math.max
    if (a != a) return a;
    if (a == 0.0 && b == 0.0 && signbit(a)) return b;
    return a >= b ? a : b;
}

static void box3(float *src, int w, int h, float *tmp) {
    for (int y = 0; y < h; y++) {
        const float *s = src + (size_t) y * w;
        float *t = tmp + (size_t) y * w;
        t[0] = (s[0] + s[0] + s[w > 1 ? 1 : 0]) / 3.0f;
        for (int x = 1; x < w - 1; x++) t[x] = (s[x - 1] + s[x] + s[x + 1]) / 3.0f;
        if (w > 1) t[w - 1] = (s[w - 2] + s[w - 1] + s[w - 1]) / 3.0f;
    }
    for (int y = 0; y < h; y++) {
        int u = y > 0 ? y - 1 : 0, d = y < h - 1 ? y + 1 : h - 1;
        const float *a = tmp + (size_t) u * w, *b = tmp + (size_t) y * w, *c = tmp + (size_t) d * w;
        float *o = src + (size_t) y * w;
        for (int x = 0; x < w; x++) o[x] = (a[x] + b[x] + c[x]) / 3.0f;
    }
}

static double parabola_f(float l, float c, float r) {
    double d = (double) l - 2.0 * (double) c + (double) r;
    return fabs(d) < 1e-9 ? 0 : j_max(-0.5, j_min(0.5, 0.5 * (double) (l - r) / d));
}

// ip: {gridX, gridY, perCell, border}. Returns the number of corners (us, vs, desc filled), or -1 (memory).
static int detect_frame(const uint8_t *gray, int W, int H, const int32_t *ip, float minRel, const int32_t *pairs,
        float *us, float *vs, int64_t *desc, int capOut) {
    int gridX = ip[0], gridY = ip[1], perCell = ip[2], border = ip[3];
    int w = W / 2, h = H / 2;
    size_t sz = (size_t) w * h;
    float *img = (float *) malloc(sizeof(float) * sz), *tmp = (float *) malloc(sizeof(float) * sz);
    float *gxx = (float *) calloc(sz, sizeof(float)), *gyy = (float *) calloc(sz, sizeof(float)), *gxy = (float *) calloc(sz, sizeof(float));
    int *cx = NULL, *cy = NULL;
    float *cs = NULL;
    if (!img || !tmp || !gxx || !gyy || !gxy) goto fail;
    for (int y = 0; y < h; y++) {
        const uint8_t *g0 = gray + (size_t) (2 * y) * W, *g1 = g0 + W;
        float *o = img + (size_t) y * w;
        for (int x = 0; x < w; x++) {
            int s = (int) g0[2 * x] + (int) g0[2 * x + 1] + (int) g1[2 * x] + (int) g1[2 * x + 1];
            o[x] = (float) s * 0.25f;
        }
    }
    box3(img, w, h, tmp);
    box3(img, w, h, tmp);
    const float *smooth = img;
    for (int y = 1; y < h - 1; y++) {
        for (int x = 1; x < w - 1; x++) {
            size_t i = (size_t) y * w + x;
            float gx = (smooth[i + 1] - smooth[i - 1]) * 0.5f, gy = (smooth[i + w] - smooth[i - w]) * 0.5f;
            gxx[i] = gx * gx;
            gyy[i] = gy * gy;
            gxy[i] = gx * gy;
        }
    }
    box3(gxx, w, h, tmp);
    box3(gxx, w, h, tmp);
    box3(gyy, w, h, tmp);
    box3(gyy, w, h, tmp);
    box3(gxy, w, h, tmp);
    box3(gxy, w, h, tmp);
    float *score = tmp;
    float max = 0;
    for (size_t i = 0; i < sz; i++) {
        float a = gxx[i], c = gyy[i], b = gxy[i];
        float s = (a + c) * 0.5f - (float) sqrt((double) ((a - c) * (a - c) * 0.25f + b * b));
        score[i] = s;
        if (s > max) max = s;
    }
    float mr = max * minRel;
    float min = 0.5f >= mr ? 0.5f : mr;           // Math.max(0.5f, x) for x >= 0, not NaN
    if (mr != mr) min = mr;
    int cw = (w - 2 * border + gridX - 1) / gridX, ch = (h - 2 * border + gridY - 1) / gridY;
    int m = 0;
    cx = (int *) malloc(sizeof(int) * (perCell > 0 ? perCell : 1));
    cy = (int *) malloc(sizeof(int) * (perCell > 0 ? perCell : 1));
    cs = (float *) malloc(sizeof(float) * (perCell > 0 ? perCell : 1));
    if (!cx || !cy || !cs) goto fail;
    for (int gy = 0; gy < gridY; gy++) {
        for (int gx = 0; gx < gridX; gx++) {
            int n = 0;
            int x0 = border + gx * cw, y0 = border + gy * ch;
            int yEnd = y0 + ch < h - border ? y0 + ch : h - border, xEnd = x0 + cw < w - border ? x0 + cw : w - border;
            for (int y = y0; y < yEnd; y++) {
                for (int x = x0; x < xEnd; x++) {
                    size_t i = (size_t) y * w + x;
                    float s = score[i];
                    if (s < min) continue;
                    if (s < score[i - 1] || s < score[i + 1] || s < score[i - w] || s < score[i + w]
                            || s < score[i - w - 1] || s < score[i - w + 1] || s < score[i + w - 1] || s < score[i + w + 1]) continue;
                    // Stable descending order, first perCell kept (List.sort is stable).
                    int j = n;
                    while (j > 0 && cs[j - 1] < s) j--;
                    if (j >= perCell) continue;
                    int last = n < perCell ? n : perCell - 1;
                    for (int z = last; z > j; z--) { cx[z] = cx[z - 1]; cy[z] = cy[z - 1]; cs[z] = cs[z - 1]; }
                    cx[j] = x;
                    cy[j] = y;
                    cs[j] = s;
                    if (n < perCell) n++;
                }
            }
            for (int k = 0; k < n; k++) {
                if (m >= capOut) goto fail;
                int x = cx[k], y = cy[k];
                size_t i = (size_t) y * w + x;
                double dx = parabola_f(score[i - 1], score[i], score[i + 1]), dy = parabola_f(score[i - w], score[i], score[i + w]);
                us[m] = (float) ((double) x + dx);
                vs[m] = (float) ((double) y + dy);
                int64_t d[4] = {0, 0, 0, 0};
                for (int b = 0; b < 256; b++) {
                    const int32_t *pr = pairs + 4 * b;
                    float a = smooth[(size_t) (y + pr[1]) * w + x + pr[0]], c = smooth[(size_t) (y + pr[3]) * w + x + pr[2]];
                    if (a < c) d[b >> 6] |= (int64_t) ((uint64_t) 1 << (b & 63));
                }
                desc[4 * m] = d[0];
                desc[4 * m + 1] = d[1];
                desc[4 * m + 2] = d[2];
                desc[4 * m + 3] = d[3];
                m++;
            }
        }
    }
    free(img); free(tmp); free(gxx); free(gyy); free(gxy); free(cx); free(cy); free(cs);
    return m;
fail:
    free(img); free(tmp); free(gxx); free(gyy); free(gxy); free(cx); free(cy); free(cs);
    return -1;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_detect(JNIEnv *env, jclass cls, jbyteArray jgray, jint width,
        jint height, jintArray jip, jfloat minRel, jintArray jpairs, jfloatArray jus, jfloatArray jvs, jlongArray jdesc) {
    (void) cls;
    int32_t ip[4];
    (*env)->GetIntArrayRegion(env, jip, 0, 4, ip);
    jsize cap = (*env)->GetArrayLength(env, jus);
    uint8_t *gray = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, jgray, NULL);
    int32_t *pairs = (int32_t *) (*env)->GetPrimitiveArrayCritical(env, jpairs, NULL);
    float *us = (float *) (*env)->GetPrimitiveArrayCritical(env, jus, NULL);
    float *vs = (float *) (*env)->GetPrimitiveArrayCritical(env, jvs, NULL);
    int64_t *desc = (int64_t *) (*env)->GetPrimitiveArrayCritical(env, jdesc, NULL);
    int r = -1;
    if (gray && pairs && us && vs && desc) r = detect_frame(gray, width, height, ip, minRel, pairs, us, vs, desc, cap);
    if (desc) (*env)->ReleasePrimitiveArrayCritical(env, jdesc, desc, 0);
    if (vs) (*env)->ReleasePrimitiveArrayCritical(env, jvs, vs, 0);
    if (us) (*env)->ReleasePrimitiveArrayCritical(env, jus, us, 0);
    if (pairs) (*env)->ReleasePrimitiveArrayCritical(env, jpairs, pairs, JNI_ABORT);
    if (gray) (*env)->ReleasePrimitiveArrayCritical(env, jgray, gray, JNI_ABORT);
    return r;
}

// ---------------------------------------------------------------- CircleFit and rim kernels

// Frame geometry, 16 values: rotation (row-major), translation, fx, fy, cx, cy.
typedef struct { const double *g; int w, h; const uint8_t *gray; } Frm;

static inline int proj3(const Frm *f, const double *x, double *out) {     // ScanFrame.project
    const double *g = f->g;
    double d0 = x[0] - g[9], d1 = x[1] - g[10], d2 = x[2] - g[11];
    double p0 = g[0] * d0 + g[3] * d1 + g[6] * d2;
    double p1 = g[1] * d0 + g[4] * d1 + g[7] * d2;
    double p2 = g[2] * d0 + g[5] * d1 + g[8] * d2;
    double depth = -p2;
    if (depth <= 1e-6) return 0;
    out[0] = g[14] + g[12] * p0 / depth;
    out[1] = g[15] - g[13] * p1 / depth;
    out[2] = depth;
    return 1;
}

static inline int inside_f(const Frm *f, double u, double v, double m) {   // ScanFrame.inside
    return u >= m && v >= m && u <= (double) (f->w - 1) - m && v <= (double) (f->h - 1) - m;
}

static inline double sample_f(const Frm *f, double u, double v) {          // ScanFrame.sample
    if (!(u >= 0 && v >= 0 && u <= (double) (f->w - 1) && v <= (double) (f->h - 1))) return NAN;
    int x = (int) u, y = (int) v;
    if (x > f->w - 2) x = f->w - 2;
    if (y > f->h - 2) y = f->h - 2;
    double fu = u - x, fv = v - y;
    size_t i = (size_t) y * f->w + x;
    double a = f->gray[i], b = f->gray[i + 1], c = f->gray[i + f->w], d = f->gray[i + f->w + 1];
    return (a * (1 - fu) + b * fu) * (1 - fv) + (c * (1 - fu) + d * fu) * fv;
}

static inline void cross3(const double *a, const double *b, double *o) {
    o[0] = a[1] * b[2] - a[2] * b[1];
    o[1] = a[2] * b[0] - a[0] * b[2];
    o[2] = a[0] * b[1] - a[1] * b[0];
}

static inline int unit3(const double *a, double *o) {                       // Geo.unit; 0 for a zero vector
    double n = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
    if (!(n > 0)) return 0;
    double s = 1 / n;
    o[0] = a[0] * s;
    o[1] = a[1] * s;
    o[2] = a[2] * s;
    return 1;
}

static int cbasis(const double *normal, double *e1, double *e2) {          // CircleFit.circleBasis
    double n[3], h[3], x[3];
    if (!unit3(normal, n)) return 0;
    if (fabs(n[2]) < 0.9) { h[0] = 0; h[1] = 0; h[2] = 1; } else { h[0] = 1; h[1] = 0; h[2] = 0; }
    cross3(h, n, x);
    if (!unit3(x, e1)) return 0;
    cross3(n, e1, e2);
    return 1;
}

static inline void cpoint(const double *c, const double *e1, const double *e2, double radius, double cs, double sn, double *o) {
    double a = cs * radius, b = sn * radius;
    o[0] = c[0] + a * e1[0] + b * e2[0];
    o[1] = c[1] + a * e1[1] + b * e2[1];
    o[2] = c[2] + a * e1[2] + b * e2[2];
}

static inline double j_signum(double x) { return x > 0 ? 1.0 : x < 0 ? -1.0 : x; }

static double find_edge(const Frm *f, double u, double v, double nx, double ny, double window, double minStep,
        double prefer, double *prof, double *d) {
    int half = (int) ceil(window / 0.5) + 1;
    int len = 2 * half + 1;
    double tx = -ny, ty = nx;
    for (int i = 0; i < len; i++) {
        double t = (i - half) * 0.5;
        double pu = u + t * nx, pv = v + t * ny;
        double a = sample_f(f, pu, pv), b = sample_f(f, pu + tx, pv + ty), c = sample_f(f, pu - tx, pv - ty);
        if (a != a || b != b || c != c) return NAN;
        prof[i] = (2 * a + b + c) * 0.25;
    }
    int best = -1;
    double bestAbs = 0;
    for (int i = 0; i < len; i++) d[i] = 0;
    for (int i = 1; i < len - 1; i++) {
        d[i] = prof[i + 1] - prof[i - 1];
        double t = (i - half) * 0.5;
        if (fabs(t) > window) continue;
        if (fabs(d[i]) > bestAbs) {
            bestAbs = fabs(d[i]);
            best = i;
        }
    }
    if (best < 2 || best > len - 3 || bestAbs < minStep) return NAN;
    if (prefer != 0) {
        for (int i = 2; i < len - 2; i++) {
            double t = (i - half) * 0.5;
            if (fabs(t) > window) continue;
            double a = fabs(d[i]);
            if (a < 0.5 * bestAbs || a < fabs(d[i - 1]) || a < fabs(d[i + 1])) continue;
            if (j_signum(d[i]) != j_signum(d[best]) && a < 0.8 * bestAbs) continue;
            double tb = (best - half) * 0.5;
            if (prefer > 0 ? t > tb : t < tb) best = i;
        }
        bestAbs = fabs(d[best]);
    }
    double y0 = fabs(d[best - 1]), y1 = bestAbs, y2 = fabs(d[best + 1]);
    double den = y0 - 2 * y1 + y2;
    double delta = den < 0 ? 0.5 * (y0 - y2) / den : 0;
    delta = j_max(-0.5, j_min(0.5, delta));
    return (best - half + delta) * 0.5;
}

static double step_across(const Frm *f, double u, double v, double nx, double ny, double window, double *prof) {
    int half = (int) ceil(window / 0.5) + 2;
    int len = 2 * half + 1;
    for (int i = 0; i < len; i++) {
        double t = (i - half) * 0.5;
        prof[i] = sample_f(f, u + t * nx, v + t * ny);
        if (prof[i] != prof[i]) return NAN;
    }
    double best = 0;
    for (int i = 1; i < len - 1; i++) {
        if (fabs((i - half) * 0.5) <= window) best = j_max(best, fabs(prof[i + 1] - prof[i - 1]));
    }
    return best;
}

static int cmp_double(const void *a, const void *b) {
    double x = *(const double *) a, y = *(const double *) b;
    return x < y ? -1 : x > y ? 1 : 0;
}

// Frames from Java: geo (16 per frame), wh (2 per frame), gray (byte[] per frame). Critical sections until frames_release.
typedef struct { int n; Frm *f; jbyteArray *refs; double *geo; int32_t *wh; } Frames;

static int frames_get(JNIEnv *env, jdoubleArray jgeo, jintArray jwh, jobjectArray jgray, int n, Frames *fs) {
    fs->n = n;
    fs->f = (Frm *) calloc((size_t) (n > 0 ? n : 1), sizeof(Frm));
    fs->refs = (jbyteArray *) calloc((size_t) (n > 0 ? n : 1), sizeof(jbyteArray));
    fs->geo = (double *) malloc(sizeof(double) * 16 * (size_t) (n > 0 ? n : 1));
    fs->wh = (int32_t *) malloc(sizeof(int32_t) * 2 * (size_t) (n > 0 ? n : 1));
    if (!fs->f || !fs->refs || !fs->geo || !fs->wh) return 0;
    if ((*env)->EnsureLocalCapacity(env, n + 8) != 0) return 0;
    (*env)->GetDoubleArrayRegion(env, jgeo, 0, 16 * n, fs->geo);
    if (jwh != NULL) (*env)->GetIntArrayRegion(env, jwh, 0, 2 * n, fs->wh);
    else memset(fs->wh, 0, sizeof(int32_t) * 2 * (size_t) n);
    for (int i = 0; i < n; i++) {
        fs->refs[i] = jgray == NULL ? NULL : (jbyteArray) (*env)->GetObjectArrayElement(env, jgray, i);
        fs->f[i].g = fs->geo + 16 * i;
        fs->f[i].w = fs->wh[2 * i];
        fs->f[i].h = fs->wh[2 * i + 1];
    }
    if (jgray == NULL) return 1;
    int ok = 1;
    for (int i = 0; i < n; i++) {
        fs->f[i].gray = fs->refs[i] ? (const uint8_t *) (*env)->GetPrimitiveArrayCritical(env, fs->refs[i], NULL) : NULL;
        if (!fs->f[i].gray) ok = 0;
    }
    return ok;
}

static void frames_release(JNIEnv *env, Frames *fs) {
    if (fs->f && fs->refs) {
        for (int i = fs->n - 1; i >= 0; i--) {
            if (fs->f[i].gray) (*env)->ReleasePrimitiveArrayCritical(env, fs->refs[i], (void *) fs->f[i].gray, JNI_ABORT);
        }
        for (int i = 0; i < fs->n; i++) if (fs->refs[i]) (*env)->DeleteLocalRef(env, fs->refs[i]);
    }
    free(fs->f); free(fs->refs); free(fs->geo); free(fs->wh);
}

// CircleFit.support for nc circles {center[3], normal[3], radius}; trig: cos, sin of theta and theta + 1e-3 per sample.
static int support_all(const Frames *fs, const double *circles, int nc, const double *trig, int samples, double *out) {
    for (int ci = 0; ci < nc; ci++) {
        const double *c = circles + 7 * ci;
        double e1[3], e2[3];
        if (!cbasis(c + 3, e1, e2)) return 0;
        double sum = 0;
        for (int fi = 0; fi < fs->n; fi++) {
            const Frm *f = fs->f + fi;
            for (int k = 0; k < samples; k++) {
                const double *tg = trig + 4 * k;
                double x[3], x2[3], p[3], q[3];
                cpoint(c, e1, e2, c[6], tg[0], tg[1], x);
                cpoint(c, e1, e2, c[6], tg[2], tg[3], x2);
                if (!proj3(f, x, p) || !proj3(f, x2, q) || !inside_f(f, p[0], p[1], 3)) continue;
                double tu = q[0] - p[0], tv = q[1] - p[1], tl = fd_hypot(tu, tv);
                if (tl < 1e-9) continue;
                double nu = tv / tl, nv = -tu / tl;
                double g = sample_f(f, p[0] + nu, p[1] + nv) - sample_f(f, p[0] - nu, p[1] - nv);
                if (g == g) sum += fabs(g);
            }
        }
        out[ci] = sum;
    }
    return 1;
}

// CylinderAnalyzer.rimContrast; trig for 180 samples. 1 and *out set, 0 for a zero vector, -1 out of memory.
static int rim_contrast(const Frames *fs, const double *circle, const double *trig, double *out) {
    static const double offsets[5] = {0, -0.002, 0.002, -0.0035, 0.0035};
    double e1[3], e2[3];
    if (!cbasis(circle + 3, e1, e2)) return 0;
    size_t cap = (size_t) fs->n * 180;
    double *rim = (double *) malloc(sizeof(double) * (cap > 0 ? cap : 1));
    double *beside = (double *) malloc(sizeof(double) * 4 * (cap > 0 ? cap : 1));
    double *prof = NULL;
    int profCap = 0;
    if (!rim || !beside) { free(rim); free(beside); return -1; }
    size_t nr = 0, nb = 0;
    for (int fi = 0; fi < fs->n; fi++) {
        const Frm *f = fs->f + fi;
        for (int k = 0; k < 180; k++) {
            const double *tg = trig + 4 * k;
            for (int o = 0; o < 5; o++) {
                double dr = offsets[o], r = circle[6] + dr;
                double x[3], x2[3], p[3], q[3];
                cpoint(circle, e1, e2, r, tg[0], tg[1], x);
                cpoint(circle, e1, e2, r, tg[2], tg[3], x2);
                if (!proj3(f, x, p) || !proj3(f, x2, q) || !inside_f(f, p[0], p[1], 10)) continue;
                double tu = q[0] - p[0], tv = q[1] - p[1], tl = fd_hypot(tu, tv);
                if (tl < 1e-9) continue;
                double window = j_max(1, 0.0005 * f->g[12] / p[2]);
                int need = 2 * ((int) ceil(window / 0.5) + 2) + 1;
                if (need > profCap) {
                    free(prof);
                    profCap = need + 64;
                    prof = (double *) malloc(sizeof(double) * (size_t) profCap);
                    if (!prof) { free(rim); free(beside); return -1; }
                }
                double s = step_across(f, p[0], p[1], tv / tl, -tu / tl, window, prof);
                if (s != s) continue;
                if (dr == 0) rim[nr++] = s; else beside[nb++] = s;
            }
        }
    }
    double res = 0;
    if (nr >= 24 && nb > 0) {
        qsort(rim, nr, sizeof(double), cmp_double);
        qsort(beside, nb, sizeof(double), cmp_double);
        double mb = beside[nb / 2];
        res = rim[nr / 2] / (mb >= 0.5 ? mb : 0.5);
    }
    free(rim); free(beside); free(prof);
    *out = res;
    return 1;
}

// CircleFit.refine, the observations of one window. par: {center[3], normal[3], radius, window, minStep, preferOutwardM}.
// Writes frame index, sample index and {tu, tv, eu, ev} per observation; returns their count, -2 zero vector, -1 memory.
static int circle_gather(const Frames *fs, const double *par, const double *trig, int samples, int32_t *ofr, int32_t *ok,
        double *od, int cap) {
    const double *center = par, *normal = par + 3;
    double radius = par[6], window = par[7], minStep = par[8], pref = par[9];
    double e1[3], e2[3];
    if (!cbasis(normal, e1, e2)) return -2;
    int len = 2 * ((int) ceil(window / 0.5) + 1) + 1;
    double *prof = (double *) malloc(sizeof(double) * (size_t) len), *d = (double *) malloc(sizeof(double) * (size_t) len);
    if (!prof || !d) { free(prof); free(d); return -1; }
    int m = 0;
    for (int fi = 0; fi < fs->n; fi++) {
        const Frm *f = fs->f + fi;
        for (int k = 0; k < samples; k++) {
            const double *tg = trig + 4 * k;
            double x[3], x2[3], p[3], p2[3];
            cpoint(center, e1, e2, radius, tg[0], tg[1], x);
            cpoint(center, e1, e2, radius, tg[2], tg[3], x2);
            if (!proj3(f, x, p) || !proj3(f, x2, p2) || !inside_f(f, p[0], p[1], window + 3)) continue;
            double tu = p2[0] - p[0], tv = p2[1] - p[1], tl = fd_hypot(tu, tv);
            if (tl < 1e-9) continue;
            double eu = tv / tl, ev = -tu / tl;
            double prefer = 0;
            if (pref > 0) {
                double rd[3], radial[3], w[3], q[3];
                rd[0] = x[0] - center[0];
                rd[1] = x[1] - center[1];
                rd[2] = x[2] - center[2];
                if (!unit3(rd, radial)) { free(prof); free(d); return -2; }
                w[0] = x[0] + (normal[0] - radial[0]) * pref;
                w[1] = x[1] + (normal[1] - radial[1]) * pref;
                w[2] = x[2] + (normal[2] - radial[2]) * pref;
                if (proj3(f, w, q)) {
                    double along = (q[0] - p[0]) * eu + (q[1] - p[1]) * ev;
                    if (fabs(along) > 0.15) prefer = along;
                }
            }
            double t = find_edge(f, p[0], p[1], eu, ev, window, minStep, prefer, prof, d);
            if (t != t) continue;
            if (m >= cap) { free(prof); free(d); return -1; }
            ofr[m] = fi;
            ok[m] = k;
            od[4 * m] = p[0] + t * eu;
            od[4 * m + 1] = p[1] + t * ev;
            od[4 * m + 2] = eu;
            od[4 * m + 3] = ev;
            m++;
        }
    }
    free(prof); free(d);
    return m;
}

// CircleFit.residuals. 1, or 0 for a zero vector.
static int circle_resid(const Frames *fs, const int32_t *ofr, const int32_t *ok, const double *od, int m, const double *trig,
        const double *p, const double *refN, const double *refB, double *out) {
    double v[3], n[3], e1[3], e2[3];
    v[0] = refN[0] + p[3] * refB[0] + p[4] * refB[3];
    v[1] = refN[1] + p[3] * refB[1] + p[4] * refB[4];
    v[2] = refN[2] + p[3] * refB[2] + p[4] * refB[5];
    if (!unit3(v, n)) return 0;
    if (!cbasis(n, e1, e2)) return 0;
    double r = p[5];
    for (int j = 0; j < m; j++) {
        const double *tg = trig + 4 * ok[j];
        double x[3], q[3];
        cpoint(p, e1, e2, r, tg[0], tg[1], x);
        const double *o = od + 4 * j;
        out[j] = !proj3(fs->f + ofr[j], x, q) ? 1e3 : (q[0] - o[0]) * o[2] + (q[1] - o[1]) * o[3];
    }
    return 1;
}

// CircleFit.jacobian and the weighted normal equations (a: 6 x 6 row-major, g: 6). 1, 0 zero vector, -1 memory.
static int circle_normal(const Frames *fs, const int32_t *ofr, const int32_t *ok, const double *od, int m,
        const double *trig, const double *p, const double *refN, const double *refB, const double *base, const double *w,
        double *a, double *g) {
    double *jac = (double *) malloc(sizeof(double) * 6 * (size_t) (m > 0 ? m : 1));
    double *r = (double *) malloc(sizeof(double) * (size_t) (m > 0 ? m : 1));
    if (!jac || !r) { free(jac); free(r); return -1; }
    for (int k = 0; k < 6; k++) {
        double q[6];
        for (int z = 0; z < 6; z++) q[z] = p[z];
        q[k] += 1e-5;
        if (!circle_resid(fs, ofr, ok, od, m, trig, q, refN, refB, r)) { free(jac); free(r); return 0; }
        for (int j = 0; j < m; j++) jac[6 * j + k] = (r[j] - base[j]) / 1e-5;
    }
    for (int z = 0; z < 36; z++) a[z] = 0;
    for (int z = 0; z < 6; z++) g[z] = 0;
    for (int j = 0; j < m; j++) {
        if (w[j] == 0) continue;
        const double *jj = jac + 6 * j;
        for (int rr = 0; rr < 6; rr++) {
            g[rr] += w[j] * jj[rr] * base[j];
            for (int s = 0; s < 6; s++) a[6 * rr + s] += w[j] * jj[rr] * jj[s];
        }
    }
    free(jac); free(r);
    return 1;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_support(JNIEnv *env, jclass cls, jdoubleArray jgeo, jintArray jwh,
        jobjectArray jgray, jint n, jdoubleArray jcircles, jint nc, jdoubleArray jtrig, jint samples, jdoubleArray jout) {
    (void) cls;
    double *circles = (double *) malloc(sizeof(double) * 7 * (size_t) (nc > 0 ? nc : 1));
    double *trig = (double *) malloc(sizeof(double) * 4 * (size_t) (samples > 0 ? samples : 1));
    double *out = (double *) malloc(sizeof(double) * (size_t) (nc > 0 ? nc : 1));
    if (!circles || !trig || !out) { free(circles); free(trig); free(out); return -1; }
    (*env)->GetDoubleArrayRegion(env, jcircles, 0, 7 * nc, circles);
    (*env)->GetDoubleArrayRegion(env, jtrig, 0, 4 * samples, trig);
    Frames fs;
    int r = -1;
    if (frames_get(env, jgeo, jwh, jgray, n, &fs)) r = support_all(&fs, circles, nc, trig, samples, out) ? 0 : -2;
    frames_release(env, &fs);
    if (r == 0) (*env)->SetDoubleArrayRegion(env, jout, 0, nc, out);
    free(circles); free(trig); free(out);
    return r;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_rimContrast(JNIEnv *env, jclass cls, jdoubleArray jgeo, jintArray jwh,
        jobjectArray jgray, jint n, jdoubleArray jcircle, jdoubleArray jtrig, jdoubleArray jout) {
    (void) cls;
    double circle[7], trig[4 * 180], out = 0;
    (*env)->GetDoubleArrayRegion(env, jcircle, 0, 7, circle);
    (*env)->GetDoubleArrayRegion(env, jtrig, 0, 4 * 180, trig);
    Frames fs;
    int r = -1;
    if (frames_get(env, jgeo, jwh, jgray, n, &fs)) {
        int k = rim_contrast(&fs, circle, trig, &out);
        r = k == 1 ? 0 : k == 0 ? -2 : -1;
    }
    frames_release(env, &fs);
    if (r == 0) (*env)->SetDoubleArrayRegion(env, jout, 0, 1, &out);
    return r;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_circleGather(JNIEnv *env, jclass cls, jdoubleArray jgeo, jintArray jwh,
        jobjectArray jgray, jint n, jdoubleArray jpar, jdoubleArray jtrig, jint samples, jintArray jofr, jintArray jok,
        jdoubleArray jod) {
    (void) cls;
    double par[10];
    (*env)->GetDoubleArrayRegion(env, jpar, 0, 10, par);
    double *trig = (double *) malloc(sizeof(double) * 4 * (size_t) (samples > 0 ? samples : 1));
    int cap = (*env)->GetArrayLength(env, jofr);
    int32_t *ofr = (int32_t *) malloc(sizeof(int32_t) * (size_t) (cap > 0 ? cap : 1));
    int32_t *ok = (int32_t *) malloc(sizeof(int32_t) * (size_t) (cap > 0 ? cap : 1));
    double *od = (double *) malloc(sizeof(double) * 4 * (size_t) (cap > 0 ? cap : 1));
    if (!trig || !ofr || !ok || !od) { free(trig); free(ofr); free(ok); free(od); return -1; }
    (*env)->GetDoubleArrayRegion(env, jtrig, 0, 4 * samples, trig);
    Frames fs;
    int r = -1;
    if (frames_get(env, jgeo, jwh, jgray, n, &fs)) r = circle_gather(&fs, par, trig, samples, ofr, ok, od, cap);
    frames_release(env, &fs);
    if (r > 0) {
        (*env)->SetIntArrayRegion(env, jofr, 0, r, ofr);
        (*env)->SetIntArrayRegion(env, jok, 0, r, ok);
        (*env)->SetDoubleArrayRegion(env, jod, 0, 4 * r, od);
    }
    free(trig); free(ofr); free(ok); free(od);
    return r;
}

// mode 0: residuals of p into out (base, w, a, g unused); mode 1: normal equations into a, g at p with residuals base.
JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_circleSolve(JNIEnv *env, jclass cls, jint mode, jdoubleArray jgeo,
        jint n, jintArray jofr, jintArray jok, jdoubleArray jod, jint m, jdoubleArray jtrig, jdoubleArray jp,
        jdoubleArray jrefN, jdoubleArray jrefB, jdoubleArray jbase, jdoubleArray jw, jdoubleArray jout, jdoubleArray ja,
        jdoubleArray jg) {
    (void) cls;
    double p[6], refN[3], refB[6];
    (*env)->GetDoubleArrayRegion(env, jp, 0, 6, p);
    (*env)->GetDoubleArrayRegion(env, jrefN, 0, 3, refN);
    (*env)->GetDoubleArrayRegion(env, jrefB, 0, 6, refB);
    Frames fs;
    int r = -1;
    if (!frames_get(env, jgeo, NULL, NULL, n, &fs)) { frames_release(env, &fs); return -1; }
    int32_t *ofr = (int32_t *) (*env)->GetPrimitiveArrayCritical(env, jofr, NULL);
    int32_t *ok = (int32_t *) (*env)->GetPrimitiveArrayCritical(env, jok, NULL);
    double *od = (double *) (*env)->GetPrimitiveArrayCritical(env, jod, NULL);
    double *trig = (double *) (*env)->GetPrimitiveArrayCritical(env, jtrig, NULL);
    double *base = mode == 1 ? (double *) (*env)->GetPrimitiveArrayCritical(env, jbase, NULL) : NULL;
    double *w = mode == 1 ? (double *) (*env)->GetPrimitiveArrayCritical(env, jw, NULL) : NULL;
    double *out = mode == 0 ? (double *) (*env)->GetPrimitiveArrayCritical(env, jout, NULL) : NULL;
    double a[36], g[6];
    if (ofr && ok && od && trig && (mode == 0 ? out != NULL : (base && w))) {
        if (mode == 0) r = circle_resid(&fs, ofr, ok, od, m, trig, p, refN, refB, out) ? 0 : -2;
        else {
            int k = circle_normal(&fs, ofr, ok, od, m, trig, p, refN, refB, base, w, a, g);
            r = k == 1 ? 0 : k == 0 ? -2 : -1;
        }
    }
    if (out) (*env)->ReleasePrimitiveArrayCritical(env, jout, out, r == 0 ? 0 : JNI_ABORT);
    if (w) (*env)->ReleasePrimitiveArrayCritical(env, jw, w, JNI_ABORT);
    if (base) (*env)->ReleasePrimitiveArrayCritical(env, jbase, base, JNI_ABORT);
    if (trig) (*env)->ReleasePrimitiveArrayCritical(env, jtrig, trig, JNI_ABORT);
    if (od) (*env)->ReleasePrimitiveArrayCritical(env, jod, od, JNI_ABORT);
    if (ok) (*env)->ReleasePrimitiveArrayCritical(env, jok, ok, JNI_ABORT);
    if (ofr) (*env)->ReleasePrimitiveArrayCritical(env, jofr, ofr, JNI_ABORT);
    frames_release(env, &fs);
    if (r == 0 && mode == 1) {
        (*env)->SetDoubleArrayRegion(env, ja, 0, 36, a);
        (*env)->SetDoubleArrayRegion(env, jg, 0, 6, g);
    }
    return r;
}

// ---------------------------------------------------------------- EdgeMap.detect and ScrewFinder.detect

// EdgeMap.detect over the half-resolution box [x0, x1) x [y0, y1) (already clamped, at least 5 x 5). Fills up to cap
// points and returns their count, or -1 (memory).
static int edge_detect(const uint8_t *g, int fullW, float threshold, int x0, int y0, int x1, int y1, float *ou, float *ov,
        float *onx, float *ony, float *om, int cap) {
    int w = x1 - x0, h = y1 - y0;
    size_t sz = (size_t) w * h;
    float *img = (float *) malloc(sizeof(float) * sz);
    float *gx = (float *) calloc(sz, sizeof(float)), *gy = (float *) calloc(sz, sizeof(float)), *m = (float *) calloc(sz, sizeof(float));
    if (!img || !gx || !gy || !m) { free(img); free(gx); free(gy); free(m); return -1; }
    for (int y = 0; y < h; y++) {
        const uint8_t *r0 = g + (size_t) 2 * (y + y0) * fullW, *r1 = r0 + fullW;
        float *o = img + (size_t) y * w;
        for (int x = 0; x < w; x++) {
            int i = 2 * (x + x0);
            o[x] = (float) ((int) r0[i] + (int) r0[i + 1] + (int) r1[i] + (int) r1[i + 1]) * 0.25f;
        }
    }
    for (int y = 1; y < h - 1; y++) {
        for (int x = 1; x < w - 1; x++) {
            size_t i = (size_t) y * w + x;
            float a = img[i - w - 1], b = img[i - w], c = img[i - w + 1], d = img[i - 1], e = img[i + 1];
            float p = img[i + w - 1], q = img[i + w], r = img[i + w + 1];
            float sx = (c + 2 * e + r - a - 2 * d - p) * 0.125f;
            float sy = (p + 2 * q + r - a - 2 * b - c) * 0.125f;
            gx[i] = sx;
            gy[i] = sy;
            m[i] = (float) sqrt((double) (sx * sx + sy * sy));
        }
    }
    int n = 0;
    for (int y = 2; y < h - 2; y++) {
        for (int x = 2; x < w - 2; x++) {
            size_t i = (size_t) y * w + x;
            float mm = m[i];
            if (mm < threshold) continue;
            float ax = fabsf(gx[i]), ay = fabsf(gy[i]);
            int o;
            if (ax > 2.414f * ay) o = 1;
            else if (ay > 2.414f * ax) o = w;
            else o = gx[i] * gy[i] > 0 ? w + 1 : w - 1;
            if (mm < m[i - o] || mm <= m[i + o]) continue;
            if (n == cap) break;
            ou[n] = (float) (2 * (x + x0)) + 0.5f;
            ov[n] = (float) (2 * (y + y0)) + 0.5f;
            onx[n] = gx[i] / mm;
            ony[n] = gy[i] / mm;
            om[n] = mm;
            n++;
        }
    }
    free(img); free(gx); free(gy); free(m);
    return n;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_edges(JNIEnv *env, jclass cls, jbyteArray jg, jint fullW, jfloat threshold,
        jint x0, jint y0, jint x1, jint y1, jfloatArray ju, jfloatArray jv, jfloatArray jnx, jfloatArray jny, jfloatArray jm) {
    (void) cls;
    int cap = (*env)->GetArrayLength(env, ju);
    uint8_t *g = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, jg, NULL);
    float *u = (float *) (*env)->GetPrimitiveArrayCritical(env, ju, NULL);
    float *v = (float *) (*env)->GetPrimitiveArrayCritical(env, jv, NULL);
    float *nx = (float *) (*env)->GetPrimitiveArrayCritical(env, jnx, NULL);
    float *ny = (float *) (*env)->GetPrimitiveArrayCritical(env, jny, NULL);
    float *m = (float *) (*env)->GetPrimitiveArrayCritical(env, jm, NULL);
    int r = -1;
    if (g && u && v && nx && ny && m) r = edge_detect(g, fullW, threshold, x0, y0, x1, y1, u, v, nx, ny, m, cap);
    if (m) (*env)->ReleasePrimitiveArrayCritical(env, jm, m, 0);
    if (ny) (*env)->ReleasePrimitiveArrayCritical(env, jny, ny, 0);
    if (nx) (*env)->ReleasePrimitiveArrayCritical(env, jnx, nx, 0);
    if (v) (*env)->ReleasePrimitiveArrayCritical(env, jv, v, 0);
    if (u) (*env)->ReleasePrimitiveArrayCritical(env, ju, u, 0);
    if (g) (*env)->ReleasePrimitiveArrayCritical(env, jg, g, JNI_ABORT);
    return r;
}

static inline int32_t j_roundf(float a) {             // Math.round(float): floor(a + 1/2), saturated, NaN 0
    if (a != a) return 0;
    double d = floor((double) a + 0.5);
    if (d >= 2147483647.0) return INT32_MAX;
    if (d <= -2147483648.0) return INT32_MIN;
    return (int32_t) d;
}

static inline int64_t j_round(double a) {             // Math.round(double): floor(a + 1/2), saturated, NaN 0
    if (a != a) return 0;
    double f = floor(a);
    double r = (a - f >= 0.5) ? f + 1 : f;
    if (r >= 9223372036854775807.0) return INT64_MAX;
    if (r <= -9223372036854775808.0) return INT64_MIN;
    return (int64_t) r;
}

// Geo.solve for n <= 4: Gaussian elimination with partial pivoting; 0 when singular.
static int geo_solve(int n, const double *a, const double *b, double *x) {
    double m[4][4];
    for (int i = 0; i < n; i++) for (int j = 0; j < n; j++) m[i][j] = a[i * n + j];
    for (int i = 0; i < n; i++) x[i] = b[i];
    for (int col = 0; col < n; col++) {
        int pivot = col;
        for (int r = col + 1; r < n; r++) if (fabs(m[r][col]) > fabs(m[pivot][col])) pivot = r;
        if (fabs(m[pivot][col]) < 1e-300) return 0;
        for (int j = 0; j < n; j++) { double t = m[col][j]; m[col][j] = m[pivot][j]; m[pivot][j] = t; }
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
    return 1;
}

// ScrewFinder.fitCircle on pts (2 per point); 0 for null.
static int fit_circle(const double *pts, int n, double *out) {
    if (n < 6) return 0;
    double mx = 0, my = 0;
    for (int i = 0; i < n; i++) { mx += pts[2 * i]; my += pts[2 * i + 1]; }
    mx /= n;
    my /= n;
    double suu = 0, svv = 0, suv = 0, suuu = 0, svvv = 0, suvv = 0, svuu = 0;
    for (int i = 0; i < n; i++) {
        double x = pts[2 * i] - mx, y = pts[2 * i + 1] - my;
        suu += x * x;
        svv += y * y;
        suv += x * y;
        suuu += x * x * x;
        svvv += y * y * y;
        suvv += x * y * y;
        svuu += y * x * x;
    }
    double a[4] = {suu, suv, suv, svv}, b[2] = {0.5 * (suuu + suvv), 0.5 * (svvv + svuu)}, sol[2];
    if (!geo_solve(2, a, b, sol)) return 0;
    double r = sqrt(sol[0] * sol[0] + sol[1] * sol[1] + (suu + svv) / n);
    double cu = sol[0] + mx, cv = sol[1] + my, ss = 0;
    for (int i = 0; i < n; i++) {
        double e = fd_hypot(pts[2 * i] - cu, pts[2 * i + 1] - cv) - r;
        ss += e * e;
    }
    out[0] = cu;
    out[1] = cv;
    out[2] = r;
    out[3] = sqrt(ss / n);
    return 1;
}

#define SF_RAYS 72
#define SF_MIN_DOWN 6
#define SF_MAX_DOWN 32

// ScrewFinder.refine; rayTrig: cos, sin of 2 pi k / RAYS. 1 and out {u, v, r, coverage}, 0 for null, -1 memory.
static int screw_refine(const Frm *f, double u, double v, const double *rayTrig, double *out) {
    double rMin = 2 * SF_MIN_DOWN - 2, rMax = 2 * SF_MAX_DOWN + 6;
    double radius = NAN, cu = u, cv = v, coverage = 0;
    int steps = (int) ((rMax - rMin) / 0.5);
    int len = steps + 3;
    double *prof = (double *) malloc(sizeof(double) * (size_t) len);
    double *diffs = (double *) malloc(sizeof(double) * (size_t) len * SF_RAYS);
    double *all = (double *) malloc(sizeof(double) * (size_t) len * SF_RAYS);
    double *peaks = (double *) malloc(sizeof(double) * (size_t) len * SF_RAYS);
    int32_t *hist = (int32_t *) malloc(sizeof(int32_t) * (size_t) (steps + 2));
    double pts[2 * SF_RAYS];
    int res = 0;
    if (!prof || !diffs || !all || !peaks || !hist) { res = -1; goto done; }
    for (int iter = 0; iter < 4; iter++) {
        int have[SF_RAYS], npk[SF_RAYS], nAll = 0;
        for (int i = 0; i < steps + 2; i++) hist[i] = 0;
        for (int k = 0; k < SF_RAYS; k++) {
            double ca = rayTrig[2 * k], sa = rayTrig[2 * k + 1];
            int ok = 1;
            have[k] = 0;
            for (int i = 0; i < len; i++) {
                double r = rMin - 0.5 + i * 0.5;
                double px = cu + r * ca, py = cv + r * sa;
                prof[i] = (sample_f(f, px, py) + sample_f(f, px - sa, py + ca) + sample_f(f, px + sa, py - ca)) / 3;
                if (prof[i] != prof[i]) { ok = 0; break; }
            }
            if (!ok) continue;
            double *d = diffs + (size_t) k * len;
            d[0] = 0;
            d[len - 1] = 0;
            for (int i = 1; i < len - 1; i++) {
                d[i] = fabs(prof[i + 1] - prof[i - 1]);
                all[nAll++] = d[i];
            }
            have[k] = 1;
        }
        double peakMin = 6;
        if (nAll > 0) {
            qsort(all, (size_t) nAll, sizeof(double), cmp_double);
            peakMin = j_max(6, 3.5 * all[nAll / 2]);
        }
        for (int k = 0; k < SF_RAYS; k++) {
            npk[k] = 0;
            if (!have[k]) continue;
            const double *d = diffs + (size_t) k * len;
            double *pk = peaks + (size_t) k * len;
            for (int i = 2; i < len - 2; i++) {
                if (d[i] >= peakMin && d[i] >= d[i - 1] && d[i] > d[i + 1]) {
                    double den = d[i - 1] - 2 * d[i] + d[i + 1];
                    double delta = den < 0 ? 0.5 * (d[i - 1] - d[i + 1]) / den : 0;
                    double r = rMin - 0.5 + (i + delta) * 0.5;
                    pk[npk[k]++] = r;
                    if (radius != radius) {
                        int64_t q = j_round((r - rMin) / 0.5);
                        int qi = (int) (int32_t) q;
                        if (qi > steps + 1) qi = steps + 1;
                        if (qi < 0) qi = 0;
                        hist[qi]++;
                    }
                }
            }
        }
        if (radius != radius) {
            double best = -1;
            for (int i = 2; i < steps + 2 - 2; i++) {
                double s = hist[i - 2] + hist[i - 1] + hist[i] + hist[i + 1] + hist[i + 2];
                if (s >= 0.45 * SF_RAYS) best = rMin + i * 0.5;
            }
            if (best < 0) { res = 0; goto done; }
            radius = best;
        }
        double tol = iter == 0 ? j_max(3, 0.2 * radius) : j_max(2, 0.12 * radius);
        int np = 0;
        for (int k = 0; k < SF_RAYS; k++) {
            if (!have[k]) continue;
            const double *pk = peaks + (size_t) k * len;
            double pick = NAN, bestErr = tol;
            for (int z = 0; z < npk[k]; z++) {
                double err = fabs(pk[z] - radius);
                if (err <= bestErr) {
                    bestErr = err;
                    pick = pk[z];
                }
            }
            if (pick == pick) {
                pts[2 * np] = cu + pick * rayTrig[2 * k];
                pts[2 * np + 1] = cv + pick * rayTrig[2 * k + 1];
                np++;
            }
        }
        coverage = (double) np / SF_RAYS;
        if (coverage < 0.55) { res = 0; goto done; }
        double fit[4];
        if (!fit_circle(pts, np, fit)) { res = 0; goto done; }
        double shift = fd_hypot(fit[0] - cu, fit[1] - cv);
        cu = fit[0];
        cv = fit[1];
        radius = fit[2];
        if (fit[3] > j_max(1.5, 0.08 * radius)) { res = 0; goto done; }
        if (shift < 0.05) break;
    }
    if (radius < rMin || radius > rMax) { res = 0; goto done; }
    out[0] = cu;
    out[1] = cv;
    out[2] = radius;
    out[3] = coverage;
    res = 1;
done:
    free(prof); free(diffs); free(all); free(peaks); free(hist);
    return res;
}

// ScrewFinder.detect: Hough votes of the edges, 3 x 3 box, local maxima, the 24 strongest refined, duplicates dropped.
// Writes {u, v, r, coverage} per candidate (at most 24); returns their count or -1 (memory).
static int screw_detect(const Frm *f, const float *eu, const float *ev, const float *enx, const float *eny,
        const float *emag, int count, const double *rayTrig, double *out) {
    int w = f->w / 2, h = f->h / 2;
    size_t sz = (size_t) w * h;
    int32_t *acc = (int32_t *) calloc(sz, sizeof(int32_t)), *box = (int32_t *) calloc(sz, sizeof(int32_t));
    int32_t *px = NULL, *py = NULL, *pb = NULL;
    if (!acc || !box) { free(acc); free(box); return -1; }
    for (int k = 0; k < count; k++) {
        if (emag[k] < 6.0f) continue;
        float xd = (eu[k] - 0.5f) * 0.5f, yd = (ev[k] - 0.5f) * 0.5f;
        float nx = enx[k], ny = eny[k];
        for (int r = SF_MIN_DOWN; r <= SF_MAX_DOWN; r++) {
            for (int s = -1; s <= 1; s += 2) {
                int32_t x = j_roundf(xd + (float) (s * r) * nx), y = j_roundf(yd + (float) (s * r) * ny);
                if (x >= 0 && y >= 0 && x < w && y < h) acc[(size_t) y * w + x]++;
            }
        }
    }
    for (int y = 1; y < h - 1; y++) {
        for (int x = 1; x < w - 1; x++) {
            size_t i = (size_t) y * w + x;
            int32_t s = 0;
            for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) s += acc[i + (ptrdiff_t) dy * w + dx];
            box[i] = s;
        }
    }
    // Local maxima in raster order, kept as the 24 strongest (stable, as List.sort).
    int top = 0;
    px = (int32_t *) malloc(sizeof(int32_t) * 24);
    py = (int32_t *) malloc(sizeof(int32_t) * 24);
    pb = (int32_t *) malloc(sizeof(int32_t) * 24);
    if (!px || !py || !pb) { free(acc); free(box); free(px); free(py); free(pb); return -1; }
    for (int y = 4; y < h - 4; y++) {
        for (int x = 4; x < w - 4; x++) {
            size_t i = (size_t) y * w + x;
            int32_t b = box[i];
            if (b < 45) continue;
            int max = 1;
            for (int dy = -4; dy <= 4 && max; dy++) {
                for (int dx = -4; dx <= 4; dx++) {
                    size_t j = i + (ptrdiff_t) dy * w + dx;
                    if (j != i && (box[j] > b || (box[j] == b && j < i))) { max = 0; break; }
                }
            }
            if (!max) continue;
            int j = top;
            while (j > 0 && pb[j - 1] < b) j--;
            if (j >= 24) continue;
            int last = top < 24 ? top : 23;
            for (int z = last; z > j; z--) { px[z] = px[z - 1]; py[z] = py[z - 1]; pb[z] = pb[z - 1]; }
            px[j] = x;
            py[j] = y;
            pb[j] = b;
            if (top < 24) top++;
        }
    }
    int n = 0, res = 0;
    for (int k = 0; k < top; k++) {
        double c[4];
        int r = screw_refine(f, 2 * px[k] + 0.5, 2 * py[k] + 0.5, rayTrig, c);
        if (r < 0) { res = -1; break; }
        if (r == 0) continue;
        int dup = 0;
        for (int o = 0; o < n; o++) {
            double *q = out + 4 * o;
            if (fd_hypot(q[0] - c[0], q[1] - c[1]) < 0.5 * j_min(q[2], c[2])) { dup = 1; break; }
        }
        if (dup) continue;
        out[4 * n] = c[0];
        out[4 * n + 1] = c[1];
        out[4 * n + 2] = c[2];
        out[4 * n + 3] = c[3];
        n++;
    }
    free(acc); free(box); free(px); free(py); free(pb);
    return res < 0 ? -1 : n;
}

JNIEXPORT jint JNICALL Java_dev_zylinderscan_Native_screws(JNIEnv *env, jclass cls, jbyteArray jg, jint width, jint height,
        jfloatArray ju, jfloatArray jv, jfloatArray jnx, jfloatArray jny, jfloatArray jm, jint count, jdoubleArray jtrig,
        jdoubleArray jout) {
    (void) cls;
    double trig[2 * SF_RAYS], out[4 * 24];
    (*env)->GetDoubleArrayRegion(env, jtrig, 0, 2 * SF_RAYS, trig);
    Frm f;
    f.g = NULL;
    f.w = width;
    f.h = height;
    uint8_t *g = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, jg, NULL);
    float *u = (float *) (*env)->GetPrimitiveArrayCritical(env, ju, NULL);
    float *v = (float *) (*env)->GetPrimitiveArrayCritical(env, jv, NULL);
    float *nx = (float *) (*env)->GetPrimitiveArrayCritical(env, jnx, NULL);
    float *ny = (float *) (*env)->GetPrimitiveArrayCritical(env, jny, NULL);
    float *m = (float *) (*env)->GetPrimitiveArrayCritical(env, jm, NULL);
    int r = -1;
    if (g && u && v && nx && ny && m) {
        f.gray = g;
        r = screw_detect(&f, u, v, nx, ny, m, count, trig, out);
    }
    if (m) (*env)->ReleasePrimitiveArrayCritical(env, jm, m, JNI_ABORT);
    if (ny) (*env)->ReleasePrimitiveArrayCritical(env, jny, ny, JNI_ABORT);
    if (nx) (*env)->ReleasePrimitiveArrayCritical(env, jnx, nx, JNI_ABORT);
    if (v) (*env)->ReleasePrimitiveArrayCritical(env, jv, v, JNI_ABORT);
    if (u) (*env)->ReleasePrimitiveArrayCritical(env, ju, u, JNI_ABORT);
    if (g) (*env)->ReleasePrimitiveArrayCritical(env, jg, g, JNI_ABORT);
    if (r > 0) (*env)->SetDoubleArrayRegion(env, jout, 0, 4 * r, out);
    return r;
}

JNIEXPORT jdouble JNICALL Java_dev_zylinderscan_Native_hypot(JNIEnv *env, jclass cls, jdouble x, jdouble y) {
    (void) env;
    (void) cls;
    return fd_hypot(x, y);
}
