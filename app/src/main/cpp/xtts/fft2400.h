/*
 * fft2400.h - Exact mixed-radix Stockham IRFFT for N = 2400 (5 * 5 * 3 * 2^5)
 * Matches torch.fft.irfft(spec, n=2400, norm="backward").
 */
#ifndef XREALTTS_FFT2400_H
#define XREALTTS_FFT2400_H

#include <math.h>
#include <stddef.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define FFT_N 2400
#define FFT_BINS (FFT_N / 2 + 1) /* 1201 */

typedef struct {
    float cos_tbl[FFT_N];
    float sin_tbl[FFT_N];
} fft2400_plan_t;

static void fft2400_init(fft2400_plan_t *p) {
    for (int k = 0; k < FFT_N; k++) {
        double a = (2.0 * M_PI * k) / (double)FFT_N;
        p->cos_tbl[k] = (float)cos(a);
        p->sin_tbl[k] = (float)sin(a);
    }
}

/* Standard Stockham auto-sort IFFT stage (radix r, sub-DFT size m, count q = N/(r*m)):
 * Input layout:  [q * r, m] -> ir[(j + p*q)*m + k]
 * Output layout: [q, r * m] -> or[(j*r + p)*m + k]
 * Twiddle for (p, k): exp(+2*pi*i * p * k * q / N). */
static void ifft2400_stage_r2(const fft2400_plan_t *p, const float *ir, const float *ii,
                              float *or_, float *oi, int m) {
    int q = FFT_N / (2 * m);
    for (int k = 0; k < m; k++) {
        int tw = (k * q) % FFT_N;
        float wr = p->cos_tbl[tw], wi = p->sin_tbl[tw];
        for (int j = 0; j < q; j++) {
            int i0 = j * m + k;
            int i1 = (j + q) * m + k;
            float a0r = ir[i0], a0i = ii[i0];
            float x1r = ir[i1], x1i = ii[i1];
            float t1r = x1r * wr - x1i * wi;
            float t1i = x1r * wi + x1i * wr;
            int o0 = (j * 2) * m + k;
            int o1 = (j * 2 + 1) * m + k;
            or_[o0] = a0r + t1r; oi[o0] = a0i + t1i;
            or_[o1] = a0r - t1r; oi[o1] = a0i - t1i;
        }
    }
}

static void ifft2400_stage_r3(const fft2400_plan_t *p, const float *ir, const float *ii,
                              float *or_, float *oi, int m) {
    const float c1 = -0.5f;
    const float s1 = 0.8660254037844386f; /* +sin(2pi/3) for IFFT */
    int q = FFT_N / (3 * m);
    for (int k = 0; k < m; k++) {
        int tw1 = (k * q) % FFT_N;
        int tw2 = (2 * k * q) % FFT_N;
        float w1r = p->cos_tbl[tw1], w1i = p->sin_tbl[tw1];
        float w2r = p->cos_tbl[tw2], w2i = p->sin_tbl[tw2];
        for (int j = 0; j < q; j++) {
            int i0 = j * m + k;
            int i1 = (j + q) * m + k;
            int i2 = (j + 2 * q) * m + k;
            float a0r = ir[i0], a0i = ii[i0];
            float a1r = ir[i1]*w1r - ii[i1]*w1i, a1i = ir[i1]*w1i + ii[i1]*w1r;
            float a2r = ir[i2]*w2r - ii[i2]*w2i, a2i = ir[i2]*w2i + ii[i2]*w2r;
            float sr = a1r + a2r, si = a1i + a2i;
            float dr = a1r - a2r, di = a1i - a2i;
            int o0 = (j * 3) * m + k;
            or_[o0]         = a0r + sr;
            oi[o0]          = a0i + si;
            or_[o0 + m]     = a0r + c1 * sr - s1 * di;
            oi[o0 + m]      = a0i + c1 * si + s1 * dr;
            or_[o0 + 2 * m] = a0r + c1 * sr + s1 * di;
            oi[o0 + 2 * m]  = a0i + c1 * si - s1 * dr;
        }
    }
}

static void ifft2400_stage_r5(const fft2400_plan_t *p, const float *ir, const float *ii,
                              float *or_, float *oi, int m) {
    const float c1 =  0.3090169943749474f; /* cos(2pi/5) */
    const float s1 =  0.9510565162951535f; /* sin(2pi/5) */
    const float c2 = -0.8090169943749474f; /* cos(4pi/5) */
    const float s2 =  0.5877852522924731f; /* sin(4pi/5) */
    int q = FFT_N / (5 * m);
    for (int k = 0; k < m; k++) {
        int tw1 = (k * q) % FFT_N;
        int tw2 = (2 * k * q) % FFT_N;
        int tw3 = (3 * k * q) % FFT_N;
        int tw4 = (4 * k * q) % FFT_N;
        float w1r = p->cos_tbl[tw1], w1i = p->sin_tbl[tw1];
        float w2r = p->cos_tbl[tw2], w2i = p->sin_tbl[tw2];
        float w3r = p->cos_tbl[tw3], w3i = p->sin_tbl[tw3];
        float w4r = p->cos_tbl[tw4], w4i = p->sin_tbl[tw4];
        for (int j = 0; j < q; j++) {
            int i0 = j * m + k;
            int i1 = (j + q) * m + k, i2 = (j + 2*q) * m + k, i3 = (j + 3*q) * m + k, i4 = (j + 4*q) * m + k;
            float a0r = ir[i0], a0i = ii[i0];
            float a1r = ir[i1]*w1r - ii[i1]*w1i, a1i = ir[i1]*w1i + ii[i1]*w1r;
            float a2r = ir[i2]*w2r - ii[i2]*w2i, a2i = ir[i2]*w2i + ii[i2]*w2r;
            float a3r = ir[i3]*w3r - ii[i3]*w3i, a3i = ir[i3]*w3i + ii[i3]*w3r;
            float a4r = ir[i4]*w4r - ii[i4]*w4i, a4i = ir[i4]*w4i + ii[i4]*w4r;
            float t1r = a1r + a4r, t1i = a1i + a4i;
            float t2r = a2r + a3r, t2i = a2i + a3i;
            float t3r = a1r - a4r, t3i = a1i - a4i;
            float t4r = a2r - a3r, t4i = a2i - a3i;
            float m1r = a0r + c1 * t1r + c2 * t2r;
            float m1i = a0i + c1 * t1i + c2 * t2i;
            float m2r = a0r + c2 * t1r + c1 * t2r;
            float m2i = a0i + c2 * t1i + c1 * t2i;
            float n1r = s1 * t3r + s2 * t4r;
            float n1i = s1 * t3i + s2 * t4i;
            float n2r = s2 * t3r - s1 * t4r;
            float n2i = s2 * t3i - s1 * t4i;
            int o0 = (j * 5) * m + k;
            or_[o0]         = a0r + t1r + t2r; oi[o0]         = a0i + t1i + t2i;
            or_[o0 + m]     = m1r - n1i;       oi[o0 + m]     = m1i + n1r;
            or_[o0 + 2 * m] = m2r - n2i;       oi[o0 + 2 * m] = m2i + n2r;
            or_[o0 + 3 * m] = m2r + n2i;       oi[o0 + 3 * m] = m2i - n2r;
            or_[o0 + 4 * m] = m1r + n1i;       oi[o0 + 4 * m] = m1i - n1r;
        }
    }
}

/* Compute real IFFT of Hermitian spectrum (1201 bins) -> 2400 real samples. */
static void irfft_2400(const fft2400_plan_t *p, const float *in_re, const float *in_im, float *out) {
    float ar[FFT_N], ai[FFT_N], br[FFT_N], bi[FFT_N];
    ar[0] = in_re[0]; ai[0] = 0.0f;
    for (int k = 1; k < FFT_N / 2; k++) {
        ar[k] = in_re[k];         ai[k] =  in_im[k];
        ar[FFT_N - k] = in_re[k]; ai[FFT_N - k] = -in_im[k];
    }
    ar[FFT_N / 2] = in_re[FFT_N / 2]; ai[FFT_N / 2] = 0.0f;

    /* 8 stages: radices 5, 5, 3, 2, 2, 2, 2, 2 (even count -> result in ar/ai) */
    ifft2400_stage_r5(p, ar, ai, br, bi, 1);
    ifft2400_stage_r5(p, br, bi, ar, ai, 5);
    ifft2400_stage_r3(p, ar, ai, br, bi, 25);
    ifft2400_stage_r2(p, br, bi, ar, ai, 75);
    ifft2400_stage_r2(p, ar, ai, br, bi, 150);
    ifft2400_stage_r2(p, br, bi, ar, ai, 300);
    ifft2400_stage_r2(p, ar, ai, br, bi, 600);
    ifft2400_stage_r2(p, br, bi, ar, ai, 1200);

    const float inv_n = 1.0f / (float)FFT_N;
    for (int n = 0; n < FFT_N; n++) out[n] = ar[n] * inv_n;
}

#endif /* XREALTTS_FFT2400_H */
