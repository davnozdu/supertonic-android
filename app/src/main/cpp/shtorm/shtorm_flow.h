/*
 * shtorm_flow.h - Shtorm (PocketTTS) flow network (SimpleMLPAdaLN) and text embedding table
 * on the shared XTTS core. Replaces the flow_lm_flow / text_conditioner ONNX sessions.
 * The timestep embeddings of the fixed (s, t) steps are computed once at open; per frame the
 * condition projection runs once and every flow step reuses it.
 */
#ifndef SKAZ_SHTORM_FLOW_H
#define SKAZ_SHTORM_FLOW_H

#include "../xtts/xtts_core.h"

#define SFLOW_D 512
#define SFLOW_MAX_STEPS 16

typedef struct {
    xtts_t w;
    int blocks, nsteps;
    float dt;
    float tcomb[SFLOW_MAX_STEPS][SFLOW_D];
    float *ce, *y, *mod, *x, *h, *h2;
    float *ys;          /* [nsteps][D] modulation inputs: all steps go through mod_w in one pass */
} sflow_t;

static float sflow_silu(float v) { return v / (1.0f + expf(-v)); }

static void sflow_layernorm(const float *x, float *y, const float *w, const float *b, int D, float eps) {
    float mean = 0.0f;
    for (int d = 0; d < D; d++) mean += x[d];
    mean /= (float)D;
    float var = 0.0f;
    for (int d = 0; d < D; d++) { float v = x[d] - mean; var += v * v; }
    float inv = 1.0f / sqrtf(var / (float)D + eps);
    for (int d = 0; d < D; d++) y[d] = w ? (x[d] - mean) * inv * w[d] + b[d] : (x[d] - mean) * inv;
}

/* TimestepEmbedder: [cos(t f), sin(t f)] -> Linear -> SiLU -> Linear -> "RMSNorm" (unbiased variance). */
static void sflow_time(sflow_t *f, int k, float t, float *out) {
    char n[32];
    #define TG(s) (snprintf(n, sizeof n, "te%d.%s", k, s), silero_get(&f->w, n))
    tensor_t fr = TG("freqs");
    int half = (int)fr.rows;
    float emb[512], h[SFLOW_D];
    for (int i = 0; i < half; i++) {
        float a = t * ((const float *)fr.data)[i];
        emb[i] = cosf(a); emb[half + i] = sinf(a);
    }
    linear_run(&f->w, emb, h, TG("lin1_w"), (const float *)TG("lin1_b").data, 1);
    for (int i = 0; i < SFLOW_D; i++) h[i] = sflow_silu(h[i]);
    linear_run(&f->w, h, out, TG("lin2_w"), (const float *)TG("lin2_b").data, 1);
    const float *alpha = (const float *)TG("alpha").data;
    #undef TG
    float mean = 0.0f;
    for (int i = 0; i < SFLOW_D; i++) mean += out[i];
    mean /= (float)SFLOW_D;
    float var = 0.0f;
    for (int i = 0; i < SFLOW_D; i++) { float v = out[i] - mean; var += v * v; }
    var = var / (float)(SFLOW_D - 1) + 1e-5f;
    float r = 1.0f / sqrtf(var);
    for (int i = 0; i < SFLOW_D; i++) out[i] = out[i] * (alpha[i] * r);
}

static void sflow_set_steps(sflow_t *f, int nsteps) {
    if (nsteps < 1) nsteps = 1;
    if (nsteps > SFLOW_MAX_STEPS) nsteps = SFLOW_MAX_STEPS;
    f->nsteps = nsteps;
    f->dt = 1.0f / (float)nsteps;
    for (int j = 0; j < nsteps; j++) {
        float s = (float)j / (float)nsteps, t = s + f->dt, a[SFLOW_D], b[SFLOW_D];
        sflow_time(f, 0, s, a);
        sflow_time(f, 1, t, b);
        for (int i = 0; i < SFLOW_D; i++) f->tcomb[j][i] = (a[i] + b[i]) / 2.0f;
    }
}

static void sflow_close(sflow_t *f) {
    free(f->ce); free(f->y); free(f->ys); free(f->mod); free(f->x); free(f->h); free(f->h2);
    silero_close(&f->w);
    memset(f, 0, sizeof(*f));
}

static int sflow_open(sflow_t *f, const char *path, int threads, int nsteps) {
    memset(f, 0, sizeof(*f));
    if (silero_open(&f->w, path, threads) != 0) return -1;
    f->w.fp16_rows = 1;
    static const char *need[] = { "cond_w","cond_b","in_w","in_b","mod_w","mod_b","fin_w","fin_b","meta.blocks","text_emb",
        "te0.lin1_w","te0.lin1_b","te0.lin2_w","te0.lin2_b","te0.alpha","te0.freqs",
        "te1.lin1_w","te1.lin1_b","te1.lin2_w","te1.lin2_b","te1.alpha","te1.freqs" };
    for (size_t i = 0; i < sizeof need / sizeof *need; i++) if (!silero_get(&f->w, need[i]).data) { sflow_close(f); return -1; }
    f->blocks = (int)((const float *)silero_get(&f->w, "meta.blocks").data)[0];
    tensor_t mod = silero_get(&f->w, "mod_w");
    if (f->blocks < 1 || f->blocks > 32 || mod.rows != (uint32_t)(f->blocks * 3 + 2) * SFLOW_D
        || silero_get(&f->w, "cond_w").rows != SFLOW_D || silero_get(&f->w, "fin_w").rows != 32
        || silero_get(&f->w, "te0.freqs").rows > 256) { sflow_close(f); return -1; }
    for (int b = 0; b < f->blocks; b++) {
        char n[32];
        static const char *bn[] = { "ln_w","ln_b","m0_w","m0_b","m2_w","m2_b" };
        for (int i = 0; i < 6; i++) { snprintf(n, sizeof n, "b%d.%s", b, bn[i]); if (!silero_get(&f->w, n).data) { sflow_close(f); return -1; } }
    }
    f->ce = (float *)malloc(SFLOW_D * sizeof(float));
    f->y = (float *)malloc(SFLOW_D * sizeof(float));
    f->mod = (float *)malloc((size_t)SFLOW_MAX_STEPS * mod.rows * sizeof(float));
    f->ys = (float *)malloc((size_t)SFLOW_MAX_STEPS * SFLOW_D * sizeof(float));
    f->x = (float *)malloc(SFLOW_D * sizeof(float));
    f->h = (float *)malloc(SFLOW_D * sizeof(float));
    f->h2 = (float *)malloc(SFLOW_D * sizeof(float));
    if (!f->ce || !f->y || !f->ys || !f->mod || !f->x || !f->h || !f->h2) { sflow_close(f); return -1; }
    sflow_set_steps(f, nsteps);
    return 0;
}

/* One flow evaluation for step j: dir[32] = flow(c, s_j, t_j, x). ce = cond projection of c. */
static void sflow_eval(sflow_t *f, int j, const float *x32, float *dir) {
    const int D = SFLOW_D;
    const float *mod = f->mod + (size_t)j * silero_get(&f->w, "mod_w").rows;  /* filled by sflow_condition */
    linear_run(&f->w, x32, f->x, silero_get(&f->w, "in_w"), (const float *)silero_get(&f->w, "in_b").data, 1);
    for (int b = 0; b < f->blocks; b++) {
        char n[32];
        #define BG(s) (snprintf(n, sizeof n, "b%d.%s", b, s), silero_get(&f->w, n))
        const float *shift = mod + (size_t)b * 3 * D, *scale = shift + D, *gate = scale + D;
        sflow_layernorm(f->x, f->h, (const float *)BG("ln_w").data, (const float *)BG("ln_b").data, D, 1e-6f);
        for (int i = 0; i < D; i++) f->h[i] = f->h[i] * (1.0f + scale[i]) + shift[i];
        linear_run(&f->w, f->h, f->h2, BG("m0_w"), (const float *)BG("m0_b").data, 1);
        for (int i = 0; i < D; i++) f->h2[i] = sflow_silu(f->h2[i]);
        linear_run(&f->w, f->h2, f->h, BG("m2_w"), (const float *)BG("m2_b").data, 1);
        #undef BG
        for (int i = 0; i < D; i++) f->x[i] += gate[i] * f->h[i];
    }
    const float *shift = mod + (size_t)f->blocks * 3 * D, *scale = shift + D;
    sflow_layernorm(f->x, f->h, NULL, NULL, D, 1e-6f);
    for (int i = 0; i < D; i++) f->h[i] = f->h[i] * (1.0f + scale[i]) + shift[i];
    linear_run(&f->w, f->h, dir, silero_get(&f->w, "fin_w"), (const float *)silero_get(&f->w, "fin_b").data, 1);
}

static void sflow_condition(sflow_t *f, const float *c1024) {
    linear_run(&f->w, c1024, f->ce, silero_get(&f->w, "cond_w"), (const float *)silero_get(&f->w, "cond_b").data, 1);
    /* The modulation of every step depends only on c and the step's time, not on x: one pass over mod_w
     * (the head's largest matrix) for all steps instead of one per step. */
    for (int j = 0; j < f->nsteps; j++)
        for (int i = 0; i < SFLOW_D; i++) f->ys[(size_t)j * SFLOW_D + i] = sflow_silu(f->tcomb[j][i] + f->ce[i]);
    linear_run(&f->w, f->ys, f->mod, silero_get(&f->w, "mod_w"), (const float *)silero_get(&f->w, "mod_b").data, f->nsteps);
}

/* Whole frame: x (noise in, latent out) integrated over all steps, as the ONNX loop did. */
static void sflow_frame(sflow_t *f, const float *c1024, float *x32) {
    float dir[32];
    sflow_condition(f, c1024);
    for (int j = 0; j < f->nsteps; j++) {
        sflow_eval(f, j, x32, dir);
        for (int i = 0; i < 32; i++) x32[i] += dir[i] * f->dt;
    }
}

/* text_conditioner: rows of the embedding table. Returns -1 for an unknown token. */
static int sflow_text(sflow_t *f, const int64_t *ids, int n, float *out) {
    tensor_t e = silero_get(&f->w, "text_emb");
    for (int i = 0; i < n; i++) {
        if (ids[i] < 0 || (uint64_t)ids[i] >= e.rows) return -1;
        memcpy(out + (size_t)i * e.cols, (const float *)e.data + (size_t)ids[i] * e.cols, e.cols * sizeof(float));
    }
    return 0;
}

#endif /* SKAZ_SHTORM_FLOW_H */
