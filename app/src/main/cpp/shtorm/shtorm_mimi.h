/* Shtorm (PocketTTS) mimi_decoder in C: one latent frame (32) -> 80 ms of sound (1920 samples, 24 kHz).
 *
 * Semantics follow mimi_decoder.onnx fed one frame per call:
 *  latent * std + mean -> 1x1 projection to 512 -> depthwise upsampling x16 -> two transformer layers (d=512,
 *  8 heads of 64, RoPE on interleaved pairs, a ring of 250 past tokens, layer scale) -> SEANet: conv 7 and three
 *  stages «ELU, transposed conv (x6, x5, x4), residual block» -> ELU, conv 3 -> one channel.
 * Everything is causal, rows are time and columns are channels. A transposed convolution of stride s and kernel 2s is
 * written as an ordinary one over [x(t-1), x(t)] with s*C outputs, so that every layer is the same matrix product over
 * overlapping windows and its whole state is the last (k-1) input rows.
 * Weights: an XTTS file by private/tools/shtorm_c/export_shtorm_mimi.py (packed FP16 panels, the rest FP32). */
#ifndef SKAZ_SHTORM_MIMI_H
#define SKAZ_SHTORM_MIMI_H

#include "../xtts/xtts_core.h"

#define SMIMI_LAT 32
#define SMIMI_D 512
#define SMIMI_H 8
#define SMIMI_HD 64
#define SMIMI_FF 2048
#define SMIMI_UP 16
#define SMIMI_CTX 250
#define SMIMI_FRAME 1920
#define SMIMI_LAYERS 2
#define SMIMI_CONVS 11

typedef struct {
    tensor_t w;
    const float *b;
    int in, k, out;     /* input channels, window in rows, outputs per row (stride * channels) */
    float *hist;        /* the last k-1 input rows */
} smimi_conv_t;

typedef struct {
    xtts_t w;
    const float *std, *mean, *up;
    tensor_t proj, qkv_w[SMIMI_LAYERS], o_w[SMIMI_LAYERS], l1_w[SMIMI_LAYERS], l2_w[SMIMI_LAYERS];
    const float *n1w[SMIMI_LAYERS], *n1b[SMIMI_LAYERS], *n2w[SMIMI_LAYERS], *n2b[SMIMI_LAYERS], *s1[SMIMI_LAYERS], *s2[SMIMI_LAYERS];
    smimi_conv_t c[SMIMI_CONVS];
    float rope[SMIMI_HD / 2];
    float prev[SMIMI_D];            /* the frame before, for the upsampling */
    float *k, *v;                   /* [layers][heads][CTX][64] */
    int64_t pos;                    /* tokens seen */
    float *x, *h, *qkv, *ff, *a, *r, *t, *win;
} smimi_t;

static void smimi_reset(smimi_t *m) {
    m->pos = 0;
    memset(m->prev, 0, sizeof(m->prev));
    for (int i = 0; i < SMIMI_CONVS; i++) if (m->c[i].hist) memset(m->c[i].hist, 0, (size_t)(m->c[i].k - 1) * m->c[i].in * sizeof(float));
}

static void smimi_close(smimi_t *m) {
    for (int i = 0; i < SMIMI_CONVS; i++) free(m->c[i].hist);
    free(m->k); free(m->v); free(m->x); free(m->h); free(m->qkv); free(m->ff); free(m->a); free(m->r); free(m->t); free(m->win);
    silero_close(&m->w);
    memset(m, 0, sizeof(*m));
}

/* Returns 0 or -1 (no file, wrong shapes, no memory). */
static int smimi_open(smimi_t *m, const char *path, int threads) {
    /* in, window, out: conv7; then (transposed, res conv 3, res conv 1) for x6, x5, x4; conv 3 */
    static const int shape[SMIMI_CONVS][3] = { {512, 7, 512}, {512, 2, 6 * 256}, {256, 3, 128}, {128, 1, 256}, {256, 2, 5 * 128},
        {128, 3, 64}, {64, 1, 128}, {128, 2, 4 * 64}, {64, 3, 32}, {32, 1, 64}, {64, 3, 1} };
    memset(m, 0, sizeof(*m));
    if (silero_open(&m->w, path, threads) != 0) return -1;
    char n[32];
    #define MG(...) (snprintf(n, sizeof n, __VA_ARGS__), silero_get(&m->w, n))
    #define MF(...) ((const float *)MG(__VA_ARGS__).data)
    m->std = MF("std"); m->mean = MF("mean"); m->up = MF("up_w"); m->proj = MG("proj_w");
    int ok = m->std && m->mean && m->up && m->proj.data && m->proj.rows == SMIMI_D && m->proj.cols == SMIMI_LAT;
    for (int l = 0; l < SMIMI_LAYERS && ok; l++) {
        m->qkv_w[l] = MG("l%d.qkv_w", l); m->o_w[l] = MG("l%d.o_w", l); m->l1_w[l] = MG("l%d.l1_w", l); m->l2_w[l] = MG("l%d.l2_w", l);
        m->n1w[l] = MF("l%d.n1_w", l); m->n1b[l] = MF("l%d.n1_b", l); m->n2w[l] = MF("l%d.n2_w", l); m->n2b[l] = MF("l%d.n2_b", l);
        m->s1[l] = MF("l%d.s1", l); m->s2[l] = MF("l%d.s2", l);
        ok = m->qkv_w[l].rows == 3 * SMIMI_D && m->qkv_w[l].cols == SMIMI_D && m->o_w[l].rows == SMIMI_D && m->o_w[l].cols == SMIMI_D
            && m->l1_w[l].rows == SMIMI_FF && m->l1_w[l].cols == SMIMI_D && m->l2_w[l].rows == SMIMI_D && m->l2_w[l].cols == SMIMI_FF
            && m->n1w[l] && m->n1b[l] && m->n2w[l] && m->n2b[l] && m->s1[l] && m->s2[l];
    }
    for (int i = 0; i < SMIMI_CONVS && ok; i++) {
        smimi_conv_t *c = &m->c[i];
        c->in = shape[i][0]; c->k = shape[i][1]; c->out = shape[i][2];
        c->w = MG("c%d_w", i); c->b = MF("c%d_b", i);
        ok = c->w.data && c->b && c->w.rows == (uint32_t)c->out && c->w.cols == (uint32_t)(c->in * c->k) && c->w.dtype == XTTS_DTYPE_F16P;
        if (ok && c->k > 1) { c->hist = (float *)calloc((size_t)(c->k - 1) * c->in, sizeof(float)); ok = c->hist != NULL; }
    }
    #undef MG
    #undef MF
    const size_t f = sizeof(float);
    m->k = (float *)malloc((size_t)SMIMI_LAYERS * SMIMI_CTX * SMIMI_D * f);
    m->v = (float *)malloc((size_t)SMIMI_LAYERS * SMIMI_CTX * SMIMI_D * f);
    m->x = (float *)malloc(SMIMI_UP * SMIMI_D * f);
    m->h = (float *)malloc(SMIMI_UP * SMIMI_D * f);
    m->qkv = (float *)malloc(SMIMI_UP * 3 * SMIMI_D * f);
    m->ff = (float *)malloc(SMIMI_UP * SMIMI_FF * f);
    /* the largest layer has 1920 rows of 64 channels */
    m->a = (float *)malloc(SMIMI_FRAME * 64 * f);
    m->r = (float *)malloc(SMIMI_FRAME * 64 * f);
    m->t = (float *)malloc(SMIMI_FRAME * 64 * f);
    m->win = (float *)malloc((SMIMI_FRAME + 8) * 64 * f);
    if (!ok || !m->k || !m->v || !m->x || !m->h || !m->qkv || !m->ff || !m->a || !m->r || !m->t || !m->win) { smimi_close(m); return -1; }
    for (int i = 0; i < SMIMI_HD / 2; i++) m->rope[i] = expf((float)i * (-18.42068099975586f / (float)SMIMI_HD));
    smimi_reset(m);
    return 0;
}

/* Causal convolution of T rows; y gets T rows of c->out. x and y must not overlap. */
static void smimi_conv(smimi_t *m, smimi_conv_t *c, const float *x, float *y, int T) {
    const int past = c->k - 1, in = c->in, K = in * c->k;
    if (past == 0) { linear_run_ex(&m->w, x, y, c->w, c->b, T, 0); return; }
    memcpy(m->win, c->hist, (size_t)past * in * sizeof(float));
    memcpy(m->win + (size_t)past * in, x, (size_t)T * in * sizeof(float));
    memcpy(c->hist, m->win + (size_t)T * in, (size_t)past * in * sizeof(float));
#if defined(XTTS_SDOT)
    if (xtts_has_fp16()) {
        size_t n = (size_t)(T + past) * in;
        __fp16 *xh = (__fp16 *)malloc(n * sizeof(__fp16));
        if (xh) {
            tohalf_ctx_t hc = { m->win, xh, n };
            tpool_run_sized(&m->w.pool, tohalf_worker, &hc, n);
            lph_ctx_t ctx = { xh, y, (const uint16_t *)c->w.data, c->b, T, K, c->out, in };
            tpool_run_sized(&m->w.pool, lph_worker, &ctx, (size_t)T * K * c->out);
            free(xh);
            return;
        }
    }
#endif
    /* No FP16 arithmetic: the windows are copied out, a few rows at a time. */
    enum { ROWS = 16 };
    float *rows = (float *)malloc((size_t)ROWS * K * sizeof(float));
    if (!rows) { memset(y, 0, (size_t)T * c->out * sizeof(float)); return; }
    for (int t = 0; t < T; t += ROWS) {
        int n = T - t < ROWS ? T - t : ROWS;
        for (int i = 0; i < n; i++) memcpy(rows + (size_t)i * K, m->win + (size_t)(t + i) * in, (size_t)K * sizeof(float));
        linear_run_ex(&m->w, rows, y + (size_t)t * c->out, c->w, c->b, n, 0);
    }
    free(rows);
}

typedef struct { float *x; size_t n; } smimi_elu_t;
/* ELU: x for x > 0, exp(x) - 1 otherwise. */
static void smimi_elu_worker(int tid, int nt, void *vctx) {
    smimi_elu_t *c = (smimi_elu_t *)vctx;
    size_t i = c->n * tid / nt, e = c->n * (tid + 1) / nt;
    float *x = c->x;
#if defined(__ARM_NEON) && defined(__aarch64__)
    const float32x4_t zero = vdupq_n_f32(0), one = vdupq_n_f32(1.0f), low = vdupq_n_f32(-30.0f);
    for (; i + 4 <= e; i += 4) {
        float32x4_t v = vld1q_f32(x + i);
        float32x4_t u = vsubq_f32(xtts_exp4(vmaxq_f32(vminq_f32(v, zero), low)), one);
        vst1q_f32(x + i, vbslq_f32(vcgtq_f32(v, zero), v, u));
    }
#endif
    for (; i < e; i++) if (x[i] <= 0) x[i] = expm1f(x[i]);
}
static void smimi_elu(smimi_t *m, float *x, size_t n) {
    smimi_elu_t c = { x, n };
    tpool_run_sized(&m->w.pool, smimi_elu_worker, &c, n * 12);
}

/* Scores of one query against n consecutive keys (rows of 64), n a multiple of 8 on NEON. */
static inline void smimi_scores(const float *K, const float *q, float *sc, int n) {
    int i = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    for (; i + 8 <= n; i += 8) {
        float32x4_t s[8];
        const float *k = K + (size_t)i * SMIMI_HD;
        for (int r = 0; r < 8; r++) s[r] = vdupq_n_f32(0);
        for (int d = 0; d < SMIMI_HD; d += 4) {
            float32x4_t v = vld1q_f32(q + d);
            for (int r = 0; r < 8; r++) s[r] = vfmaq_f32(s[r], v, vld1q_f32(k + r * SMIMI_HD + d));
        }
        vst1q_f32(sc + i, vmulq_n_f32(vpaddq_f32(vpaddq_f32(s[0], s[1]), vpaddq_f32(s[2], s[3])), 0.125f));
        vst1q_f32(sc + i + 4, vmulq_n_f32(vpaddq_f32(vpaddq_f32(s[4], s[5]), vpaddq_f32(s[6], s[7])), 0.125f));
    }
#endif
    for (; i < n; i++) sc[i] = dot1_f32(K + (size_t)i * SMIMI_HD, q, SMIMI_HD) * 0.125f;
}

/* acc += w[i] * V[i] over n rows of 64. */
static inline void smimi_mix(const float *V, const float *w, float *acc, int n) {
#if defined(__ARM_NEON) && defined(__aarch64__)
    float32x4_t a[16];
    for (int d = 0; d < 16; d++) a[d] = vld1q_f32(acc + 4 * d);
    for (int i = 0; i < n; i++) for (int d = 0; d < 16; d++) a[d] = vfmaq_n_f32(a[d], vld1q_f32(V + (size_t)i * SMIMI_HD + 4 * d), w[i]);
    for (int d = 0; d < 16; d++) vst1q_f32(acc + 4 * d, a[d]);
#else
    for (int i = 0; i < n; i++) for (int d = 0; d < SMIMI_HD; d++) acc[d] += w[i] * V[(size_t)i * SMIMI_HD + d];
#endif
}

typedef struct { smimi_t *m; int layer; } smimi_attn_t;
/* Heads in parallel: 16 new tokens against the ring of the last 250 (their own keys are already in it). The order of the
 * past does not matter to a sum, so the ring is read as at most two straight runs. */
static void smimi_attn_worker(int tid, int nt, void *vctx) {
    smimi_attn_t *c = (smimi_attn_t *)vctx;
    smimi_t *m = c->m;
    const int64_t end = m->pos + SMIMI_UP, first = end > SMIMI_CTX ? end - SMIMI_CTX : 0;
    const int start = (int)(first % SMIMI_CTX);
    float sc[SMIMI_CTX];
    for (int hh = SMIMI_H * tid / nt; hh < SMIMI_H * (tid + 1) / nt; hh++) {
        const float *K = m->k + ((size_t)c->layer * SMIMI_H + hh) * SMIMI_CTX * SMIMI_HD, *V = m->v + (K - m->k);
        for (int t = 0; t < SMIMI_UP; t++) {
            const float *q = m->qkv + (size_t)t * 3 * SMIMI_D + hh * SMIMI_HD;
            const int n = (int)(m->pos + t - first + 1), n1 = n < SMIMI_CTX - start ? n : SMIMI_CTX - start, n2 = n - n1;
            const float *K1 = K + (size_t)start * SMIMI_HD, *V1 = V + (size_t)start * SMIMI_HD;
            smimi_scores(K1, q, sc, n1);
            smimi_scores(K, q, sc + n1, n2);
            float mx = sc[0], sum = 0, acc[SMIMI_HD] = {0};
            for (int i = 1; i < n; i++) if (sc[i] > mx) mx = sc[i];
            int i = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
            float32x4_t total = vdupq_n_f32(0), top = vdupq_n_f32(mx), low = vdupq_n_f32(-30.0f);
            for (; i + 4 <= n; i += 4) {
                float32x4_t e = xtts_exp4(vmaxq_f32(vsubq_f32(vld1q_f32(sc + i), top), low));
                vst1q_f32(sc + i, e);
                total = vaddq_f32(total, e);
            }
            sum = vaddvq_f32(total);
#endif
            for (; i < n; i++) { sc[i] = expf(sc[i] - mx); sum += sc[i]; }
            smimi_mix(V1, sc, acc, n1);
            smimi_mix(V, sc + n1, acc, n2);
            float *o = m->x + (size_t)t * SMIMI_D + hh * SMIMI_HD, inv = 1.0f / sum;
            for (int d = 0; d < SMIMI_HD; d++) o[d] = acc[d] * inv;
        }
    }
}

static void smimi_transformer(smimi_t *m, float *x) {
    const int T = SMIMI_UP, D = SMIMI_D;
    float cs[SMIMI_UP][SMIMI_HD / 2], sn[SMIMI_UP][SMIMI_HD / 2];
    for (int t = 0; t < T; t++) for (int i = 0; i < SMIMI_HD / 2; i++) {
        float a = m->rope[i] * (float)(m->pos + t);
        cs[t][i] = cosf(a); sn[t][i] = sinf(a);
    }
    for (int l = 0; l < SMIMI_LAYERS; l++) {
        layernorm_f32(x, m->h, m->n1w[l], m->n1b[l], T, D, 1e-5f);
        linear_run_ex(&m->w, m->h, m->qkv, m->qkv_w[l], NULL, T, 0);
        for (int t = 0; t < T; t++) {
            float *row = m->qkv + (size_t)t * 3 * D;
            for (int z = 0; z < 2 * SMIMI_H; z++) {        /* queries, then keys */
                float *p = row + (size_t)z * SMIMI_HD;
                for (int i = 0; i < SMIMI_HD / 2; i++) {
                    float a = p[2 * i], b = p[2 * i + 1];
                    p[2 * i] = a * cs[t][i] - b * sn[t][i];
                    p[2 * i + 1] = a * sn[t][i] + b * cs[t][i];
                }
            }
            for (int hh = 0; hh < SMIMI_H; hh++) {
                size_t at = (((size_t)l * SMIMI_H + hh) * SMIMI_CTX + (size_t)((m->pos + t) % SMIMI_CTX)) * SMIMI_HD;
                memcpy(m->k + at, row + D + hh * SMIMI_HD, SMIMI_HD * sizeof(float));
                memcpy(m->v + at, row + 2 * D + hh * SMIMI_HD, SMIMI_HD * sizeof(float));
            }
        }
        smimi_attn_t ac = { m, l };
        tpool_run_sized(&m->w.pool, smimi_attn_worker, &ac, (size_t)T * SMIMI_CTX * D * 2);
        linear_run_ex(&m->w, m->x, m->h, m->o_w[l], NULL, T, 0);
        for (int t = 0; t < T; t++) for (int d = 0; d < D; d++) x[t * D + d] += m->h[t * D + d] * m->s1[l][d];
        layernorm_f32(x, m->h, m->n2w[l], m->n2b[l], T, D, 1e-5f);
        linear_run_ex(&m->w, m->h, m->ff, m->l1_w[l], NULL, T, 0);
        gelu_ctx_t g = { m->ff, T * SMIMI_FF };
        tpool_run_sized(&m->w.pool, gelu_worker, &g, (size_t)T * SMIMI_FF * 8);
        linear_run_ex(&m->w, m->ff, m->h, m->l2_w[l], NULL, T, 0);
        for (int t = 0; t < T; t++) for (int d = 0; d < D; d++) x[t * D + d] += m->h[t * D + d] * m->s2[l][d];
    }
    m->pos += T;
}

/* One latent frame -> SMIMI_FRAME samples. */
static void smimi_frame(smimi_t *m, const float *latent, float *pcm) {
    static const int channels[3] = { 256, 128, 64 }, stride[3] = { 6, 5, 4 };
    float lat[SMIMI_LAT], z[SMIMI_D];
    for (int i = 0; i < SMIMI_LAT; i++) lat[i] = latent[i] * m->std[i] + m->mean[i];
    linear_run_ex(&m->w, lat, z, m->proj, NULL, 1, 0);
    float *a = m->a, *t = m->t;
    for (int j = 0; j < SMIMI_UP; j++) for (int d = 0; d < SMIMI_D; d++)
        a[j * SMIMI_D + d] = z[d] * m->up[j * SMIMI_D + d] + m->prev[d] * m->up[(j + SMIMI_UP) * SMIMI_D + d];
    memcpy(m->prev, z, sizeof(z));
    smimi_transformer(m, a);
    int T = SMIMI_UP;
    smimi_conv(m, &m->c[0], a, t, T);
    for (int s = 0; s < 3; s++) {
        smimi_conv_t *c = &m->c[1 + 3 * s];
        smimi_elu(m, t, (size_t)T * c->in);
        smimi_conv(m, c, t, a, T);
        T *= stride[s];
        const size_t n = (size_t)T * channels[s];
        memcpy(t, a, n * sizeof(float));
        smimi_elu(m, t, n);
        smimi_conv(m, c + 1, t, m->r, T);
        smimi_elu(m, m->r, n / 2);
        smimi_conv(m, c + 2, m->r, t, T);
        for (size_t i = 0; i < n; i++) t[i] += a[i];
    }
    smimi_elu(m, t, (size_t)T * 64);
    smimi_conv(m, &m->c[10], t, pcm, T);
}

#endif /* SKAZ_SHTORM_MIMI_H */
