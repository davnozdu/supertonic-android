/* gigaam.c — GigaAM v4 e2e RNN-T на C: мел-признаки, Zapformer-энкодер,
 * LSTM-предиктор и жадный transducer. Архитектура повторяет ZapformerEncoder
 * из salute-developers/GigaAM (gigaam/encoder.py) в офлайн-режиме.
 *
 * Пул потоков и int8-ядра — из общего ядра движков Skaz (xtts_core.h, MIT).
 * Линейные слои считаются в int8: веса — точный перевод uint8-весов ONNX со
 * сдвигом нулевой точки, активации квантуются по строкам симметрично. */
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif
#ifdef __APPLE__
#define _DARWIN_C_SOURCE
#endif

#include "gigaam.h"

#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#if defined(__linux__)
#include <sys/auxv.h>
#elif defined(__APPLE__)
#include <sys/sysctl.h>
#endif

/* Умеет ли процессор умножать матрицы int8 (i8mm). */
static int has_i8mm(void) {
    static int known = -1;
    if (known < 0) {
        int yes = 0;
#if defined(__linux__)
        yes = (getauxval(26 /* AT_HWCAP2 */) >> 13) & 1;
#elif defined(__APPLE__)
        size_t n = sizeof yes;
        if (sysctlbyname("hw.optional.arm.FEAT_I8MM", &yes, &n, NULL, 0)) yes = 0;
#endif
        if (getenv("GIGAAM_NO_I8MM")) yes = 0;
        known = yes;
    }
    return known;
}

/* exp по четыре числа, относительная ошибка около 2e-7. */
static inline float32x4_t vexp(float32x4_t x) {
    x = vminq_f32(vmaxq_f32(x, vdupq_n_f32(-87.0f)), vdupq_n_f32(88.0f));
    float32x4_t n = vrndnq_f32(vmulq_n_f32(x, 1.44269504088896341f));
    float32x4_t r = vfmsq_f32(x, n, vdupq_n_f32(0.693359375f));
    r = vfmsq_f32(r, n, vdupq_n_f32(-2.12194440e-4f));
    float32x4_t p = vdupq_n_f32(1.9875691500e-4f);
    p = vfmaq_f32(vdupq_n_f32(1.3981999507e-3f), p, r);
    p = vfmaq_f32(vdupq_n_f32(8.3334519073e-3f), p, r);
    p = vfmaq_f32(vdupq_n_f32(4.1665795894e-2f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.6666665459e-1f), p, r);
    p = vfmaq_f32(vdupq_n_f32(5.0000001201e-1f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.0f), p, r);
    p = vfmaq_f32(vdupq_n_f32(1.0f), p, r);
    return vreinterpretq_f32_s32(vaddq_s32(vreinterpretq_s32_f32(p), vshlq_n_s32(vcvtq_s32_f32(n), 23)));
}
static inline float32x4_t vsigm(float32x4_t v) {
    float32x4_t one = vdupq_n_f32(1.0f);
    return vdivq_f32(one, vaddq_f32(one, vexp(vnegq_f32(v))));
}
#endif

/* ============================== пул потоков ============================== */

#define MAX_THREADS 16
typedef void (*work_fn)(int tid, int nt, void *ctx);

typedef struct {
    int n;
    pthread_t th[MAX_THREADS];
    pthread_mutex_t mu;
    pthread_cond_t cv_start, cv_done;
    work_fn fn;
    void *ctx;
    int gen, active, stop;
} pool_t;

typedef struct { pool_t *p; int tid; } pool_arg;

static double now_s(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static inline void relax(void) {
#if defined(__aarch64__)
    __asm__ __volatile__("yield");
#endif
}

/* Потоки недолго крутятся в ожидании следующей операции, потом засыпают:
 * между слоями проходят микросекунды, и будить их через условную переменную
 * дороже самой работы. Вне распознавания все спят. */
#define SPIN_S 60e-6

static void *pool_worker(void *arg) {
    pool_arg *a = arg;
    pool_t *p = a->p;
    int tid = a->tid, mine = 0;
    free(a);
    for (;;) {
        int g = __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE);
        if (g == mine && !__atomic_load_n(&p->stop, __ATOMIC_ACQUIRE)) {
            double until = now_s() + SPIN_S;
            for (int i = 0;; i++) {
                relax();
                g = __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE);
                if (g != mine || __atomic_load_n(&p->stop, __ATOMIC_ACQUIRE)) break;
                if ((i & 63) == 63 && now_s() > until) {
                    pthread_mutex_lock(&p->mu);
                    while (!p->stop && __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE) == mine)
                        pthread_cond_wait(&p->cv_start, &p->mu);
                    pthread_mutex_unlock(&p->mu);
                    g = __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE);
                    break;
                }
            }
        }
        if (__atomic_load_n(&p->stop, __ATOMIC_ACQUIRE)) break;
        mine = g;
        p->fn(tid, p->n, p->ctx);
        if (__atomic_sub_fetch(&p->active, 1, __ATOMIC_ACQ_REL) == 0) {
            pthread_mutex_lock(&p->mu);
            pthread_cond_signal(&p->cv_done);
            pthread_mutex_unlock(&p->mu);
        }
    }
    return NULL;
}

static int pool_init(pool_t *p, int n) {
    memset(p, 0, sizeof *p);
    if (n < 1) n = 1;
    if (n > MAX_THREADS) n = MAX_THREADS;
    p->n = n;
    pthread_mutex_init(&p->mu, NULL);
    pthread_cond_init(&p->cv_start, NULL);
    pthread_cond_init(&p->cv_done, NULL);
    for (int i = 1; i < n; i++) {
        pool_arg *a = malloc(sizeof *a);
        if (!a) { p->n = i; return -1; }
        a->p = p;
        a->tid = i;
        if (pthread_create(&p->th[i], NULL, pool_worker, a)) { free(a); p->n = i; return -1; }
    }
    return 0;
}

static void pool_run(pool_t *p, work_fn fn, void *ctx) {
    if (p->n <= 1) { fn(0, 1, ctx); return; }
    p->fn = fn;
    p->ctx = ctx;
    __atomic_store_n(&p->active, p->n - 1, __ATOMIC_RELEASE);
    pthread_mutex_lock(&p->mu);
    __atomic_add_fetch(&p->gen, 1, __ATOMIC_RELEASE);
    pthread_cond_broadcast(&p->cv_start);
    pthread_mutex_unlock(&p->mu);
    fn(0, p->n, ctx);
    double until = now_s() + SPIN_S;
    for (int i = 0; __atomic_load_n(&p->active, __ATOMIC_ACQUIRE) > 0; i++) {
        relax();
        if ((i & 63) == 63 && now_s() > until) {
            pthread_mutex_lock(&p->mu);
            while (__atomic_load_n(&p->active, __ATOMIC_ACQUIRE) > 0) pthread_cond_wait(&p->cv_done, &p->mu);
            pthread_mutex_unlock(&p->mu);
            break;
        }
    }
}

static void pool_destroy(pool_t *p) {
    if (p->n > 1) {
        pthread_mutex_lock(&p->mu);
        __atomic_store_n(&p->stop, 1, __ATOMIC_RELEASE);
        pthread_cond_broadcast(&p->cv_start);
        pthread_mutex_unlock(&p->mu);
        for (int i = 1; i < p->n; i++) pthread_join(p->th[i], NULL);
    }
    pthread_mutex_destroy(&p->mu);
    pthread_cond_destroy(&p->cv_start);
    pthread_cond_destroy(&p->cv_done);
}

/* Делит [0, n) на части по потокам с шагом align. */
static void split(int n, int align, int tid, int nt, int *a, int *b) {
    int blocks = (n + align - 1) / align;
    *a = (int)((long)blocks * tid / nt) * align;
    *b = (int)((long)blocks * (tid + 1) / nt) * align;
    if (*b > n) *b = n;
    if (*a > n) *a = n;
}

/* ============================== файл весов ============================== */

#define DT_F32 0
#define DT_I8 1

typedef struct {
    char name[64];
    uint32_t dtype, ndim, shape[2];
    uint64_t offset, nbytes;
} entry_t;

typedef struct {
    const int8_t *w;     /* [out][in] */
    const float *scale;  /* [out] */
    const float *zero;   /* [out] */
    const float *b;      /* [out] или NULL */
    int out, in;
} qlin;

typedef struct {
    qlin ff1_in, ff1_out, qk, vg, o, cv_in, cv_out, ff2_in, ff2_out;
    const float *in_norm, *norm, *cv_dw, *cv_dw_b, *cv_mean;
    int conv;
} layer_t;

typedef struct {
    int ds, dim, nl, heads, conv, in_dim;
    const float *proj; /* [dim][in_dim], масштаб уже внутри */
    const float *rs;   /* [nl + 1] */
    float in_scale;
    layer_t *layers;
} zstack_t;

#define NSTACK_MAX 8
#define QD 32 /* размер головы q, k и v во всех стеках v4 */

struct gigaam {
    void *map;
    size_t size;
    uint32_t count;
    const entry_t *entries;
    pool_t pool;
    char err[256];

    /* признаки */
    const float *window, *fbanks; /* [320], [64][161] */
    float *dft_cos, *dft_sin;     /* [161][320] */

    /* фронтенд */
    qlin conv1, conv2, fe_out;
    const float *conv1_b, *conv2_b, *conv3, *conv3_b, *dw, *dw_b, *pw1, *pw1_b, *pw2, *pw2_b;
    float *conv1_w, *conv2_w; /* развёрнутые во float */

    int nstack;
    zstack_t st[NSTACK_MAX];
    float out_scale;

    /* предиктор и joint */
    const float *embed, *lstm_w, *lstm_r, *lstm_b; /* [V][320], [1280][320] x2, [1280] */
    qlin j_enc, j_pred, j_out;
    int vocab;

    double t_mel, t_enc, t_dec;
};

static int fail(gigaam *g, const char *msg, const char *name) {
    snprintf(g->err, sizeof g->err, "%s%s%s", msg, name ? ": " : "", name ? name : "");
    return -1;
}

static const entry_t *find(gigaam *g, const char *name) {
    for (uint32_t i = 0; i < g->count; i++)
        if (!strncmp(g->entries[i].name, name, 64)) return &g->entries[i];
    return NULL;
}

static const float *get_f32(gigaam *g, const char *name, size_t expect) {
    const entry_t *e = find(g, name);
    if (!e || e->dtype != DT_F32) { fail(g, "нет тензора", name); return NULL; }
    if (expect && (size_t)e->shape[0] * e->shape[1] != expect) { fail(g, "неверный размер", name); return NULL; }
    return (const float *)((const uint8_t *)g->map + e->offset);
}

static int get_q(gigaam *g, const char *name, qlin *q, int out, int in) {
    const entry_t *e = find(g, name);
    if (!e || e->dtype != DT_I8) return fail(g, "нет тензора", name);
    if ((int)e->shape[0] != out || (int)e->shape[1] != in) return fail(g, "неверный размер", name);
    const uint8_t *p = (const uint8_t *)g->map + e->offset;
    q->w = (const int8_t *)p;
    q->scale = (const float *)(p + (size_t)out * in);
    q->zero = q->scale + out;
    q->out = out;
    q->in = in;
    char bn[80];
    snprintf(bn, sizeof bn, "%s.b", name);
    q->b = get_f32(g, bn, (size_t)out);
    return q->b ? 0 : -1;
}

/* ============================== int8-ядра ============================== */

/* Квантует строку активаций симметрично: q = round(x / s), s = max|x| / 127.
 * Возвращает s; *sum — сумма q (для поправки на нулевую точку веса). */
static float quant_row(const float *x, int8_t *q, int K, int32_t *sum) {
    float m = 0.0f;
    int k = 0;
#if defined(__aarch64__)
    float32x4_t vm = vdupq_n_f32(0);
    for (; k + 4 <= K; k += 4) vm = vmaxq_f32(vm, vabsq_f32(vld1q_f32(x + k)));
    m = vmaxvq_f32(vm);
#endif
    for (; k < K; k++) { float a = fabsf(x[k]); if (a > m) m = a; }
    if (m < 1e-30f) { memset(q, 0, (size_t)K); *sum = 0; return 0.0f; }
    float inv = 127.0f / m;
    int32_t s = 0;
    k = 0;
#if defined(__aarch64__)
    float32x4_t vi = vdupq_n_f32(inv);
    int32x4_t vs = vdupq_n_s32(0);
    for (; k + 16 <= K; k += 16) {
        int32x4_t i0 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k), vi));
        int32x4_t i1 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k + 4), vi));
        int32x4_t i2 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k + 8), vi));
        int32x4_t i3 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k + 12), vi));
        vs = vaddq_s32(vs, vaddq_s32(vaddq_s32(i0, i1), vaddq_s32(i2, i3)));
        int16x8_t a = vcombine_s16(vqmovn_s32(i0), vqmovn_s32(i1));
        int16x8_t b = vcombine_s16(vqmovn_s32(i2), vqmovn_s32(i3));
        vst1q_s8(q + k, vcombine_s8(vqmovn_s16(a), vqmovn_s16(b)));
    }
    s = vaddvq_s32(vs);
#endif
    for (; k < K; k++) {
        int v = (int)lrintf(x[k] * inv);
        if (v > 127) v = 127;
        if (v < -127) v = -127;
        q[k] = (int8_t)v;
        s += v;
    }
    *sum = s;
    return m / 127.0f;
}

#if defined(__aarch64__)
__attribute__((target("dotprod")))
static int32_t dot_i8(const int8_t *a, const int8_t *b, int K) {
    int32x4_t s0 = vdupq_n_s32(0), s1 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 32 <= K; k += 32) {
        s0 = vdotq_s32(s0, vld1q_s8(a + k), vld1q_s8(b + k));
        s1 = vdotq_s32(s1, vld1q_s8(a + k + 16), vld1q_s8(b + k + 16));
    }
    for (; k + 16 <= K; k += 16) s0 = vdotq_s32(s0, vld1q_s8(a + k), vld1q_s8(b + k));
    int32_t s = vaddvq_s32(vaddq_s32(s0, s1));
    for (; k < K; k++) s += (int32_t)a[k] * b[k];
    return s;
}

/* 4 строки весов x 4 строки активаций, K кратно 16. */
__attribute__((target("dotprod")))
static void k4x4(const int8_t *w, size_t ldw, const int8_t *x, size_t ldx, int K, int32_t r[4][4]) {
    int32x4_t c[4][4];
    for (int i = 0; i < 4; i++)
        for (int j = 0; j < 4; j++) c[i][j] = vdupq_n_s32(0);
    const int8_t *w0 = w, *w1 = w + ldw, *w2 = w + 2 * ldw, *w3 = w + 3 * ldw;
    const int8_t *x0 = x, *x1 = x + ldx, *x2 = x + 2 * ldx, *x3 = x + 3 * ldx;
    for (int k = 0; k < K; k += 16) {
        int8x16_t a0 = vld1q_s8(w0 + k), a1 = vld1q_s8(w1 + k), a2 = vld1q_s8(w2 + k), a3 = vld1q_s8(w3 + k);
        int8x16_t b;
        b = vld1q_s8(x0 + k);
        c[0][0] = vdotq_s32(c[0][0], b, a0); c[0][1] = vdotq_s32(c[0][1], b, a1);
        c[0][2] = vdotq_s32(c[0][2], b, a2); c[0][3] = vdotq_s32(c[0][3], b, a3);
        b = vld1q_s8(x1 + k);
        c[1][0] = vdotq_s32(c[1][0], b, a0); c[1][1] = vdotq_s32(c[1][1], b, a1);
        c[1][2] = vdotq_s32(c[1][2], b, a2); c[1][3] = vdotq_s32(c[1][3], b, a3);
        b = vld1q_s8(x2 + k);
        c[2][0] = vdotq_s32(c[2][0], b, a0); c[2][1] = vdotq_s32(c[2][1], b, a1);
        c[2][2] = vdotq_s32(c[2][2], b, a2); c[2][3] = vdotq_s32(c[2][3], b, a3);
        b = vld1q_s8(x3 + k);
        c[3][0] = vdotq_s32(c[3][0], b, a0); c[3][1] = vdotq_s32(c[3][1], b, a1);
        c[3][2] = vdotq_s32(c[3][2], b, a2); c[3][3] = vdotq_s32(c[3][3], b, a3);
    }
    for (int i = 0; i < 4; i++)
        for (int j = 0; j < 4; j++) r[i][j] = vaddvq_s32(c[i][j]);
}
#else
static int32_t dot_i8(const int8_t *a, const int8_t *b, int K) {
    int32_t s = 0;
    for (int k = 0; k < K; k++) s += (int32_t)a[k] * b[k];
    return s;
}
static void k4x4(const int8_t *w, size_t ldw, const int8_t *x, size_t ldx, int K, int32_t r[4][4]) {
    for (int i = 0; i < 4; i++)
        for (int j = 0; j < 4; j++) r[i][j] = dot_i8(w + j * ldw, x + i * ldx, K);
}
#endif

#if defined(__aarch64__)
/* Две строки по K (кратно 16) — вперемежку по 8 байт, как любит smmla. */
static void pack2(const int8_t *a, const int8_t *b, int K, int8_t *o) {
    for (int k = 0; k < K; k += 8, o += 16) vst1q_s8(o, vcombine_s8(vld1_s8(a + k), vld1_s8(b + k)));
}

/* 4 строки весов x 8 строк активаций; и те и другие уже переложены pack2. r[строка активаций][вес]. */
__attribute__((target("i8mm")))
static void m4x8(const int8_t *w, const int8_t *x, int K, int32_t r[8][4]) {
    int32x4_t c0 = vdupq_n_s32(0), c1 = c0, c2 = c0, c3 = c0, c4 = c0, c5 = c0, c6 = c0, c7 = c0;
    int32x4_t d0 = c0, d1 = c0, d2 = c0, d3 = c0, d4 = c0, d5 = c0, d6 = c0, d7 = c0;
    const int8_t *w0 = w, *w1 = w + 2 * (size_t)K;
    const int8_t *x0 = x, *x1 = x + 2 * (size_t)K, *x2 = x + 4 * (size_t)K, *x3 = x + 6 * (size_t)K;
    /* Два набора сумм: иначе умножители ждут предыдущий результат. */
    for (int k = 0; k < 2 * K; k += 32) {
        int8x16_t a = vld1q_s8(w0 + k), b = vld1q_s8(w1 + k);
        int8x16_t p = vld1q_s8(x0 + k), q = vld1q_s8(x1 + k), s = vld1q_s8(x2 + k), u = vld1q_s8(x3 + k);
        c0 = vmmlaq_s32(c0, p, a); c1 = vmmlaq_s32(c1, p, b);
        c2 = vmmlaq_s32(c2, q, a); c3 = vmmlaq_s32(c3, q, b);
        c4 = vmmlaq_s32(c4, s, a); c5 = vmmlaq_s32(c5, s, b);
        c6 = vmmlaq_s32(c6, u, a); c7 = vmmlaq_s32(c7, u, b);
        a = vld1q_s8(w0 + k + 16); b = vld1q_s8(w1 + k + 16);
        p = vld1q_s8(x0 + k + 16); q = vld1q_s8(x1 + k + 16); s = vld1q_s8(x2 + k + 16); u = vld1q_s8(x3 + k + 16);
        d0 = vmmlaq_s32(d0, p, a); d1 = vmmlaq_s32(d1, p, b);
        d2 = vmmlaq_s32(d2, q, a); d3 = vmmlaq_s32(d3, q, b);
        d4 = vmmlaq_s32(d4, s, a); d5 = vmmlaq_s32(d5, s, b);
        d6 = vmmlaq_s32(d6, u, a); d7 = vmmlaq_s32(d7, u, b);
    }
    c0 = vaddq_s32(c0, d0); c1 = vaddq_s32(c1, d1); c2 = vaddq_s32(c2, d2); c3 = vaddq_s32(c3, d3);
    c4 = vaddq_s32(c4, d4); c5 = vaddq_s32(c5, d5); c6 = vaddq_s32(c6, d6); c7 = vaddq_s32(c7, d7);
#define OUT2(i, l, h) \
    vst1q_s32(r[i], vcombine_s32(vget_low_s32(l), vget_low_s32(h))); \
    vst1q_s32(r[i + 1], vcombine_s32(vget_high_s32(l), vget_high_s32(h)));
    OUT2(0, c0, c1) OUT2(2, c2, c3) OUT2(4, c4, c5) OUT2(6, c6, c7)
#undef OUT2
}
#endif

/* ============================== рабочие буферы ============================== */

typedef struct {
    int8_t *xq;
    float *xs;
    int32_t *xsum;
    int8_t *xp; /* активации, переложенные для i8mm */
    size_t cap, rows;
} qbuf_t;

static int qbuf_fit(qbuf_t *b, int T, int K) {
    size_t need = (size_t)T * K;
    if (need <= b->cap && b->xs && (size_t)T <= b->rows) return 0;
    free(b->xq); free(b->xs); free(b->xsum); free(b->xp);
    b->xq = malloc(need + 64);
    b->xp = malloc(need + 64);
    b->xs = malloc(sizeof(float) * (size_t)(need / 256 + T + 4));
    b->xsum = malloc(sizeof(int32_t) * (size_t)(need / 256 + T + 4));
    b->cap = need;
    b->rows = need / 256 + T + 4;
    return (b->xq && b->xs && b->xsum && b->xp) ? 0 : -1;
}

static void qbuf_free(qbuf_t *b) { free(b->xq); free(b->xs); free(b->xsum); free(b->xp); memset(b, 0, sizeof *b); }

/* ============================== линейный слой ============================== */

typedef struct {
    const float *x;
    int T, ldx;
    qbuf_t *q;
    const qlin *L;
    float *y;
    int ldy;
    int act; /* 1 — SiLU на входе (квантуется уже после неё) */
    int mm;  /* считать через i8mm */
} lin_ctx;

static inline float silu(float v) { return v / (1.0f + expf(-v)); }
static inline float sigm(float v) { return 1.0f / (1.0f + expf(-v)); }

static void quant_worker(int tid, int nt, void *vc) {
    lin_ctx *c = vc;
    int a, b, K = c->L->in;
    split(c->T, 1, tid, nt, &a, &b);
    float *tmp = c->act ? malloc(sizeof(float) * (size_t)K) : NULL;
    for (int t = a; t < b; t++) {
        const float *row = c->x + (size_t)t * c->ldx;
        if (tmp) {
            int k = 0;
#if defined(__aarch64__)
            for (; k + 4 <= K; k += 4) { float32x4_t v = vld1q_f32(row + k); vst1q_f32(tmp + k, vmulq_f32(v, vsigm(v))); }
#endif
            for (; k < K; k++) tmp[k] = silu(row[k]);
            row = tmp;
        }
        c->q->xs[t] = quant_row(row, c->q->xq + (size_t)t * K, K, &c->q->xsum[t]);
    }
    free(tmp);
}

#if defined(__aarch64__)
static void pack_worker(int tid, int nt, void *vc) {
    lin_ctx *c = vc;
    int K = c->L->in, a, b;
    split(c->T / 8 * 4, 1, tid, nt, &a, &b);
    for (int p = a; p < b; p++)
        pack2(c->q->xq + (size_t)2 * p * K, c->q->xq + ((size_t)2 * p + 1) * K, K, c->q->xp + (size_t)2 * p * K);
}
#endif

static void gemm_worker(int tid, int nt, void *vc) {
    lin_ctx *c = vc;
    const qlin *L = c->L;
    int K = L->in, O = L->out, T = c->T;
    int o0, o1;
    split(O, 4, tid, nt, &o0, &o1);
    const int8_t *X = c->q->xq;
    const float *xs = c->q->xs;
    const int32_t *xsum = c->q->xsum;
    int o = o0;
#if defined(__aarch64__)
    int8_t *wp = c->mm && T >= 8 ? malloc((size_t)4 * K) : NULL;
#endif
    for (; o + 4 <= o1; o += 4) {
        const int8_t *W = L->w + (size_t)o * K;
        float ws[4], wz[4], bb[4];
        for (int j = 0; j < 4; j++) {
            ws[j] = L->scale[o + j];
            wz[j] = L->zero[o + j];
            bb[j] = L->b ? L->b[o + j] : 0.0f;
        }
        int t = 0;
#if defined(__aarch64__)
        if (wp) {
            pack2(W, W + K, K, wp);
            pack2(W + 2 * (size_t)K, W + 3 * (size_t)K, K, wp + 2 * (size_t)K);
            float32x4_t vb = vld1q_f32(bb), vw = vld1q_f32(ws), vz = vld1q_f32(wz);
            for (; t + 8 <= T; t += 8) {
                int32_t r[8][4];
                m4x8(wp, c->q->xp + (size_t)t * K, K, r);
                for (int i = 0; i < 8; i++) {
                    float32x4_t v = vfmsq_n_f32(vcvtq_f32_s32(vld1q_s32(r[i])), vz, (float)xsum[t + i]);
                    vst1q_f32(c->y + (size_t)(t + i) * c->ldy + o, vfmaq_f32(vb, vmulq_n_f32(vw, xs[t + i]), v));
                }
            }
        }
#endif
        if ((K & 15) == 0)
            for (; t + 4 <= T; t += 4) {
                int32_t r[4][4];
                k4x4(W, (size_t)K, X + (size_t)t * K, (size_t)K, K, r);
                for (int i = 0; i < 4; i++) {
                    float *yt = c->y + (size_t)(t + i) * c->ldy + o;
                    float s = xs[t + i];
                    float z = (float)xsum[t + i];
                    for (int j = 0; j < 4; j++) yt[j] = bb[j] + s * ws[j] * ((float)r[i][j] - wz[j] * z);
                }
            }
        for (; t < T; t++) {
            const int8_t *xt = X + (size_t)t * K;
            float *yt = c->y + (size_t)t * c->ldy + o;
            float s = xs[t], z = (float)xsum[t];
            for (int j = 0; j < 4; j++)
                yt[j] = bb[j] + s * ws[j] * ((float)dot_i8(W + (size_t)j * K, xt, K) - wz[j] * z);
        }
    }
#if defined(__aarch64__)
    free(wp);
#endif
    for (; o < o1; o++) {
        const int8_t *W = L->w + (size_t)o * K;
        for (int t = 0; t < T; t++) {
            float v = (float)dot_i8(W, X + (size_t)t * K, K) - L->zero[o] * (float)xsum[t];
            c->y[(size_t)t * c->ldy + o] = (L->b ? L->b[o] : 0.0f) + xs[t] * L->scale[o] * v;
        }
    }
}

/* y[T][out] = L(x[T][in]); act — SiLU перед слоем. */
static int linear(gigaam *g, qbuf_t *q, const float *x, int ldx, int T, const qlin *L, float *y, int ldy, int act) {
    if (qbuf_fit(q, T, L->in)) return -1;
    lin_ctx c = { x, T, ldx, q, L, y, ldy, act, 0 };
    pool_run(&g->pool, quant_worker, &c);
#if defined(__aarch64__)
    c.mm = has_i8mm() && (L->in & 15) == 0;
    if (c.mm) pool_run(&g->pool, pack_worker, &c);
#endif
    pool_run(&g->pool, gemm_worker, &c);
    return 0;
}

/* float-матрица: y[T][O] = x[T][K] · W[O][K]^T (+b) либо, при tr, x · W (W [K][O]). */
typedef struct { const float *x; const float *w; const float *b; float *y; int T, K, O, tr; } fl_ctx;

static void flin_worker(int tid, int nt, void *vc) {
    fl_ctx *c = vc;
    int a, b;
    split(c->T, 1, tid, nt, &a, &b);
    for (int t = a; t < b; t++) {
        const float *xt = c->x + (size_t)t * c->K;
        float *yt = c->y + (size_t)t * c->O;
        if (!c->tr) {
            int o = 0;
#if defined(__aarch64__)
            for (; o + 4 <= c->O && (c->K & 7) == 0; o += 4) {
                const float *w0 = c->w + (size_t)o * c->K, *w1 = w0 + c->K, *w2 = w1 + c->K, *w3 = w2 + c->K;
                float32x4_t z = vdupq_n_f32(0), a0 = z, a1 = z, a2 = z, a3 = z, b0 = z, b1 = z, b2 = z, b3 = z;
                for (int k = 0; k < c->K; k += 8) {
                    float32x4_t p = vld1q_f32(xt + k), q = vld1q_f32(xt + k + 4);
                    a0 = vfmaq_f32(a0, vld1q_f32(w0 + k), p); b0 = vfmaq_f32(b0, vld1q_f32(w0 + k + 4), q);
                    a1 = vfmaq_f32(a1, vld1q_f32(w1 + k), p); b1 = vfmaq_f32(b1, vld1q_f32(w1 + k + 4), q);
                    a2 = vfmaq_f32(a2, vld1q_f32(w2 + k), p); b2 = vfmaq_f32(b2, vld1q_f32(w2 + k + 4), q);
                    a3 = vfmaq_f32(a3, vld1q_f32(w3 + k), p); b3 = vfmaq_f32(b3, vld1q_f32(w3 + k + 4), q);
                }
                float32x4_t s = vpaddq_f32(vpaddq_f32(vaddq_f32(a0, b0), vaddq_f32(a1, b1)), vpaddq_f32(vaddq_f32(a2, b2), vaddq_f32(a3, b3)));
                vst1q_f32(yt + o, c->b ? vaddq_f32(s, vld1q_f32(c->b + o)) : s);
            }
#endif
            for (; o < c->O; o++) {
                const float *w = c->w + (size_t)o * c->K;
                float s = c->b ? c->b[o] : 0.0f;
                int k = 0;
#if defined(__aarch64__)
                float32x4_t a0 = vdupq_n_f32(0), a1 = vdupq_n_f32(0);
                for (; k + 8 <= c->K; k += 8) {
                    a0 = vfmaq_f32(a0, vld1q_f32(w + k), vld1q_f32(xt + k));
                    a1 = vfmaq_f32(a1, vld1q_f32(w + k + 4), vld1q_f32(xt + k + 4));
                }
                s += vaddvq_f32(vaddq_f32(a0, a1));
#endif
                for (; k < c->K; k++) s += w[k] * xt[k];
                yt[o] = s;
            }
        } else {
            for (int o = 0; o < c->O; o++) yt[o] = c->b ? c->b[o] : 0.0f;
            int k = 0;
            for (; k + 8 <= c->K; k += 8) {
                const float *w = c->w + (size_t)k * c->O, *x = xt + k;
                int O = c->O;
                for (int o = 0; o < O; o++)
                    yt[o] += x[0] * w[o] + x[1] * w[O + o] + x[2] * w[2 * O + o] + x[3] * w[3 * O + o] +
                             x[4] * w[4 * O + o] + x[5] * w[5 * O + o] + x[6] * w[6 * O + o] + x[7] * w[7 * O + o];
            }
            for (; k < c->K; k++) {
                float v = xt[k];
                const float *w = c->w + (size_t)k * c->O;
                for (int o = 0; o < c->O; o++) yt[o] += v * w[o];
            }
        }
    }
}

static void flinear(gigaam *g, const float *x, int T, int K, const float *w, const float *b, int O, int tr, float *y) {
    fl_ctx c = { x, w, b, y, T, K, O, tr };
    if ((size_t)T * K * O < 200000) flin_worker(0, 1, &c);
    else pool_run(&g->pool, flin_worker, &c);
}

/* Скалярное произведение, n кратно 16. */
static inline float dotf(const float *a, const float *b, int n) {
#if defined(__aarch64__)
    float32x4_t z = vdupq_n_f32(0), s0 = z, s1 = z, s2 = z, s3 = z;
    for (int i = 0; i < n; i += 16) {
        s0 = vfmaq_f32(s0, vld1q_f32(a + i), vld1q_f32(b + i));
        s1 = vfmaq_f32(s1, vld1q_f32(a + i + 4), vld1q_f32(b + i + 4));
        s2 = vfmaq_f32(s2, vld1q_f32(a + i + 8), vld1q_f32(b + i + 8));
        s3 = vfmaq_f32(s3, vld1q_f32(a + i + 12), vld1q_f32(b + i + 12));
    }
    return vaddvq_f32(vaddq_f32(vaddq_f32(s0, s1), vaddq_f32(s2, s3)));
#else
    float s = 0;
    for (int i = 0; i < n; i++) s += a[i] * b[i];
    return s;
#endif
}

/* ============================== признаки ============================== */

#define NFFT 320
#define HOP 160
#define NBIN 161
#define NMEL 64

typedef struct { gigaam *g; const float *pcm; float *feat; int frames; } mel_ctx;

static void mel_worker(int tid, int nt, void *vc) {
    mel_ctx *c = vc;
    gigaam *g = c->g;
    int a, b;
    split(c->frames, 1, tid, nt, &a, &b);
    float frame[NFFT], power[NBIN];
    for (int f = a; f < b; f++) {
        const float *s = c->pcm + (size_t)f * HOP;
        for (int i = 0; i < NFFT; i++) frame[i] = s[i] * g->window[i];
        for (int k = 0; k < NBIN; k++) {
            const float *cs = g->dft_cos + (size_t)k * NFFT, *sn = g->dft_sin + (size_t)k * NFFT;
            float re = 0, im = 0;
#if defined(__aarch64__)
            float32x4_t z = vdupq_n_f32(0), r0 = z, r1 = z, r2 = z, r3 = z, i0 = z, i1 = z, i2 = z, i3 = z;
            for (int i = 0; i < NFFT; i += 16) {
                float32x4_t a0 = vld1q_f32(frame + i), a1 = vld1q_f32(frame + i + 4), a2 = vld1q_f32(frame + i + 8), a3 = vld1q_f32(frame + i + 12);
                r0 = vfmaq_f32(r0, a0, vld1q_f32(cs + i)); r1 = vfmaq_f32(r1, a1, vld1q_f32(cs + i + 4));
                r2 = vfmaq_f32(r2, a2, vld1q_f32(cs + i + 8)); r3 = vfmaq_f32(r3, a3, vld1q_f32(cs + i + 12));
                i0 = vfmaq_f32(i0, a0, vld1q_f32(sn + i)); i1 = vfmaq_f32(i1, a1, vld1q_f32(sn + i + 4));
                i2 = vfmaq_f32(i2, a2, vld1q_f32(sn + i + 8)); i3 = vfmaq_f32(i3, a3, vld1q_f32(sn + i + 12));
            }
            re = vaddvq_f32(vaddq_f32(vaddq_f32(r0, r1), vaddq_f32(r2, r3)));
            im = vaddvq_f32(vaddq_f32(vaddq_f32(i0, i1), vaddq_f32(i2, i3)));
#else
            for (int i = 0; i < NFFT; i++) { re += frame[i] * cs[i]; im += frame[i] * sn[i]; }
#endif
            power[k] = re * re + im * im;
        }
        float *out = c->feat + (size_t)f * NMEL;
        for (int m = 0; m < NMEL; m++) {
            const float *fb = g->fbanks + (size_t)m * NBIN;
            float v = 0;
            for (int k = 0; k < NBIN; k++) v += fb[k] * power[k];
            if (v < 1e-9f) v = 1e-9f;
            if (v > 1e9f) v = 1e9f;
            out[m] = logf(v);
        }
    }
}

/* ============================== фронтенд ============================== */

/* Двумерные карты хранятся как [канал][время][частота]. */
typedef struct {
    const float *in;
    int Ci, Ti, Fi;
    float *out;
    int Co, To, Fo;
    const float *w, *b; /* [Co][Ci*9] */
    int st, pt;         /* шаг по времени и частоте (одинаковый), паддинг сверху по времени */
    int pf;             /* паддинг по частоте с каждой стороны */
    int act;
} conv_ctx;

static void conv_worker(int tid, int nt, void *vc) {
    conv_ctx *c = vc;
    int a, b;
    split(c->Co * c->To, 1, tid, nt, &a, &b);
    for (int idx = a; idx < b; idx++) {
        int co = idx / c->To, t = idx % c->To;
        const float *w = c->w + (size_t)co * c->Ci * 9;
        float *o = c->out + ((size_t)co * c->To + t) * c->Fo;
        for (int f = 0; f < c->Fo; f++) o[f] = c->b[co];
        for (int ci = 0; ci < c->Ci; ci++)
            for (int i = 0; i < 3; i++) {
                int ti = t * c->st + i - c->pt;
                if (ti < 0 || ti >= c->Ti) continue;
                const float *row = c->in + ((size_t)ci * c->Ti + ti) * c->Fi;
                for (int j = 0; j < 3; j++) {
                    float wv = w[ci * 9 + i * 3 + j];
                    int d = j - c->pf, f0 = d < 0 ? 1 : 0, f1 = (c->Fi - 1 - d) / c->st + 1;
                    if (f1 > c->Fo) f1 = c->Fo;
                    const float *restrict in = row;
                    float *restrict to = o;
                    if (c->st == 1) for (int f = f0; f < f1; f++) to[f] += wv * in[f + d];
                    else for (int f = f0; f < f1; f++) to[f] += wv * in[2 * f + d];
                }
            }
        if (c->act)
{
            int f = 0;
#if defined(__aarch64__)
            for (; f + 4 <= c->Fo; f += 4) { float32x4_t v = vld1q_f32(o + f); vst1q_f32(o + f, vmulq_f32(v, vsigm(v))); }
#endif
            for (; f < c->Fo; f++) o[f] = silu(o[f]);
        }
    }
}

/* ConvNeXt: depthwise 3x3 (причинный: 2 сверху по времени, 1 по частоте),
 * затем поточечно 64 -> 192 -> 64 с SiLU и остаток. */
typedef struct { gigaam *g; float *x; float *tmp; int C, T, F; } cnx_ctx;

static void cnx_dw_worker(int tid, int nt, void *vc) {
    cnx_ctx *c = vc;
    gigaam *g = c->g;
    int a, b;
    split(c->C * c->T, 1, tid, nt, &a, &b);
    for (int idx = a; idx < b; idx++) {
        int ch = idx / c->T, t = idx % c->T;
        const float *w = g->dw + ch * 9;
        float *o = c->tmp + ((size_t)ch * c->T + t) * c->F;
        for (int f = 0; f < c->F; f++) {
            float s = g->dw_b[ch];
            for (int i = 0; i < 3; i++) {
                int ti = t + i - 2;
                if (ti < 0) continue;
                const float *row = c->x + ((size_t)ch * c->T + ti) * c->F;
                for (int j = 0; j < 3; j++) {
                    int fi = f + j - 1;
                    if (fi >= 0 && fi < c->F) s += w[i * 3 + j] * row[fi];
                }
            }
            o[f] = s;
        }
    }
}

static void cnx_pw_worker(int tid, int nt, void *vc) {
    cnx_ctx *c = vc;
    gigaam *g = c->g;
    int P = c->T * c->F, a, b;
    split(P, 1, tid, nt, &a, &b);
    float in[64], mid[192];
    for (int p = a; p < b; p++) {
        for (int ch = 0; ch < 64; ch++) in[ch] = c->tmp[(size_t)ch * P + p];
        for (int m = 0; m < 192; m++) {
            float s = g->pw1_b[m];
            const float *w = g->pw1 + m * 64;
            s += dotf(w, in, 64);
            mid[m] = s;
        }
#if defined(__aarch64__)
        for (int m = 0; m < 192; m += 4) { float32x4_t v = vld1q_f32(mid + m); vst1q_f32(mid + m, vmulq_f32(v, vsigm(v))); }
#else
        for (int m = 0; m < 192; m++) mid[m] = silu(mid[m]);
#endif
        for (int ch = 0; ch < 64; ch++) {
            float s = g->pw2_b[ch];
            const float *w = g->pw2 + ch * 192;
            s += dotf(w, mid, 192);
            c->x[(size_t)ch * P + p] += s;
        }
    }
}

/* ============================== энкодер ============================== */

typedef struct {
    gigaam *g;
    int T, Tv; /* кадров всего и действительных */
    int heads;
    const float *qk; /* [T][2*heads*32] */
    const float *vg; /* [T][3*heads*32] */
    float *out;      /* [T][heads*32] */
} attn_ctx;

#if defined(__aarch64__)
/* По голове за раз: ключи и значения головы переложены подряд, запросы идут по четыре. */
static void attn_worker(int tid, int nt, void *vc) {
    attn_ctx *c = vc;
    int H = c->heads, T = c->T, Tv = c->Tv, D = H * QD, a, b;
    split(H * T, 4, tid, nt, &a, &b);
    int P = (Tv + 7) / 8 * 8;
    float *kp = malloc(sizeof(float) * (size_t)P * QD), *vp = malloc(sizeof(float) * (size_t)Tv * QD);
    float *sc = malloc(sizeof(float) * (size_t)P * 4);
    if (!kp || !vp || !sc) { free(kp); free(vp); free(sc); return; }
    int packed = -1;
    for (int idx = a; idx < b;) {
        int h = idx / T, t = idx % T, m = 4;
        if (m > b - idx) m = b - idx;
        if (m > T - t) m = T - t;
        if (packed != h) {
            packed = h;
            for (int j = 0; j < P; j++) /* [j / 8][QD][8] */
                for (int d = 0; d < QD; d++)
                    kp[(size_t)(j / 8) * 8 * QD + d * 8 + j % 8] = j < Tv ? c->qk[(size_t)j * 2 * D + D + h * QD + d] : 0.0f;
            for (int j = 0; j < Tv; j++) memcpy(vp + (size_t)j * QD, c->vg + (size_t)j * 3 * D + h * QD, QD * sizeof(float));
        }
        const float *q[4];
        for (int i = 0; i < 4; i++) q[i] = c->qk + (size_t)(t + (i < m ? i : 0)) * 2 * D + h * QD;
        for (int j = 0; j < P; j += 8) {
            const float *k = kp + (size_t)j * QD;
            float32x4_t z = vdupq_n_f32(0), s0 = z, s1 = z, s2 = z, s3 = z, u0 = z, u1 = z, u2 = z, u3 = z;
            for (int d = 0; d < QD; d++, k += 8) {
                float32x4_t x = vld1q_f32(k), y = vld1q_f32(k + 4);
                s0 = vfmaq_n_f32(s0, x, q[0][d]); u0 = vfmaq_n_f32(u0, y, q[0][d]);
                s1 = vfmaq_n_f32(s1, x, q[1][d]); u1 = vfmaq_n_f32(u1, y, q[1][d]);
                s2 = vfmaq_n_f32(s2, x, q[2][d]); u2 = vfmaq_n_f32(u2, y, q[2][d]);
                s3 = vfmaq_n_f32(s3, x, q[3][d]); u3 = vfmaq_n_f32(u3, y, q[3][d]);
            }
            vst1q_f32(sc + j, s0); vst1q_f32(sc + j + 4, u0);
            vst1q_f32(sc + P + j, s1); vst1q_f32(sc + P + j + 4, u1);
            vst1q_f32(sc + 2 * P + j, s2); vst1q_f32(sc + 2 * P + j + 4, u2);
            vst1q_f32(sc + 3 * P + j, s3); vst1q_f32(sc + 3 * P + j + 4, u3);
        }
        float inv[4];
        for (int i = 0; i < 4; i++) {
            float *s = sc + (size_t)i * P;
            for (int j = Tv; j < P; j++) s[j] = -1e30f;
            float32x4_t mx = vdupq_n_f32(-INFINITY), sum = vdupq_n_f32(0);
            for (int j = 0; j < P; j += 4) mx = vmaxq_f32(mx, vld1q_f32(s + j));
            mx = vdupq_n_f32(vmaxvq_f32(mx));
            for (int j = 0; j < P; j += 4) {
                float32x4_t e = vexp(vsubq_f32(vld1q_f32(s + j), mx));
                vst1q_f32(s + j, e);
                sum = vaddq_f32(sum, e);
            }
            inv[i] = 1.0f / vaddvq_f32(sum);
        }
        float acc[4][QD];
        const float *p0 = sc, *p1 = sc + P, *p2 = sc + 2 * (size_t)P, *p3 = sc + 3 * (size_t)P;
        for (int d = 0; d < QD; d += 8) {
            const float *v = vp + d;
            float32x4_t z = vdupq_n_f32(0), s0 = z, s1 = z, s2 = z, s3 = z, u0 = z, u1 = z, u2 = z, u3 = z;
            for (int j = 0; j < Tv; j++, v += QD) {
                float32x4_t x = vld1q_f32(v), y = vld1q_f32(v + 4);
                s0 = vfmaq_n_f32(s0, x, p0[j]); u0 = vfmaq_n_f32(u0, y, p0[j]);
                s1 = vfmaq_n_f32(s1, x, p1[j]); u1 = vfmaq_n_f32(u1, y, p1[j]);
                s2 = vfmaq_n_f32(s2, x, p2[j]); u2 = vfmaq_n_f32(u2, y, p2[j]);
                s3 = vfmaq_n_f32(s3, x, p3[j]); u3 = vfmaq_n_f32(u3, y, p3[j]);
            }
            vst1q_f32(acc[0] + d, s0); vst1q_f32(acc[0] + d + 4, u0);
            vst1q_f32(acc[1] + d, s1); vst1q_f32(acc[1] + d + 4, u1);
            vst1q_f32(acc[2] + d, s2); vst1q_f32(acc[2] + d + 4, u2);
            vst1q_f32(acc[3] + d, s3); vst1q_f32(acc[3] + d + 4, u3);
        }
        for (int i = 0; i < m; i++) {
            const float *go = c->vg + (size_t)(t + i) * 3 * D + 2 * D + h * QD;
            float *o = c->out + (size_t)(t + i) * D + h * QD;
            for (int d = 0; d < QD; d += 4)
                vst1q_f32(o + d, vmulq_f32(vmulq_n_f32(vld1q_f32(acc[i] + d), inv[i]), vsigm(vld1q_f32(go + d))));
        }
        idx += m;
    }
    free(kp); free(vp); free(sc);
}
#else
static void attn_worker(int tid, int nt, void *vc) {
    attn_ctx *c = vc;
    int H = c->heads, T = c->T, D = H * QD;
    int a, b;
    split(H * T, 1, tid, nt, &a, &b);
    float *sc = malloc(sizeof(float) * (size_t)T);
    if (!sc) return;
    for (int idx = a; idx < b; idx++) {
        int h = idx / T, t = idx % T;
        const float *q = c->qk + (size_t)t * 2 * D + h * QD;
        float mx = -INFINITY;
        for (int j = 0; j < c->Tv; j++) {
            const float *k = c->qk + (size_t)j * 2 * D + D + h * QD;
            float s = 0;
#if defined(__aarch64__)
            float32x4_t acc = vmulq_f32(vld1q_f32(q), vld1q_f32(k));
            for (int d = 4; d < QD; d += 4) acc = vfmaq_f32(acc, vld1q_f32(q + d), vld1q_f32(k + d));
            s = vaddvq_f32(acc);
#else
            for (int d = 0; d < QD; d++) s += q[d] * k[d];
#endif
            sc[j] = s;
            if (s > mx) mx = s;
        }
        float sum = 0;
        for (int j = 0; j < c->Tv; j++) { sc[j] = expf(sc[j] - mx); sum += sc[j]; }
        float inv = 1.0f / sum;
        float acc[QD];
        memset(acc, 0, sizeof acc);
        for (int j = 0; j < c->Tv; j++) {
            const float *v = c->vg + (size_t)j * 3 * D + h * QD; /* v уже умножен на гейт */
            float p = sc[j] * inv;
            for (int d = 0; d < QD; d++) acc[d] += p * v[d];
        }
        /* выходной гейт */
        const float *go = c->vg + (size_t)t * 3 * D + 2 * D + h * QD;
        float *o = c->out + (size_t)t * D + h * QD;
        for (int d = 0; d < QD; d++) o[d] = acc[d] * sigm(go[d]);
    }
    free(sc);
}
#endif

/* Подготовка q и k (RoPE и масштаб) и v (гейт) — по кадрам. */
typedef struct { float *qk, *vg; int T, heads; } prep_ctx;

static void prep_worker(int tid, int nt, void *vc) {
    prep_ctx *c = vc;
    int H = c->heads, D = H * QD, a, b;
    split(c->T, 1, tid, nt, &a, &b);
    const float scale = 0.42044820762685725f; /* 32^-0.25 на q и на k */
    float inv_freq[QD / 2];
    for (int i = 0; i < QD / 2; i++) inv_freq[i] = 1.0f / powf(10000.0f, (float)(2 * i) / (float)QD);
    for (int t = a; t < b; t++) {
        float cs[QD / 2], sn[QD / 2];
        for (int i = 0; i < QD / 2; i++) {
            float fr = (float)t * inv_freq[i];
            cs[i] = cosf(fr);
            sn[i] = sinf(fr);
        }
        float *row = c->qk + (size_t)t * 2 * D;
        for (int h = 0; h < 2 * H; h++) {
            float *z = row + h * QD;
            for (int i = 0; i < QD / 2; i++) {
                float x0 = z[2 * i], x1 = z[2 * i + 1];
                z[2 * i] = (x0 * cs[i] - x1 * sn[i]) * scale;
                z[2 * i + 1] = (x0 * sn[i] + x1 * cs[i]) * scale;
            }
        }
        float *v = c->vg + (size_t)t * 3 * D;
#if defined(__aarch64__)
        for (int d = 0; d < D; d += 4) vst1q_f32(v + d, vmulq_f32(vld1q_f32(v + d), vsigm(vld1q_f32(v + D + d))));
#else
        for (int d = 0; d < D; d++) v[d] *= sigm(v[D + d]);
#endif
    }
}

/* RMSNorm по строкам: y = x / sqrt(mean(x^2) + eps) * w. */
static void rmsnorm(const float *x, float *y, int T, int D, const float *w, float eps) {
    for (int t = 0; t < T; t++) {
        const float *xr = x + (size_t)t * D;
        float *yr = y + (size_t)t * D;
        double ss = 0;
        for (int d = 0; d < D; d++) ss += (double)xr[d] * xr[d];
        float r = 1.0f / sqrtf((float)(ss / D) + eps);
        for (int d = 0; d < D; d++) yr[d] = xr[d] * r * (w ? w[d] : 1.0f);
    }
}

typedef struct {
    float *x0, *x, *n, *h, *qk, *vg, *a;
    qbuf_t q;
} work_t;

static int layer_forward(gigaam *g, const zstack_t *S, const layer_t *L, int T, int Tv, work_t *w) {
    int D = S->dim, H = S->heads, DH = H * QD, FF = L->ff1_in.out;
    size_t TD = (size_t)T * D;
    memcpy(w->x0, w->x, TD * sizeof(float));
    /* x = x0 + FF1(x0) */
    if (linear(g, &w->q, w->x0, D, T, &L->ff1_in, w->h, FF, 0)) return -1;
    if (linear(g, &w->q, w->h, FF, T, &L->ff1_out, w->n, D, 1)) return -1;
    for (size_t i = 0; i < TD; i++) w->x[i] = w->x0[i] + w->n[i];
    /* внимание: q,k из in_norm(x0), v и гейты из x */
    rmsnorm(w->x0, w->n, T, D, L->in_norm, 1e-6f);
    if (linear(g, &w->q, w->n, D, T, &L->qk, w->qk, 2 * DH, 0)) return -1;
    if (linear(g, &w->q, w->x, D, T, &L->vg, w->vg, 3 * DH, 0)) return -1;
    prep_ctx pc = { w->qk, w->vg, T, H };
    pool_run(&g->pool, prep_worker, &pc);
    attn_ctx ac = { g, T, Tv, H, w->qk, w->vg, w->a };
    pool_run(&g->pool, attn_worker, &ac);
    if (linear(g, &w->q, w->a, DH, T, &L->o, w->n, D, 0)) return -1;
    for (size_t i = 0; i < TD; i++) w->x[i] += w->n[i];
    /* свёрточный модуль */
    if (L->conv) {
        if (linear(g, &w->q, w->x, D, T, &L->cv_in, w->h, 2 * D, 0)) return -1;
        /* значение — первые D, гейт — вторые D; недействительные кадры обнуляются */
        float *val = w->qk; /* свободен: [T][D] */
        for (int t = 0; t < T; t++)
            for (int d = 0; d < D; d++) val[(size_t)t * D + d] = t < Tv ? w->h[(size_t)t * 2 * D + d] : 0.0f;
        float *mean = w->a; /* [D] */
        for (int d = 0; d < D; d++) {
            double s = 0;
            for (int t = 0; t < Tv; t++) s += val[(size_t)t * D + d];
            mean[d] = (float)(s / (Tv > 0 ? Tv : 1)) * L->cv_mean[d];
        }
        float *y = w->vg; /* [T][D] */
        int K = 5, P = 2;
        for (int t = 0; t < T; t++)
            for (int d = 0; d < D; d++) {
                float s = L->cv_dw_b[d];
                for (int k = 0; k < K; k++) {
                    int ti = t + k - P;
                    if (ti >= 0 && ti < T) s += L->cv_dw[d * K + k] * val[(size_t)ti * D + d];
                }
                float gate = w->h[(size_t)t * 2 * D + D + d];
                y[(size_t)t * D + d] = (s + mean[d]) * sigm(gate);
            }
        if (linear(g, &w->q, y, D, T, &L->cv_out, w->n, D, 1)) return -1;
        for (size_t i = 0; i < TD; i++) w->x[i] += w->n[i];
    }
    if (L->ff2_in.w) {
        if (linear(g, &w->q, w->x, D, T, &L->ff2_in, w->h, FF, 0)) return -1;
        if (linear(g, &w->q, w->h, FF, T, &L->ff2_out, w->n, D, 1)) return -1;
        for (size_t i = 0; i < TD; i++) w->x[i] += w->n[i];
    }
    /* norm(x0 + 0.25 (x - x0)) */
    for (size_t i = 0; i < TD; i++) w->x[i] = w->x0[i] + 0.25f * (w->x[i] - w->x0[i]);
    rmsnorm(w->x, w->x, T, D, L->norm, 1e-6f);
    return 0;
}

/* Энкодер целиком: feat [Tm][64] -> enc [L][768]. Возвращает L или −1. */
static int encode(gigaam *g, const float *feat, int Tm, float **enc_out) {
    int rc = -1;
    /* фронтенд */
    int T1 = Tm, F1 = 64;
    int T2 = (T1 + 1) / 2, F2 = (F1 - 3) / 2 + 1;
    int T3 = (T2 + 1) / 2, F3 = (F2 - 3) / 2 + 1;
    float *in = malloc(sizeof(float) * (size_t)T1 * 64);
    float *c1 = malloc(sizeof(float) * (size_t)16 * T1 * F1);
    float *c2 = malloc(sizeof(float) * (size_t)32 * T2 * F2);
    float *c3 = malloc(sizeof(float) * (size_t)64 * T3 * F3);
    float *tmp = malloc(sizeof(float) * (size_t)64 * T3 * F3);
    int L = T3, Tp = L + (L & 1);
    int maxd = 0, maxff = 0, maxqk = 0, maxvg = 0;
    for (int s = 0; s < g->nstack; s++) {
        const zstack_t *S = &g->st[s];
        int w = S->ds * S->dim > S->in_dim ? S->ds * S->dim : S->in_dim;
        if (S->dim > maxd) maxd = S->dim;
        if (w > maxd) maxd = w;
        if (S->layers[0].ff1_in.out > maxff) maxff = S->layers[0].ff1_in.out;
        if (2 * S->heads * QD > maxqk) maxqk = 2 * S->heads * QD;
        if (3 * S->heads * QD > maxvg) maxvg = 3 * S->heads * QD;
    }
    if (maxff < 2 * maxd) maxff = 2 * maxd;
    if (maxqk < maxd) maxqk = maxd;
    if (maxvg < maxd) maxvg = maxd;
    size_t big = (size_t)Tp * (maxd > 960 ? maxd : 960);
    work_t w;
    memset(&w, 0, sizeof w);
    float *xs = malloc(sizeof(float) * big);     /* поток энкодера, [Tp][768] */
    float *res = malloc(sizeof(float) * big);    /* остаток стека */
    float *byp = malloc(sizeof(float) * big);    /* обход стека */
    w.x0 = malloc(sizeof(float) * big);
    w.x = malloc(sizeof(float) * big);
    w.n = malloc(sizeof(float) * big);
    w.h = malloc(sizeof(float) * (size_t)Tp * maxff);
    w.qk = malloc(sizeof(float) * (size_t)Tp * maxqk);
    w.vg = malloc(sizeof(float) * (size_t)Tp * maxvg);
    w.a = malloc(sizeof(float) * big);
    float *enc = malloc(sizeof(float) * (size_t)L * 768);
    if (!in || !c1 || !c2 || !c3 || !tmp || !xs || !res || !byp || !w.x0 || !w.x || !w.n || !w.h || !w.qk ||
        !w.vg || !w.a || !enc) {
        fail(g, "не хватило памяти", NULL);
        goto done;
    }
    memcpy(in, feat, sizeof(float) * (size_t)T1 * 64);

    /* conv1: 1 -> 16, причинный паддинг (2 сверху по времени, 1 по частоте), шаг 1 */
    conv_ctx k1 = { in, 1, T1, F1, c1, 16, T1, F1, g->conv1_w, g->conv1_b, 1, 2, 1, 1 };
    pool_run(&g->pool, conv_worker, &k1);
    /* conv2: 16 -> 32, шаг 2, паддинг 1 по времени с обеих сторон */
    conv_ctx k2 = { c1, 16, T1, F1, c2, 32, T2, F2, g->conv2_w, g->conv2_b, 2, 1, 0, 1 };
    pool_run(&g->pool, conv_worker, &k2);
    conv_ctx k3 = { c2, 32, T2, F2, c3, 64, T3, F3, g->conv3, g->conv3_b, 2, 1, 0, 1 };
    pool_run(&g->pool, conv_worker, &k3);
    cnx_ctx cx = { g, c3, tmp, 64, T3, F3 };
    pool_run(&g->pool, cnx_dw_worker, &cx);
    pool_run(&g->pool, cnx_pw_worker, &cx);
    /* выход фронтенда: строка кадра — [канал * 15 + частота] */
    float *flat = tmp;
    for (int t = 0; t < T3; t++)
        for (int ch = 0; ch < 64; ch++)
            memcpy(flat + (size_t)t * 960 + ch * F3, c3 + ((size_t)ch * T3 + t) * F3, sizeof(float) * F3);
    memset(xs, 0, sizeof(float) * (size_t)Tp * 768);
    if (linear(g, &w.q, flat, 960, T3, &g->fe_out, xs, 768, 0)) goto done;

    /* стеки */
    for (int s = 0; s < g->nstack; s++) {
        const zstack_t *S = &g->st[s];
        int T = Tp / S->ds, Tv = (L + S->ds - 1) / S->ds, Din = S->in_dim, D = S->dim;
        if (S->ds > 1)
            for (size_t i = (size_t)L * 768; i < (size_t)Tp * 768; i++) xs[i] = 0.0f;
        /* xs как [T][Din] — те же байты */
        memcpy(res, xs, sizeof(float) * (size_t)T * Din);
        flinear(g, xs, T, Din, S->proj, NULL, D, 0, w.x);
        for (size_t i = 0; i < (size_t)T * D; i++) {
            byp[i] = S->rs[0] * w.x[i];
            w.x[i] *= S->in_scale;
        }
        for (int l = 0; l < S->nl; l++) {
            if (layer_forward(g, S, &S->layers[l], T, Tv, &w)) goto done;
            float r = S->rs[l + 1];
            for (size_t i = 0; i < (size_t)T * D; i++) byp[i] += r * w.x[i];
        }
        flinear(g, byp, T, D, S->proj, NULL, Din, 1, xs);
        for (size_t i = 0; i < (size_t)T * Din; i++) xs[i] += res[i];
    }
    /* out_norm без eps */
    for (int t = 0; t < L; t++) {
        const float *xr = xs + (size_t)t * 768;
        double ss = 0;
        for (int d = 0; d < 768; d++) ss += (double)xr[d] * xr[d];
        float k = g->out_scale / sqrtf((float)(ss / 768));
        for (int d = 0; d < 768; d++) enc[(size_t)t * 768 + d] = xr[d] * k;
    }
    *enc_out = enc;
    enc = NULL;
    rc = L;
done:
    free(in); free(c1); free(c2); free(c3); free(tmp); free(xs); free(res); free(byp);
    free(w.x0); free(w.x); free(w.n); free(w.h); free(w.qk); free(w.vg); free(w.a);
    qbuf_free(&w.q);
    free(enc);
    return rc;
}

static int features(gigaam *g, const float *pcm, size_t n, float **feat) {
    if (n < NFFT) return fail(g, "запись короче окна анализа", NULL);
    int frames = (int)((n - NFFT) / HOP) + 1;
    float *f = malloc(sizeof(float) * (size_t)frames * NMEL);
    if (!f) return fail(g, "не хватило памяти", NULL);
    mel_ctx c = { g, pcm, f, frames };
    pool_run(&g->pool, mel_worker, &c);
    *feat = f;
    return frames;
}

/* ============================== предиктор и joint ============================== */

#define HID 320

static void lstm_step(const gigaam *g, int token, float *h, float *c) {
    const float *x = g->embed + (size_t)token * HID;
    float gates[4 * HID];
    for (int r = 0; r < 4 * HID; r++) {
        const float *wr = g->lstm_w + (size_t)r * HID, *rr = g->lstm_r + (size_t)r * HID;
        float s = g->lstm_b[r];
        int k = 0;
#if defined(__aarch64__)
        float32x4_t a0 = vdupq_n_f32(0), a1 = vdupq_n_f32(0);
        for (; k + 4 <= HID; k += 4) {
            a0 = vfmaq_f32(a0, vld1q_f32(wr + k), vld1q_f32(x + k));
            a1 = vfmaq_f32(a1, vld1q_f32(rr + k), vld1q_f32(h + k));
        }
        s += vaddvq_f32(vaddq_f32(a0, a1));
#endif
        for (; k < HID; k++) s += wr[k] * x[k] + rr[k] * h[k];
        gates[r] = s;
    }
    /* порядок ONNX: i, o, f, c */
    for (int j = 0; j < HID; j++) {
        float i = sigm(gates[j]), o = sigm(gates[HID + j]), f = sigm(gates[2 * HID + j]);
        float cc = tanhf(gates[3 * HID + j]);
        c[j] = f * c[j] + i * cc;
        h[j] = o * tanhf(c[j]);
    }
}

/* Одна строка через квантованный слой без пула. */
static void linear1(const qlin *L, const float *x, int8_t *xq, float *y, int relu_in, float *tmp) {
    const float *src = x;
    if (relu_in) {
        for (int k = 0; k < L->in; k++) tmp[k] = x[k] > 0 ? x[k] : 0;
        src = tmp;
    }
    int32_t sum;
    float s = quant_row(src, xq, L->in, &sum);
    for (int o = 0; o < L->out; o++) {
        float v = (float)dot_i8(L->w + (size_t)o * L->in, xq, L->in) - L->zero[o] * (float)sum;
        y[o] = L->b[o] + s * L->scale[o] * v;
    }
}

static int decode(gigaam *g, const float *enc, int L, int max_tokens, int *ids, int cap) {
    int blank = g->vocab - 1;
    float *E = malloc(sizeof(float) * (size_t)L * HID);
    qbuf_t q;
    memset(&q, 0, sizeof q);
    if (!E) return fail(g, "не хватило памяти", NULL);
    if (linear(g, &q, enc, 768, L, &g->j_enc, E, HID, 0)) { free(E); qbuf_free(&q); return -1; }
    qbuf_free(&q);
    float h[HID] = {0}, c[HID] = {0}, P[HID], z[HID], tmp[HID];
    int8_t xq[1056];
    float *logits = malloc(sizeof(float) * (size_t)g->vocab);
    if (!logits) { free(E); return fail(g, "не хватило памяти", NULL); }
    int count = 0, prev = blank, refresh = 1;
    for (int t = 0; t < L; t++) {
        for (int step = 0; step < max_tokens; step++) {
            if (refresh) {
                lstm_step(g, prev, h, c);
                linear1(&g->j_pred, h, xq, P, 0, tmp);
            }
            const float *e = E + (size_t)t * HID;
            for (int j = 0; j < HID; j++) z[j] = e[j] + P[j];
            linear1(&g->j_out, z, xq, logits, 1, tmp);
            int best = 0;
            for (int v = 1; v < g->vocab; v++)
                if (logits[v] > logits[best]) best = v;
            refresh = best != blank;
            if (best == blank) break;
            if (count < cap) ids[count] = best;
            count++;
            prev = best;
        }
    }
    free(logits);
    free(E);
    return count < cap ? count : cap;
}

int gigaam_vocab_size(const gigaam *g) { return g->vocab; }

int gigaam_project(gigaam *g, const float *enc, int frames, float *out) {
    qbuf_t q;
    memset(&q, 0, sizeof q);
    int rc = linear(g, &q, enc, 768, frames, &g->j_enc, out, HID, 0) ? -1 : 0;
    qbuf_free(&q);
    return rc;
}

void gigaam_predict(const gigaam *g, int token, float *h, float *c, float *pred) {
    float tmp[HID];
    int8_t xq[1056];
    lstm_step(g, token, h, c);
    linear1(&g->j_pred, h, xq, pred, 0, tmp);
}

void gigaam_joint(const gigaam *g, const float *frame, const float *pred, float *logits) {
    float z[HID], tmp[HID];
    int8_t xq[1056];
    for (int j = 0; j < HID; j++) z[j] = frame[j] + pred[j];
    linear1(&g->j_out, z, xq, logits, 1, tmp);
}

/* ============================== открытие ============================== */

gigaam *gigaam_open(const char *path, int threads, char *err, size_t err_len) {
    int fd = open(path, O_RDONLY);
    gigaam *g = gigaam_open_fd(fd, path, threads, err, err_len);
    if (fd >= 0) close(fd);
    return g;
}

/* Файл может принадлежать другой программе, которая передала только дескриптор. Он остаётся у вызвавшего. */
gigaam *gigaam_open_fd(int fd, const char *path, int threads, char *err, size_t err_len) {
    gigaam *g = calloc(1, sizeof *g);
    if (!g) return NULL;
    struct stat stt;
    if (fd < 0 || fstat(fd, &stt) || stt.st_size < 16) {
        fail(g, "не открыть файл весов", path);
        if (err && err_len) snprintf(err, err_len, "%s", g->err);
        free(g);
        return NULL;
    }
    void *m = mmap(NULL, (size_t)stt.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    if (m == MAP_FAILED) {
        fail(g, "mmap не удался", path);
        if (err && err_len) snprintf(err, err_len, "%s", g->err);
        free(g);
        return NULL;
    }
    g->map = m;
    g->size = (size_t)stt.st_size;
    const uint8_t *b = m;
    uint32_t ver, n;
    memcpy(&ver, b + 4, 4);
    memcpy(&n, b + 8, 4);
    if (memcmp(b, "GAMC", 4) || ver != 1 || 16 + (size_t)n * sizeof(entry_t) > g->size) {
        fail(g, "не файл весов GigaAM", path);
        goto bad;
    }
    g->count = n;
    g->entries = (const entry_t *)(b + 16);
    for (uint32_t i = 0; i < n; i++)
        if (g->entries[i].offset + g->entries[i].nbytes > g->size) { fail(g, "файл весов обрезан", path); goto bad; }

    /* признаки */
    if (!(g->window = get_f32(g, "mel.window", NFFT)) || !(g->fbanks = get_f32(g, "mel.fbanks", NMEL * NBIN)))
        goto bad;
    g->dft_cos = malloc(sizeof(float) * NBIN * NFFT);
    g->dft_sin = malloc(sizeof(float) * NBIN * NFFT);
    if (!g->dft_cos || !g->dft_sin) { fail(g, "не хватило памяти", NULL); goto bad; }
    /* У ДПФ всего NFFT разных фаз. */
    float cs[NFFT], sn[NFFT];
    for (int j = 0; j < NFFT; j++) {
        double a = 2.0 * M_PI * j / NFFT;
        cs[j] = (float)cos(a);
        sn[j] = (float)-sin(a);
    }
    for (int k = 0; k < NBIN; k++)
        for (int i = 0; i < NFFT; i++) {
            int phase = k * i % NFFT;
            g->dft_cos[k * NFFT + i] = cs[phase];
            g->dft_sin[k * NFFT + i] = sn[phase];
        }

    /* фронтенд */
    if (get_q(g, "fe.conv1", &g->conv1, 16, 9) || get_q(g, "fe.conv2", &g->conv2, 32, 144) ||
        get_q(g, "fe.out", &g->fe_out, 768, 960))
        goto bad;
    g->conv1_b = g->conv1.b;
    g->conv2_b = g->conv2.b;
    g->conv1_w = malloc(sizeof(float) * 16 * 9);
    g->conv2_w = malloc(sizeof(float) * 32 * 144);
    if (!g->conv1_w || !g->conv2_w) { fail(g, "не хватило памяти", NULL); goto bad; }
    for (int o = 0; o < 16; o++)
        for (int k = 0; k < 9; k++)
            g->conv1_w[o * 9 + k] = g->conv1.scale[o] * ((float)g->conv1.w[o * 9 + k] - g->conv1.zero[o]);
    for (int o = 0; o < 32; o++)
        for (int k = 0; k < 144; k++)
            g->conv2_w[o * 144 + k] = g->conv2.scale[o] * ((float)g->conv2.w[o * 144 + k] - g->conv2.zero[o]);
    if (!(g->conv3 = get_f32(g, "fe.conv3", 64 * 288)) || !(g->conv3_b = get_f32(g, "fe.conv3.b", 64)) ||
        !(g->dw = get_f32(g, "fe.dw", 64 * 9)) || !(g->dw_b = get_f32(g, "fe.dw.b", 64)) ||
        !(g->pw1 = get_f32(g, "fe.pointwise_conv1", 192 * 64)) || !(g->pw1_b = get_f32(g, "fe.pointwise_conv1.b", 192)) ||
        !(g->pw2 = get_f32(g, "fe.pointwise_conv2", 64 * 192)) || !(g->pw2_b = get_f32(g, "fe.pointwise_conv2.b", 64)))
        goto bad;

    /* стеки */
    const entry_t *ce = find(g, "cfg");
    if (!ce || ce->shape[1] != 6 || ce->shape[0] > NSTACK_MAX) { fail(g, "нет описания стеков", NULL); goto bad; }
    const float *cfg = (const float *)(b + ce->offset);
    g->nstack = (int)ce->shape[0];
    int in_dim = 768;
    for (int s = 0; s < g->nstack; s++) {
        zstack_t *S = &g->st[s];
        S->ds = (int)cfg[s * 6];
        S->dim = (int)cfg[s * 6 + 1];
        S->nl = (int)cfg[s * 6 + 2];
        S->heads = (int)cfg[s * 6 + 3];
        S->conv = (int)cfg[s * 6 + 5];
        S->in_dim = in_dim * S->ds;
        int D = S->dim, DH = S->heads * QD;
        char nm[80];
        snprintf(nm, sizeof nm, "s%d.proj", s);
        if (!(S->proj = get_f32(g, nm, (size_t)D * S->in_dim))) goto bad;
        snprintf(nm, sizeof nm, "s%d.rs", s);
        if (!(S->rs = get_f32(g, nm, (size_t)S->nl + 1))) goto bad;
        snprintf(nm, sizeof nm, "s%d.input_scale", s);
        const float *is = get_f32(g, nm, 1);
        if (!is) goto bad;
        S->in_scale = *is;
        S->layers = calloc((size_t)S->nl, sizeof(layer_t));
        if (!S->layers) { fail(g, "не хватило памяти", NULL); goto bad; }
        for (int l = 0; l < S->nl; l++) {
            layer_t *Ly = &S->layers[l];
            char p[40];
            snprintf(p, sizeof p, "s%d.l%d.", s, l);
#define Q(field, nm_, o_, i_) (snprintf(nm, sizeof nm, "%s%s", p, nm_), get_q(g, nm, &Ly->field, o_, i_))
#define F(field, nm_, sz) (snprintf(nm, sizeof nm, "%s%s", p, nm_), !(Ly->field = get_f32(g, nm, sz)))
            int FFd = 4 * D;
            snprintf(nm, sizeof nm, "%sff1.in_proj", p);
            const entry_t *fe = find(g, nm);
            if (fe) FFd = (int)fe->shape[0];
            if (Q(ff1_in, "ff1.in_proj", FFd, D) || Q(ff1_out, "ff1.out_proj", D, FFd) ||
                Q(qk, "qk_in_proj", 2 * DH, D) || Q(vg, "vg_in_proj", 3 * DH, D) || Q(o, "out_proj", D, DH) ||
                F(in_norm, "in_norm", (size_t)D) || F(norm, "norm", (size_t)D))
                goto bad;
            if (S->conv) {
                Ly->conv = 1;
                if (Q(cv_in, "cv_in_proj", 2 * D, D) || Q(cv_out, "cv_out_proj", D, D) ||
                    F(cv_dw, "cv_dw", (size_t)D * 5) || F(cv_dw_b, "cv_dw.b", (size_t)D) ||
                    F(cv_mean, "cv_mean", (size_t)D) || Q(ff2_in, "ff2.in_proj", FFd, D) ||
                    Q(ff2_out, "ff2.out_proj", D, FFd))
                    goto bad;
            }
#undef Q
#undef F
        }
        in_dim = S->in_dim / S->ds;
    }
    const float *os = get_f32(g, "out_norm.scale", 1);
    if (!os) goto bad;
    g->out_scale = *os;

    /* предиктор и joint */
    const entry_t *ee = find(g, "dec.embed");
    if (!ee || ee->shape[1] != HID) { fail(g, "нет эмбеддинга предиктора", NULL); goto bad; }
    g->vocab = (int)ee->shape[0];
    g->embed = (const float *)(b + ee->offset);
    if (!(g->lstm_w = get_f32(g, "dec.W", 4 * HID * HID)) || !(g->lstm_r = get_f32(g, "dec.R", 4 * HID * HID)) ||
        !(g->lstm_b = get_f32(g, "dec.b", 4 * HID)) || get_q(g, "joint.enc", &g->j_enc, HID, 768) ||
        get_q(g, "joint.pred", &g->j_pred, HID, HID) || get_q(g, "joint.out", &g->j_out, g->vocab, HID))
        goto bad;

    if (pool_init(&g->pool, threads)) { fail(g, "не запустить потоки", NULL); pool_destroy(&g->pool); goto bad_nopool; }
    return g;
bad:
bad_nopool:
    if (err && err_len) snprintf(err, err_len, "%s", g->err);
    for (int s = 0; s < NSTACK_MAX; s++) free(g->st[s].layers);
    free(g->dft_cos); free(g->dft_sin); free(g->conv1_w); free(g->conv2_w);
    if (g->map) munmap(g->map, g->size);
    free(g);
    return NULL;
}

void gigaam_close(gigaam *g) {
    if (!g) return;
    pool_destroy(&g->pool);
    for (int s = 0; s < NSTACK_MAX; s++) free(g->st[s].layers);
    free(g->dft_cos); free(g->dft_sin); free(g->conv1_w); free(g->conv2_w);
    munmap(g->map, g->size);
    free(g);
}

int gigaam_encode(gigaam *g, const float *pcm, size_t n, float **out) {
    double t0 = now_s();
    float *feat = NULL;
    int frames = features(g, pcm, n, &feat);
    if (frames < 0) return -1;
    double t1 = now_s();
    int L = encode(g, feat, frames, out);
    free(feat);
    g->t_mel = t1 - t0;
    g->t_enc = now_s() - t1;
    return L;
}

int gigaam_transcribe(gigaam *g, const float *pcm, size_t n, int max_tokens, int *ids, int cap) {
    float *enc = NULL;
    int L = gigaam_encode(g, pcm, n, &enc);
    if (L < 0) return -1;
    double t0 = now_s();
    int count = decode(g, enc, L, max_tokens > 0 ? max_tokens : 10, ids, cap);
    g->t_dec = now_s() - t0;
    free(enc);
    return count;
}

const char *gigaam_error(const gigaam *g) { return g ? g->err : ""; }

void gigaam_timings(const gigaam *g, double *mel, double *enc, double *dec) {
    if (mel) *mel = g->t_mel;
    if (enc) *enc = g->t_enc;
    if (dec) *dec = g->t_dec;
}
