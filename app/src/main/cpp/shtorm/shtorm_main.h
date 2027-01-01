/* Shtorm (PocketTTS) flow_lm_main in C: a 6-layer pre-norm transformer (d=1024, 16 heads of 64,
 * FFN 4096 with exact GELU) over [text conditioning | latent frames], with a streaming FP16 KV cache.
 *
 * Semantics follow flow_lm_main.onnx exactly:
 *  - a NaN latent frame is replaced by bos_emb before input_linear (32 -> 1024, no bias);
 *  - RoPE on interleaved pairs (2i, 2i+1), theta 10000, position = tokens seen before + t;
 *  - keys and values are stored in the cache as FP16 and read back from it (the current token too);
 *  - causal mask by position; scores q.k / sqrt(64);
 *  - output: out_norm of the last token = conditioning (1024), eos = out_eos(conditioning).
 * Weights come from an XTTS file written by private/tools/shtorm_c/export_shtorm_main.py
 * (matrices [out, in] as packed FP16 panels or per-row INT8, the rest FP32). */
#ifndef SKAZ_SHTORM_MAIN_H
#define SKAZ_SHTORM_MAIN_H

#include "../xtts/xtts_core.h"

#define SMAIN_D 1024
#define SMAIN_H 16
#define SMAIN_HD 64
#define SMAIN_FF 4096
#define SMAIN_LAT 32

#ifdef SMAIN_CALIB
/* Calibration build: per-channel |max| of the ffn2 input (GELU output), written to $SMAIN_CALIB at exit. */
#include <stdio.h>
static float smain_calib[8][SMAIN_FF];
static void smain_calib_dump(void) {
    const char *p = getenv("SMAIN_CALIB"); FILE *f = p ? fopen(p, "wb") : NULL;
    if (f) { fwrite(smain_calib, sizeof(smain_calib), 1, f); fclose(f); }
}
#endif

typedef struct {
    xtts_t w;
    int layers, cap, pos;           /* pos: tokens already in the cache */
    uint16_t *k, *v;                /* [layers][cap][D] FP16 */
    float *x, *h, *qkv, *att, *ff;  /* scratch for up to tmax tokens */
    int tmax;
    float *rope;                    /* [HD/2] inverse frequencies */
    int i8act;                      /* Q8 weights, INT8 activations per matrix: bit0 qkv, bit1 out, bit2 ffn1, bit3 ffn2 */
    tensor_t in_w, out_eos_w, qkv_w[8], o_w[8], l1_w[8], l2_w[8];
    const float *bos, *n1w[8], *n1b[8], *n2w[8], *n2b[8], *onw, *onb, *eos_b;
    const float *ffs[8];            /* optional per-channel 1/s on the ffn2 input (SmoothQuant; s folded into l2_w) */
} smain_t;

static inline uint16_t smain_f2h(float f) {
#if defined(__aarch64__)
    __fp16 h = (__fp16)f; uint16_t u; memcpy(&u, &h, 2); return u;
#else
    uint32_t x; memcpy(&x, &f, 4);
    uint32_t sign = (x >> 16) & 0x8000, mant = x & 0x7fffff; int exp = (int)((x >> 23) & 0xff);
    if (exp == 0xff) return (uint16_t)(sign | 0x7c00 | (mant ? 0x200 : 0));
    exp = exp - 127 + 15;
    if (exp >= 31) return (uint16_t)(sign | 0x7c00);
    if (exp <= 0) {
        if (exp < -10) return (uint16_t)sign;
        mant |= 0x800000; int shift = 14 - exp;
        uint32_t half = mant >> shift, rem = mant & ((1u << shift) - 1), mid = 1u << (shift - 1);
        if (rem > mid || (rem == mid && (half & 1))) half++;
        return (uint16_t)(sign | half);
    }
    uint32_t half = sign | ((uint32_t)exp << 10) | (mant >> 13), rem = mant & 0x1fff;
    if (rem > 0x1000 || (rem == 0x1000 && (half & 1))) half++;
    return (uint16_t)half;
#endif
}

static void smain_close(smain_t *m) {
    free(m->k); free(m->v); free(m->x); free(m->h); free(m->qkv); free(m->att); free(m->ff); free(m->rope);
    silero_close(&m->w);
    memset(m, 0, sizeof(*m));
}

static int smain_alloc(smain_t *m, int tmax) {
    if (tmax <= m->tmax) return 0;
    free(m->x); free(m->h); free(m->qkv); free(m->att); free(m->ff);
    m->x = (float *)malloc((size_t)tmax * SMAIN_D * sizeof(float));
    m->h = (float *)malloc((size_t)tmax * SMAIN_D * sizeof(float));
    m->qkv = (float *)malloc((size_t)tmax * 3 * SMAIN_D * sizeof(float));
    m->att = (float *)malloc((size_t)tmax * SMAIN_D * sizeof(float));
    m->ff = (float *)malloc((size_t)tmax * SMAIN_FF * sizeof(float));
    m->tmax = (m->x && m->h && m->qkv && m->att && m->ff) ? tmax : 0;
    return m->tmax ? 0 : -1;
}

/* cap = KV positions (flow_lm_main.onnx: 1000). Returns 0 or -1 (bad file / wrong shapes / no memory). */
static int smain_open(smain_t *m, const char *path, int threads, int cap) {
    memset(m, 0, sizeof(*m));
    if (silero_open(&m->w, path, threads) != 0) return -1;
    m->w.fp16_rows = 1;
    char n[64];
    tensor_t meta = silero_get(&m->w, "meta.layers");
    if (!meta.data) { smain_close(m); return -1; }
    m->layers = (int)((const float *)meta.data)[0];
    if (m->layers < 1 || m->layers > 8) { smain_close(m); return -1; }
    #define SG(name) silero_get(&m->w, name)
    #define SF(name) ((const float *)SG(name).data)
    m->in_w = SG("in_w"); m->out_eos_w = SG("eos_w");
    m->bos = SF("bos"); m->onw = SF("out_norm_w"); m->onb = SF("out_norm_b"); m->eos_b = SF("eos_b");
    int ok = m->in_w.data && m->in_w.rows == SMAIN_D && m->in_w.cols == SMAIN_LAT && m->bos && m->onw && m->onb
        && m->out_eos_w.data && m->out_eos_w.rows == 1 && m->out_eos_w.cols == SMAIN_D && m->eos_b;
    for (int l = 0; ok && l < m->layers; l++) {
        #define LG(s) (snprintf(n, sizeof n, "l%d.%s", l, s), SG(n))
        #define LF(s) (snprintf(n, sizeof n, "l%d.%s", l, s), SF(n))
        m->qkv_w[l] = LG("qkv_w"); m->o_w[l] = LG("o_w"); m->l1_w[l] = LG("l1_w"); m->l2_w[l] = LG("l2_w");
        m->ffs[l] = LF("l2_inv_s");
        m->n1w[l] = LF("n1_w"); m->n1b[l] = LF("n1_b"); m->n2w[l] = LF("n2_w"); m->n2b[l] = LF("n2_b");
        ok = m->qkv_w[l].rows == 3 * SMAIN_D && m->qkv_w[l].cols == SMAIN_D && m->o_w[l].rows == SMAIN_D
            && m->o_w[l].cols == SMAIN_D && m->l1_w[l].rows == SMAIN_FF && m->l1_w[l].cols == SMAIN_D
            && m->l2_w[l].rows == SMAIN_D && m->l2_w[l].cols == SMAIN_FF
            && m->n1w[l] && m->n1b[l] && m->n2w[l] && m->n2b[l];
        #undef LG
        #undef LF
    }
    #undef SG
    #undef SF
    if (!ok || cap < 1) { smain_close(m); return -1; }
    m->cap = cap;
#ifdef SMAIN_CALIB
    atexit(smain_calib_dump);
#endif
    m->i8act = 7; /* INT8 activations break only ffn2 (outliers after GELU): 32 dB vs ORT FP32 */
    size_t kv = (size_t)m->layers * cap * SMAIN_D;
    m->k = (uint16_t *)calloc(kv, 2);
    m->v = (uint16_t *)calloc(kv, 2);
    m->rope = (float *)malloc(SMAIN_HD / 2 * sizeof(float));
    if (!m->k || !m->v || !m->rope || smain_alloc(m, 64) != 0) { smain_close(m); return -1; }
    /* exp(i * (-ln(1e8) / 64)) as the graph computes it, i = 0..31 */
    for (int i = 0; i < SMAIN_HD / 2; i++) m->rope[i] = expf((float)i * (-18.42068099975586f / (float)SMAIN_HD));
    return 0;
}

static void smain_reset(smain_t *m) { m->pos = 0; }

/* Interleaved RoPE in place on one head vector of 64 at position p. */
static inline void smain_rope(const smain_t *m, float *x, float p) {
    for (int i = 0; i < SMAIN_HD / 2; i++) {
        float a = m->rope[i] * p, c = cosf(a), s = sinf(a);
        float x0 = x[2 * i], x1 = x[2 * i + 1];
        x[2 * i] = x0 * c - x1 * s;
        x[2 * i + 1] = x0 * s + x1 * c;
    }
}

typedef struct { smain_t *m; int layer, T, base; } sattn_ctx_t;

/* One task per (head, token): scores over cached positions 0..base+t, softmax, weighted FP16 values. */
static void smain_attn_worker(int tid, int nt, void *vctx) {
    sattn_ctx_t *c = (sattn_ctx_t *)vctx;
    smain_t *m = c->m;
    int jobs = SMAIN_H * c->T, j0 = jobs * tid / nt, j1 = jobs * (tid + 1) / nt;
    int span = c->base + c->T;
    float *sc = (float *)malloc((size_t)span * sizeof(float)), kf[SMAIN_HD], acc[SMAIN_HD];
    if (!sc) return;
    const uint16_t *K = m->k + (size_t)c->layer * m->cap * SMAIN_D, *V = m->v + (size_t)c->layer * m->cap * SMAIN_D;
    for (int j = j0; j < j1; j++) {
        int hh = j % SMAIN_H, t = j / SMAIN_H, last = c->base + t;
        const float *q = m->qkv + (size_t)t * 3 * SMAIN_D + hh * SMAIN_HD;
        float mx = -INFINITY;
        int p0 = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
        /* eight positions at a time: the FP16 cache is widened on the way, without a copy of each row */
        float32x4_t top = vdupq_n_f32(-INFINITY), qv[SMAIN_HD / 4];
        for (int d = 0; d < SMAIN_HD / 4; d++) qv[d] = vld1q_f32(q + 4 * d);
        for (; p0 + 8 <= last + 1; p0 += 8) {
            float32x4_t s[8];
            const uint16_t *k = K + (size_t)p0 * SMAIN_D + hh * SMAIN_HD;
            for (int r = 0; r < 8; r++) s[r] = vdupq_n_f32(0);
            for (int d = 0; d < SMAIN_HD / 4; d++) for (int r = 0; r < 8; r++)
                s[r] = vfmaq_f32(s[r], qv[d], vcvt_f32_f16(vreinterpret_f16_u16(vld1_u16(k + (size_t)r * SMAIN_D + 4 * d))));
            float32x4_t a = vmulq_n_f32(vpaddq_f32(vpaddq_f32(s[0], s[1]), vpaddq_f32(s[2], s[3])), 0.125f);
            float32x4_t b = vmulq_n_f32(vpaddq_f32(vpaddq_f32(s[4], s[5]), vpaddq_f32(s[6], s[7])), 0.125f);
            vst1q_f32(sc + p0, a); vst1q_f32(sc + p0 + 4, b);
            top = vmaxq_f32(top, vmaxq_f32(a, b));
        }
        mx = vmaxvq_f32(top);
#endif
        for (int p = p0; p <= last; p++) {
            dequant_row_f16(K + (size_t)p * SMAIN_D + hh * SMAIN_HD, kf, SMAIN_HD);
            float s = dot1_f32(kf, q, SMAIN_HD) * 0.125f;
            sc[p] = s;
            if (s > mx) mx = s;
        }
        float sum = 0.0f;
        p0 = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
        float32x4_t total = vdupq_n_f32(0), peak = vdupq_n_f32(mx), low = vdupq_n_f32(-30.0f);
        for (; p0 + 4 <= last + 1; p0 += 4) {
            float32x4_t e = xtts_exp4(vmaxq_f32(vsubq_f32(vld1q_f32(sc + p0), peak), low));
            vst1q_f32(sc + p0, e);
            total = vaddq_f32(total, e);
        }
        sum = vaddvq_f32(total);
#endif
        for (int p = p0; p <= last; p++) { sc[p] = expf(sc[p] - mx); sum += sc[p]; }
        float inv = 1.0f / sum;
        for (int d = 0; d < SMAIN_HD; d++) acc[d] = 0.0f;
        p0 = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
        float32x4_t av[SMAIN_HD / 4];
        for (int d = 0; d < SMAIN_HD / 4; d++) av[d] = vdupq_n_f32(0);
        for (; p0 <= last; p0++) {
            const uint16_t *v = V + (size_t)p0 * SMAIN_D + hh * SMAIN_HD;
            const float w = sc[p0] * inv;
            for (int d = 0; d < SMAIN_HD / 4; d++) av[d] = vfmaq_n_f32(av[d], vcvt_f32_f16(vreinterpret_f16_u16(vld1_u16(v + 4 * d))), w);
        }
        for (int d = 0; d < SMAIN_HD / 4; d++) vst1q_f32(acc + 4 * d, av[d]);
#endif
        for (int p = p0; p <= last; p++) {
            dequant_row_f16(V + (size_t)p * SMAIN_D + hh * SMAIN_HD, kf, SMAIN_HD);
            float w = sc[p] * inv;
            for (int d = 0; d < SMAIN_HD; d++) acc[d] += w * kf[d];
        }
        memcpy(m->att + (size_t)t * SMAIN_D + hh * SMAIN_HD, acc, sizeof(acc));
    }
    free(sc);
}

/* Runs T rows of input through the transformer and appends them to the cache.
 * text: [T,1024] conditioning rows (latent == NULL), or latent: [T,32] frames (NaN = BOS).
 * Writes cond[1024] / eos of the last row when the pointers are given. Returns 0, -1 when the cache is full. */
static int smain_step(smain_t *m, const float *text, const float *latent, int T, float *cond, float *eos) {
    if (T < 1 || m->pos + T > m->cap || smain_alloc(m, T) != 0) return -1;
    if (latent) {
        float *lat = (float *)malloc((size_t)T * SMAIN_LAT * sizeof(float));
        if (!lat) return -1;
        for (int i = 0; i < T * SMAIN_LAT; i++) lat[i] = latent[i] != latent[i] ? m->bos[i % SMAIN_LAT] : latent[i];
        linear_run_ex(&m->w, lat, m->x, m->in_w, NULL, T, 0);
        free(lat);
    } else {
        memcpy(m->x, text, (size_t)T * SMAIN_D * sizeof(float));
    }
    for (int l = 0; l < m->layers; l++) {
        layernorm_f32(m->x, m->h, m->n1w[l], m->n1b[l], T, SMAIN_D, 1e-5f);
        linear_run_ex(&m->w, m->h, m->qkv, m->qkv_w[l], NULL, T, m->i8act & 1);
        uint16_t *K = m->k + (size_t)l * m->cap * SMAIN_D, *V = m->v + (size_t)l * m->cap * SMAIN_D;
        for (int t = 0; t < T; t++) {
            float *row = m->qkv + (size_t)t * 3 * SMAIN_D, p = (float)(m->pos + t);
            for (int hh = 0; hh < SMAIN_H; hh++) {
                smain_rope(m, row + hh * SMAIN_HD, p);
                smain_rope(m, row + SMAIN_D + hh * SMAIN_HD, p);
            }
            uint16_t *kd = K + (size_t)(m->pos + t) * SMAIN_D, *vd = V + (size_t)(m->pos + t) * SMAIN_D;
            for (int d = 0; d < SMAIN_D; d++) { kd[d] = smain_f2h(row[SMAIN_D + d]); vd[d] = smain_f2h(row[2 * SMAIN_D + d]); }
        }
        sattn_ctx_t ac = { m, l, T, m->pos };
        tpool_run_sized(&m->w.pool, smain_attn_worker, &ac, (size_t)T * (m->pos + T) * SMAIN_D * 4);
        linear_run_ex(&m->w, m->att, m->h, m->o_w[l], NULL, T, m->i8act & 2);
        for (size_t i = 0; i < (size_t)T * SMAIN_D; i++) m->x[i] += m->h[i];
        layernorm_f32(m->x, m->h, m->n2w[l], m->n2b[l], T, SMAIN_D, 1e-5f);
        linear_run_ex(&m->w, m->h, m->ff, m->l1_w[l], NULL, T, m->i8act & 4);
        gelu_ctx_t g = { m->ff, T * SMAIN_FF };
        tpool_run_sized(&m->w.pool, gelu_worker, &g, (size_t)T * SMAIN_FF * 40);
#ifdef SMAIN_CALIB
        for (int t = 0; t < T; t++) for (int j = 0; j < SMAIN_FF; j++) {
            float a = fabsf(m->ff[(size_t)t * SMAIN_FF + j]); if (a > smain_calib[l][j]) smain_calib[l][j] = a;
        }
#endif
        if (m->ffs[l]) for (int t = 0; t < T; t++) {
            float *r = m->ff + (size_t)t * SMAIN_FF;
            for (int j = 0; j < SMAIN_FF; j++) r[j] *= m->ffs[l][j];
        }
        linear_run_ex(&m->w, m->ff, m->h, m->l2_w[l], NULL, T, m->i8act & 8);
        for (size_t i = 0; i < (size_t)T * SMAIN_D; i++) m->x[i] += m->h[i];
    }
    m->pos += T;
    if (cond || eos) {
        float c[SMAIN_D];
        layernorm_f32(m->x + (size_t)(T - 1) * SMAIN_D, c, m->onw, m->onb, 1, SMAIN_D, 1e-5f);
        if (cond) memcpy(cond, c, sizeof(c));
        if (eos) { float e; linear_run_ex(&m->w, c, &e, m->out_eos_w, m->eos_b, 1, 0); *eos = e; }
    }
    return 0;
}

/* Voice snapshot: the KV prefix after the voice conditioning pass (FP16, pos rows per layer). */
static size_t smain_snapshot_bytes(const smain_t *m) { return (size_t)m->layers * m->pos * SMAIN_D * 2 * 2; }
static void smain_snapshot(const smain_t *m, uint16_t *dst) {
    size_t row = (size_t)m->pos * SMAIN_D;
    for (int l = 0; l < m->layers; l++) {
        memcpy(dst, m->k + (size_t)l * m->cap * SMAIN_D, row * 2); dst += row;
        memcpy(dst, m->v + (size_t)l * m->cap * SMAIN_D, row * 2); dst += row;
    }
}
static int smain_restore(smain_t *m, const uint16_t *src, int pos) {
    if (pos < 0 || pos > m->cap) return -1;
    size_t row = (size_t)pos * SMAIN_D;
    for (int l = 0; l < m->layers; l++) {
        memcpy(m->k + (size_t)l * m->cap * SMAIN_D, src, row * 2); src += row;
        memcpy(m->v + (size_t)l * m->cap * SMAIN_D, src, row * 2); src += row;
    }
    m->pos = pos;
    return 0;
}

#endif
