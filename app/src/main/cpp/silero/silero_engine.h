/*
 * silero_engine.h - Silero v5.6 RU synthesis on the shared XTTS core (see xtts_core.h).
 */
#ifndef XREALTTS_SILERO_H
#define XREALTTS_SILERO_H

#include "../xtts/xtts_core.h"

static void tf_layer_run(silero_t *s, const char *prefix, float *x, int T, int D, int heads) {
    char name[64];
    #define GET_T(suf) (snprintf(name, sizeof(name), "%s.%s", prefix, suf), silero_get(s, name))
    tensor_t in_w  = GET_T("in_w"),  in_b  = GET_T("in_b");
    tensor_t out_w = GET_T("out_w"), out_b = GET_T("out_b");
    tensor_t n1_w  = GET_T("n1_w"),  n1_b  = GET_T("n1_b");
    tensor_t c1_w  = GET_T("c1_w"),  c1_b  = GET_T("c1_b");
    tensor_t c2_w  = GET_T("c2_w"),  c2_b  = GET_T("c2_b");
    tensor_t n2_w  = GET_T("n2_w"),  n2_b  = GET_T("n2_b");
    #undef GET_T

    int mid = (int)c1_w.shape[0];
    float *tmp = (float *)malloc((size_t)T * D * sizeof(float));
    float *h   = (float *)malloc((size_t)T * mid * sizeof(float));

    mha_run(s, x, tmp, in_w, (const float *)in_b.data, out_w, (const float *)out_b.data, T, D, heads);
    for (int i = 0; i < T * D; i++) tmp[i] += x[i];
    layernorm_f32(tmp, x, (const float *)n1_w.data, (const float *)n1_b.data, T, D, 1e-5f);

    conv1d_run(s, x, h, c1_w, (const float *)c1_b.data, T);
    for (int i = 0; i < T * mid; i++) if (h[i] < 0.0f) h[i] = 0.0f;
    conv1d_run(s, h, tmp, c2_w, (const float *)c2_b.data, T);
    for (int i = 0; i < T * D; i++) tmp[i] += x[i];
    layernorm_f32(tmp, x, (const float *)n2_w.data, (const float *)n2_b.data, T, D, 1e-5f);

    free(h); free(tmp);
}

/* ==================== Skaz: model-exact synthesis ====================
 * Reproduces MultiTTSModel.forward of Silero v5.6 (TorchScript) for the inputs Skaz passes:
 * per-token utterance types, zero focus mask, one speed for all tokens, optional fixed
 * durations per token (symb_durs, including the comma/point blend of process_pauses),
 * fx_durs and fx_pauses. No length cap, sinusoidal positions computed for any length,
 * vocoder run in overlapping chunks so memory stays bounded for long phrases. */

static const float *silero_pe(silero_t *s, int D, int len) {
    float **tab = D == 64 ? &s->pe64 : &s->pe128;
    int *have = D == 64 ? &s->pe64_len : &s->pe128_len;
    if (len <= *have) return *tab;
    int n = len < 512 ? 512 : len;
    float *t = (float *)realloc(*tab, (size_t)n * D * sizeof(float));
    if (!t) return NULL;
    float k = -logf(10000.0f) / (float)D;
    for (int i = 0; i < D; i += 2) {
        float div = expf((float)i * k);
        for (int p = 0; p < n; p++) {
            float a = (float)p * div;
            t[(size_t)p * D + i] = sinf(a);
            t[(size_t)p * D + i + 1] = cosf(a);
        }
    }
    *tab = t; *have = n;
    return t;
}

static int run_predictor(silero_t *s, const char *p, const int32_t *ids, const int32_t *types, int N, int spk, float *out) {
    char name[64];
    #define GET_T(suf) (snprintf(name, sizeof(name), "%s.%s", p, suf), silero_get(s, name))
    tensor_t emb   = GET_T("emb");
    tensor_t spk_t = GET_T("spk");
    tensor_t typ_t = GET_T("type");
    tensor_t foc_t = GET_T("focus");
    tensor_t psc   = GET_T("pe_scale");
    tensor_t nw    = GET_T("norm.w"), nb = GET_T("norm.b");
    tensor_t lw    = GET_T("lin_w"),  lb = GET_T("lin_b");
    #undef GET_T
    const int D = 64;
    const float *PE = silero_pe(s, D, N);
    float *x = (float *)malloc((size_t)N * D * sizeof(float));
    if (!PE || !x) { free(x); return -1; }
    const float *E = (const float *)emb.data;
    const float *S = (const float *)spk_t.data + (size_t)spk * D;
    const float *TY = (const float *)typ_t.data;
    const float *FO = (const float *)foc_t.data; /* focus mask is all zeros: row 0 */
    float sc = ((const float *)psc.data)[0];
    for (int t = 0; t < N; t++) {
        const float *e = E + (size_t)ids[t] * D, *ty = TY + (size_t)types[t] * D, *pe = PE + (size_t)t * D;
        float *xt = x + (size_t)t * D;
        for (int d = 0; d < D; d++) xt[d] = ((e[d] + S[d]) + ty[d]) + FO[d] + sc * pe[d];
    }
    for (int l = 0; l < 4; l++) {
        snprintf(name, sizeof(name), "%s.l%d", p, l);
        tf_layer_run(s, name, x, N, D, 2);
    }
    layernorm_f32(x, x, (const float *)nw.data, (const float *)nb.data, N, D, 1e-5f);
    linear_run(s, x, out, lw, (const float *)lb.data, N);
    free(x);
    return 0;
}

typedef struct {
    const fft2400_plan_t *fft;
    const float *head_out;
    const float *win;
    float *frames;
    int T;
} istft_ctx_t;

#if defined(__ARM_NEON) && defined(__aarch64__)
/* 4-lane exp for x <= ln(100) (larger values are clamped anyway): 2^n * p(r), relative error ~2e-7. */
static inline float32x4_t v_exp(float32x4_t x) {
    x = vmaxq_f32(vminq_f32(x, vdupq_n_f32(4.61f)), vdupq_n_f32(-87.0f));
    float32x4_t n = vrndnq_f32(vmulq_f32(x, vdupq_n_f32(1.44269504f)));
    float32x4_t r = vfmsq_f32(x, n, vdupq_n_f32(0.693145752f));
    r = vfmsq_f32(r, n, vdupq_n_f32(1.42860677e-6f));
    float32x4_t p = vdupq_n_f32(1.0f / 720.0f);
    p = vfmaq_f32(vdupq_n_f32(1.0f / 120.0f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.0f / 24.0f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.0f / 6.0f), p, r);
    p = vfmaq_f32(vdupq_n_f32(0.5f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.0f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.0f), p, r);
    int32x4_t e = vshlq_n_s32(vaddq_s32(vcvtq_s32_f32(n), vdupq_n_s32(127)), 23);
    return vmulq_f32(p, vreinterpretq_f32_s32(e));
}
/* 4-lane sin and cos: quadrant reduction by pi/2 in three parts, minimax polynomials on [-pi/4, pi/4]. */
static inline void v_sincos(float32x4_t x, float32x4_t *so, float32x4_t *co) {
    float32x4_t j = vrndnq_f32(vmulq_f32(x, vdupq_n_f32(0.636619772f)));
    float32x4_t r = vfmsq_f32(x, j, vdupq_n_f32(1.5703125f));
    r = vfmsq_f32(r, j, vdupq_n_f32(4.83751297e-4f));
    r = vfmsq_f32(r, j, vdupq_n_f32(7.54978995e-8f));
    float32x4_t r2 = vmulq_f32(r, r);
    float32x4_t sp = vfmaq_f32(vdupq_n_f32(8.3321608736e-3f), r2, vdupq_n_f32(-1.9515295891e-4f));
    sp = vfmaq_f32(vdupq_n_f32(-1.6666654611e-1f), r2, sp);
    float32x4_t sn = vfmaq_f32(r, vmulq_f32(r, r2), sp);
    float32x4_t cp = vfmaq_f32(vdupq_n_f32(-1.388731625493765e-3f), r2, vdupq_n_f32(2.443315711809948e-5f));
    cp = vfmaq_f32(vdupq_n_f32(4.166664568298827e-2f), r2, cp);
    float32x4_t cs = vfmaq_f32(vfmsq_f32(vdupq_n_f32(1.0f), r2, vdupq_n_f32(0.5f)), vmulq_f32(r2, r2), cp);
    int32x4_t q = vcvtq_s32_f32(j);
    uint32x4_t swap = vtstq_s32(q, vdupq_n_s32(1));
    float32x4_t s1 = vbslq_f32(swap, cs, sn), c1 = vbslq_f32(swap, sn, cs);
    uint32x4_t sneg = vtstq_s32(q, vdupq_n_s32(2));
    uint32x4_t cneg = vtstq_s32(vaddq_s32(q, vdupq_n_s32(1)), vdupq_n_s32(2));
    *so = vbslq_f32(sneg, vnegq_f32(s1), s1);
    *co = vbslq_f32(cneg, vnegq_f32(c1), c1);
}
#endif

static void istft_worker(int tid, int nt, void *vctx) {
    istft_ctx_t *c = (istft_ctx_t *)vctx;
    int t0 = (c->T * tid) / nt;
    int t1 = (c->T * (tid + 1)) / nt;
    float re[FFT_BINS], im[FFT_BINS], buf[FFT_N];
    for (int t = t0; t < t1; t++) {
        const float *h = c->head_out + (size_t)t * (2 * FFT_BINS);
        int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
        for (; k + 4 <= FFT_BINS; k += 4) {
            float32x4_t mag = vminq_f32(v_exp(vld1q_f32(h + k)), vdupq_n_f32(100.0f)), sn, cs;
            v_sincos(vld1q_f32(h + FFT_BINS + k), &sn, &cs);
            vst1q_f32(re + k, vmulq_f32(mag, cs));
            vst1q_f32(im + k, vmulq_f32(mag, sn));
        }
#endif
        for (; k < FFT_BINS; k++) {
            float mag = expf(h[k]);
            if (mag > 100.0f) mag = 100.0f;
            float ph = h[FFT_BINS + k];
            re[k] = mag * cosf(ph);
            im[k] = mag * sinf(ph);
        }
        irfft_2400(c->fft, re, im, buf);
        float *dst = c->frames + (size_t)t * FFT_N;
        for (int n = 0; n < FFT_N; n++) dst[n] = buf[n] * c->win[n];
    }
}

/* Vocos backbone on mel rows [a, b) (all T rows available), writing the head input rows. */
static int vocoder_backbone(silero_t *s, const float *mel, int a, int b, float *vx) {
    const int VD = 512, VM = 1536;
    int T = b - a;
    float *vy = (float *)malloc((size_t)T * VD * sizeof(float));
    float *vh = (float *)malloc((size_t)T * VM * sizeof(float));
    if (!vy || !vh) { free(vy); free(vh); return -1; }
    conv1d_run(s, mel + (size_t)a * 192, vx, silero_get(s, "voc.emb_w"), (const float *)silero_get(s, "voc.emb_b").data, T);
    layernorm_f32(vx, vx, (const float *)silero_get(s, "voc.n0_w").data,
                  (const float *)silero_get(s, "voc.n0_b").data, T, VD, 1e-6f);
    for (int bl = 0; bl < 8; bl++) {
        char n[48];
        #define BGET(suf) (snprintf(n, sizeof(n), "voc.b%d.%s", bl, suf), silero_get(s, n))
        tensor_t dw_w = BGET("dw_w"), dw_b = BGET("dw_b");
        tensor_t nw   = BGET("n_w"),  nb   = BGET("n_b");
        tensor_t p1_w = BGET("pw1_w"), p1_b = BGET("pw1_b");
        tensor_t p2_w = BGET("pw2_w"), p2_b = BGET("pw2_b");
        tensor_t gam  = BGET("gam");
        #undef BGET
        dw_ln_ctx_t dctx = { vx, vy, (const float *)dw_w.data, (const float *)dw_b.data,
                             (const float *)nw.data, (const float *)nb.data, T, VD, 7, 1e-6f };
        tpool_run(&s->pool, dw_ln_worker, &dctx);
        linear_run(s, vy, vh, p1_w, (const float *)p1_b.data, T);
        gelu_ctx_t gctx = { vh, T * VM };
        tpool_run(&s->pool, gelu_worker, &gctx);
        linear_run(s, vh, vy, p2_w, (const float *)p2_b.data, T);
        const float *g = (const float *)gam.data;
        for (int t = 0; t < T; t++) {
            float *xt = vx + (size_t)t * VD;
            const float *yt = vy + (size_t)t * VD;
            for (int d = 0; d < VD; d++) xt[d] += g[d] * yt[d];
        }
    }
    free(vh); free(vy);
    layernorm_f32(vx, vx, (const float *)silero_get(s, "voc.fn_w").data,
                  (const float *)silero_get(s, "voc.fn_b").data, T, VD, 1e-6f);
    return 0;
}

#define SILERO_VOC_CHUNK 256
/* Receptive field of the backbone: embedding conv 3 + eight depthwise convs 3 = 27 frames. */
#define SILERO_VOC_CTX 32

/* mel: T x 192 (time-major). Returns sample count, -1 on error. */
static int silero_vocode(silero_t *s, const float *mel, int T, float **out_pcm) {
    const int VD = 512, hop = 600, pad = (FFT_N - hop) / 2;
    int full_len = (T - 1) * hop + FFT_N;
    int nsamples = full_len - 2 * pad;
    const float *win = (const float *)silero_get(s, "voc.win").data;
    float *ola = (float *)calloc((size_t)full_len, sizeof(float));
    float *env = (float *)calloc((size_t)full_len, sizeof(float));
    float *vx = (float *)malloc((size_t)(SILERO_VOC_CHUNK + 2 * SILERO_VOC_CTX) * VD * sizeof(float));
    float *hout = (float *)malloc((size_t)SILERO_VOC_CHUNK * (2 * FFT_BINS) * sizeof(float));
    float *frames = (float *)malloc((size_t)SILERO_VOC_CHUNK * FFT_N * sizeof(float));
    int rc = -1;
    if (!ola || !env || !vx || !hout || !frames) goto done;
    for (int c0 = 0; c0 < T; c0 += SILERO_VOC_CHUNK) {
        int c1 = c0 + SILERO_VOC_CHUNK; if (c1 > T) c1 = T;
        int a = c0 - SILERO_VOC_CTX; if (a < 0) a = 0;
        int b = c1 + SILERO_VOC_CTX; if (b > T) b = T;
        double tv = silero_now();
        if (vocoder_backbone(s, mel, a, b, vx) != 0) goto done;
        s->prof_voc += silero_now() - tv;
        double th = silero_now();
        int n = c1 - c0;
        /* Head projection keeps FP32 activations for a clean magnitude/phase spectrum. */
        linear_run_ex(s, vx + (size_t)(c0 - a) * VD, hout, silero_get(s, "voc.hd_w"),
                      (const float *)silero_get(s, "voc.hd_b").data, n, 0);
        istft_ctx_t ictx = { &s->fft, hout, win, frames, n };
        tpool_run(&s->pool, istft_worker, &ictx);
        for (int t = 0; t < n; t++) {
            int off = (c0 + t) * hop;
            const float *fr = frames + (size_t)t * FFT_N;
            for (int k = 0; k < FFT_N; k++) { ola[off + k] += fr[k]; env[off + k] += win[k] * win[k]; }
        }
        s->prof_head += silero_now() - th;
    }
    {
        float *pcm = (float *)malloc((size_t)nsamples * sizeof(float));
        if (!pcm) goto done;
        for (int i = 0; i < nsamples; i++) {
            float e = env[pad + i];
            pcm[i] = (e > 1e-11f) ? (ola[pad + i] / e) : 0.0f;
        }
        *out_pcm = pcm;
        rc = nsamples;
    }
done:
    free(frames); free(hout); free(vx); free(env); free(ola);
    return rc;
}

static int silero_meta_int(const silero_t *s, const char *name, int index, int fallback) {
    tensor_t t = silero_get(s, name);
    if (!t.data || (uint32_t)index >= t.rows) return fallback;
    return (int)((const float *)t.data)[index];
}

static int silero_is_comma(const silero_t *s, int id) {
    tensor_t t = silero_get(s, "meta.comma_ids");
    for (uint32_t i = 0; t.data && i < t.rows; i++) if ((int)((const float *)t.data)[i] == id) return 1;
    return 0;
}

/* Returns sample count (48 kHz float PCM in *out_pcm), 0 for no audio, negative on error.
 * ids/types: N tokens including sos/eos. dur_idx/dur_val: fixed frame counts per token index.
 * out_durs (optional, N): final frame count per token. */
static int silero_synthesize_ex(silero_t *s, const int32_t *ids, const int32_t *types, int N, int spk, float rate,
                                const int32_t *dur_idx, const int32_t *dur_val, int ndur, int32_t *out_durs, float **out_pcm) {
    *out_pcm = NULL;
    tensor_t dp_type = silero_get(s, "dp.type"), pp_type = silero_get(s, "pp.type");
    tensor_t emb = silero_get(s, "dp.emb"), spk_t = silero_get(s, "dp.spk");
    if (N < 3 || spk < 0 || (uint32_t)spk >= spk_t.rows || !(rate > 0.0f)) return -2;
    for (int i = 0; i < N; i++) {
        if (ids[i] < 0 || (uint32_t)ids[i] >= emb.rows) return -2;
        if (types[i] < 0 || (uint32_t)types[i] >= dp_type.rows || (uint32_t)types[i] >= pp_type.rows) return -2;
    }
    for (int k = 0; k < ndur; k++) if (dur_idx[k] < 0 || dur_idx[k] >= N || dur_val[k] < 0) return -2;
    int point_id = silero_meta_int(s, "meta.point_id", 0, 7);
    float sil = ((const float *)silero_get(s, "meta.sil_value").data)[0];

    /* Acoustic model: FP32 sums (FP16 math there doubles the spectral error); vocoder: FP16 math. */
    s->no_fp16_math = 1;
#ifdef XF_EXPERIMENT
    s->no_fp16_math = getenv("XF_TAC32") != NULL;
#endif
    double t0 = silero_now();
    int emph = types[0] >= 6;
    float sos_cap = emph ? 20.0f : 5.0f;
    /* comma support ids: fixed-duration positions holding a comma-like symbol */
    int nsup = 0, pause_len = 0;
    for (int k = 0; k < ndur; k++) if (silero_is_comma(s, ids[dur_idx[k]])) {
        if (nsup == 0 || dur_val[k] > pause_len) pause_len = dur_val[k];
        nsup++;
    }
    float *d0 = (float *)malloc((size_t)N * sizeof(float));
    float *pitch = (float *)malloc((size_t)N * sizeof(float));
    int32_t *dur = (int32_t *)malloc((size_t)N * sizeof(int32_t));
    if (!d0 || !pitch || !dur) { free(d0); free(pitch); free(dur); return -1; }
    if (run_predictor(s, "dp", ids, types, N, spk, d0) != 0) { free(d0); free(pitch); free(dur); return -1; }
    for (int i = 0; i < N; i++) { float d = expf(d0[i]) - 1.0f; d0[i] = d < 0.0f ? 0.0f : d; }
    float *dh = (float *)malloc((size_t)N * sizeof(float));
    if (!dh) { free(d0); free(pitch); free(dur); return -1; }
    if (nsup > 0) {
        /* process_pauses: blend the durations predicted with commas and with points. */
        int32_t *sup = (int32_t *)malloc((size_t)N * sizeof(int32_t));
        float *d1 = (float *)malloc((size_t)N * sizeof(float));
        if (!sup || !d1) { free(sup); free(d1); free(dh); free(d0); free(pitch); free(dur); return -1; }
        memcpy(sup, ids, (size_t)N * sizeof(int32_t));
        for (int k = 0; k < ndur; k++) if (silero_is_comma(s, ids[dur_idx[k]])) sup[dur_idx[k]] = point_id;
        if (run_predictor(s, "dp", sup, types, N, spk, d1) != 0) { free(sup); free(d1); free(dh); free(d0); free(pitch); free(dur); return -1; }
        for (int i = 0; i < N; i++) { float d = expf(d1[i]) - 1.0f; d1[i] = d < 0.0f ? 0.0f : d; }
        double comma_len = 1e30, point_len = 1e30;
        for (int k = 0; k < ndur; k++) if (silero_is_comma(s, ids[dur_idx[k]])) {
            if (d0[dur_idx[k]] < comma_len) comma_len = d0[dur_idx[k]];
            if (d1[dur_idx[k]] < point_len) point_len = d1[dur_idx[k]];
        }
        if (comma_len > point_len || pause_len <= comma_len) {
            for (int i = 0; i < N; i++) dh[i] = rintf(d0[i]);
        } else if (pause_len >= point_len) {
            for (int i = 0; i < N; i++) dh[i] = rintf(d1[i]);
        } else {
            float pcf = (float)((pause_len - comma_len) / (point_len - comma_len));
            float ccf = (float)((point_len - pause_len) / (point_len - comma_len));
            for (int i = 0; i < N; i++) dh[i] = rintf(d0[i] * ccf + d1[i] * pcf);
        }
        free(sup); free(d1);
    } else {
        for (int i = 0; i < N; i++) dh[i] = rintf(d0[i]);
        if (dh[0] > sos_cap) dh[0] = sos_cap;
    }
    free(d0);
    for (int i = 0; i < N; i++) dh[i] = rintf(dh[i] / rate);
    for (int k = 0; k < ndur; k++) dh[dur_idx[k]] = (float)dur_val[k];
    /* fx_durs */
    if (dh[0] > sos_cap) dh[0] = sos_cap;
    if (emph) { int n = N - 1 < 5 ? N - 1 : 5; for (int i = 1; i < n; i++) if (dh[i] < 5.0f) dh[i] = 5.0f; }
    if (dh[N - 1] > 7.0f) dh[N - 1] = 7.0f;
    dh[N - 2] = 13.0f;
    if (dh[N - 3] > 13.0f) dh[N - 3] = 13.0f;
    long T = 0;
    for (int i = 0; i < N; i++) { dur[i] = (int32_t)(dh[i] + 0.5f); if (dur[i] < 0) dur[i] = 0; T += dur[i]; }
    free(dh);
    if (out_durs) memcpy(out_durs, dur, (size_t)N * sizeof(int32_t));
    if (run_predictor(s, "pp", ids, types, N, spk, pitch) != 0) { free(pitch); free(dur); return -1; }
    for (int i = 0; i < N; i++) if (fabsf(pitch[i]) < 0.001f) pitch[i] = 0.0f; /* update_pitch_coef with coefs 1 */
    s->prof_dp += silero_now() - t0;
    if (T <= 0) { free(pitch); free(dur); return 0; }
    if (T > 60000) { free(pitch); free(dur); return -3; } /* > 12.5 minutes: corrupt input */

    double t1 = silero_now();
    const int D = 128;
    float *enc = (float *)malloc((size_t)N * D * sizeof(float));
    float *pproj = (float *)malloc((size_t)N * D * sizeof(float));
    const float *EPE = silero_pe(s, D, N);
    if (!enc || !pproj || !EPE) { free(enc); free(pproj); free(pitch); free(dur); return -1; }
    const float *TE = (const float *)silero_get(s, "tac.emb").data;
    float enc_psc = ((const float *)silero_get(s, "enc.pe_scale").data)[0];
    for (int t = 0; t < N; t++)
        for (int d = 0; d < D; d++)
            enc[(size_t)t * D + d] = TE[(size_t)ids[t] * D + d] + enc_psc * EPE[(size_t)t * D + d];
    for (int l = 0; l < 4; l++) {
        char lname[32]; snprintf(lname, sizeof(lname), "enc.l%d", l);
        tf_layer_run(s, lname, enc, N, D, 2);
    }
    layernorm_f32(enc, enc, (const float *)silero_get(s, "enc.norm.w").data,
                  (const float *)silero_get(s, "enc.norm.b").data, N, D, 1e-5f);
    conv1d_run(s, pitch, pproj, silero_get(s, "tac.pproj_w"), (const float *)silero_get(s, "tac.pproj_b").data, N);
    const float *sp_vec = (const float *)silero_get(s, "tac.spk").data + (size_t)spk * D;
    for (int t = 0; t < N; t++)
        for (int d = 0; d < D; d++) enc[(size_t)t * D + d] = (enc[(size_t)t * D + d] + sp_vec[d]) + pproj[(size_t)t * D + d];
    free(pproj); free(pitch);
    s->prof_enc += silero_now() - t1;

    double t2 = silero_now();
    const float *DPE = silero_pe(s, D, (int)T);
    float *dec = (float *)malloc((size_t)T * D * sizeof(float));
    if (!dec || !DPE) { free(dec); free(enc); free(dur); return -1; }
    long pos = 0;
    for (int i = 0; i < N; i++)
        for (int r = 0; r < dur[i]; r++, pos++) memcpy(dec + (size_t)pos * D, enc + (size_t)i * D, (size_t)D * sizeof(float));
    free(enc);
    float dec_psc = ((const float *)silero_get(s, "dec.pe_scale").data)[0];
    for (long t = 0; t < T; t++)
        for (int d = 0; d < D; d++) dec[(size_t)t * D + d] += dec_psc * DPE[(size_t)t * D + d];
    tf_layer_run(s, "dec.pre0", dec, (int)T, D, 2);
    int T_pad = (int)((T + 2) / 3) * 3;
    int T_dn = T_pad / 3;
    float *dn = (float *)calloc((size_t)T_dn * D, sizeof(float));
    float *up = (float *)malloc((size_t)T_pad * D * sizeof(float));
    if (!dn || !up) { free(dn); free(up); free(dec); free(dur); return -1; }
    for (int i = 0; i < T_dn; i++)
        for (int k = 0; k < 3; k++) {
            long ti = (long)i * 3 + k;
            if (ti < T) for (int d = 0; d < D; d++) dn[(size_t)i * D + d] += dec[(size_t)ti * D + d] * (1.0f / 3.0f);
        }
    tf_layer_run(s, "dec.sh1", dn, T_dn, D, 2);
    linear_run(s, dn, up, silero_get(s, "dec.up_w"), (const float *)silero_get(s, "dec.up_b").data, T_dn);
    free(dn);
    for (long i = 0; i < T * D; i++) dec[i] += up[i];
    free(up);
    tf_layer_run(s, "dec.post0", dec, (int)T, D, 2);
    layernorm_f32(dec, dec, (const float *)silero_get(s, "dec.norm.w").data,
                  (const float *)silero_get(s, "dec.norm.b").data, (int)T, D, 1e-5f);
    float *mel = (float *)malloc((size_t)T * 192 * sizeof(float));
    if (!mel) { free(dec); free(dur); return -1; }
    linear_run(s, dec, mel, silero_get(s, "tac.lin_w"), (const float *)silero_get(s, "tac.lin_b").data, (int)T);
    free(dec);
    /* fx_pauses: fixed-duration tokens become silence frames (after the first ten). */
    for (int k = 0; k < ndur; k++) {
        int sid = dur_idx[k];
        long start = 0;
        for (int i = 0; i < sid; i++) start += dur[i];
        long a = dur[sid] > 10 ? start + 10 : start, b = start + dur[sid];
        for (long t = a; t < b && t < T; t++) for (int c = 0; c < 192; c++) mel[(size_t)t * 192 + c] = sil;
    }
    free(dur);
    s->prof_dec += silero_now() - t2;

    s->no_fp16_math = 0;
#ifdef XF_EXPERIMENT
    s->no_fp16_math = getenv("XF_VOC32") != NULL;
#endif
    int n = silero_vocode(s, mel, (int)T, out_pcm);
    free(mel);
    return n;
}

/* Names the engine reads; silero_open callers check them before the first synthesis. */
static int silero_validate(const silero_t *s) {
    static const char *fixed[] = {
        "dp.emb","dp.spk","dp.type","dp.focus","dp.pe_scale","dp.norm.w","dp.norm.b","dp.lin_w","dp.lin_b",
        "pp.emb","pp.spk","pp.type","pp.focus","pp.pe_scale","pp.norm.w","pp.norm.b","pp.lin_w","pp.lin_b",
        "tac.emb","tac.spk","tac.pproj_w","tac.pproj_b","enc.pe_scale","enc.norm.w","enc.norm.b",
        "dec.pe_scale","dec.up_w","dec.up_b","dec.norm.w","dec.norm.b","tac.lin_w","tac.lin_b",
        "voc.emb_w","voc.emb_b","voc.n0_w","voc.n0_b","voc.fn_w","voc.fn_b","voc.hd_w","voc.hd_b","voc.win",
        "meta.comma_ids","meta.point_id","meta.sil_value" };
    static const char *layer[] = { "in_w","in_b","out_w","out_b","n1_w","n1_b","c1_w","c1_b","c2_w","c2_b","n2_w","n2_b" };
    static const char *block[] = { "dw_w","dw_b","n_w","n_b","pw1_w","pw1_b","pw2_w","pw2_b","gam" };
    char n[64];
    for (size_t i = 0; i < sizeof(fixed) / sizeof(*fixed); i++) if (!silero_get(s, fixed[i]).data) return -1;
    const char *pre[] = { "dp.l0","dp.l1","dp.l2","dp.l3","pp.l0","pp.l1","pp.l2","pp.l3",
                          "enc.l0","enc.l1","enc.l2","enc.l3","dec.pre0","dec.sh1","dec.post0" };
    for (size_t p = 0; p < sizeof(pre) / sizeof(*pre); p++)
        for (size_t i = 0; i < sizeof(layer) / sizeof(*layer); i++) {
            snprintf(n, sizeof(n), "%s.%s", pre[p], layer[i]);
            if (!silero_get(s, n).data) return -1;
        }
    for (int b = 0; b < 8; b++)
        for (size_t i = 0; i < sizeof(block) / sizeof(*block); i++) {
            snprintf(n, sizeof(n), "voc.b%d.%s", b, block[i]);
            if (!silero_get(s, n).data) return -1;
        }
    if (silero_get(s, "voc.hd_w").rows != 2 * FFT_BINS || silero_get(s, "voc.win").rows != FFT_N) return -1;
    if (silero_get(s, "dp.emb").cols != 64 || silero_get(s, "tac.emb").cols != 128) return -1;
    return 0;
}

#endif /* XREALTTS_SILERO_H */
