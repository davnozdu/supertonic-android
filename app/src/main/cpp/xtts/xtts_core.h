/*
 * xtts_core.h - shared core of the Skaz C engines (Silero, Shtorm flow): mmap'd XTTS weight
 * container, thread pool and NEON kernels. Origin: xreal-tts silero.h (MIT, (c) 2026 davnozdu).
 * Formerly: silero.h - Zero-dependency C99 + ARM64 NEON + pthread Silero v5.6 RU TTS engine.
 * Reads mmap'd silero_v56_q8.bin (~23 MiB, per-row symmetric INT8 weights).
 * Optimized for 4x Cortex-A53: 4x4 register-blocked NEON GEMM with per-tile
 * weight dequantization (fits in L1 cache) + parallel ConvNeXt/GELU/iSTFT.
 */
#ifndef SKAZ_XTTS_CORE_H
#define SKAZ_XTTS_CORE_H

#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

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

#if defined(__ARM_NEON) && defined(__aarch64__)
#include <arm_neon.h>
#endif

#include "fft2400.h"

#define XTTS_DTYPE_F32 0
#define XTTS_DTYPE_Q8  1
#define XTTS_DTYPE_F16 2
/* FP16 packed in panels of 16 output rows: data[panel][k][16], last panel zero-padded. */
#define XTTS_DTYPE_F16P 3
#define SILERO_NR 16
#define SILERO_KC 256

typedef struct {
    char name[56];
    uint32_t dtype;
    uint32_t ndim;
    uint32_t shape[4];
    uint64_t offset;
    uint64_t nbytes;
} xtts_entry_t;

typedef struct {
    const void *data;
    const float *scales;
    uint32_t dtype;
    uint32_t shape[4];
    uint32_t rows;
    uint32_t cols;
} tensor_t;

#define MAX_THREADS 8

typedef void (*work_fn_t)(int tid, int nthreads, void *ctx);

typedef struct {
    int nthreads;
    pthread_t threads[MAX_THREADS];
    pthread_mutex_t mu;
    pthread_cond_t cv_start;
    pthread_cond_t cv_done;
    work_fn_t fn;
    void *ctx;
    int gen;
    int active;
    int stop;
} tpool_t;

typedef struct {
    tpool_t *pool;
    int tid;
} tpool_arg_t;

static double silero_now(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

/* Short ops (one token) last tens of microseconds, so a condition-variable handoff per op costs more than
 * the op itself on big.LITTLE phones. Workers spin briefly on the generation counter before sleeping; the
 * caller spins briefly for completion. Spinning only happens inside a burst of ops, then everyone sleeps. */
static inline void tpool_relax(void) {
#if defined(__aarch64__)
    __asm__ __volatile__("yield");
#elif defined(__x86_64__) || defined(__i386__)
    __builtin_ia32_pause();
#endif
}
#define TPOOL_SPIN_NS 60000

static void *tpool_worker(void *arg) {
    tpool_arg_t *a = (tpool_arg_t *)arg;
    tpool_t *p = a->pool;
    int tid = a->tid;
    free(a);
    int my_gen = 0;
    for (;;) {
        int g = __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE);
        if (g == my_gen && !__atomic_load_n(&p->stop, __ATOMIC_ACQUIRE)) {
            double until = silero_now() + TPOOL_SPIN_NS * 1e-9;
            for (int i = 0;; i++) {
                tpool_relax();
                g = __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE);
                if (g != my_gen || __atomic_load_n(&p->stop, __ATOMIC_ACQUIRE)) break;
                if ((i & 63) == 63 && silero_now() > until) {
                    pthread_mutex_lock(&p->mu);
                    while (!p->stop && __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE) == my_gen) pthread_cond_wait(&p->cv_start, &p->mu);
                    pthread_mutex_unlock(&p->mu);
                    g = __atomic_load_n(&p->gen, __ATOMIC_ACQUIRE);
                    break;
                }
            }
        }
        if (__atomic_load_n(&p->stop, __ATOMIC_ACQUIRE)) break;
        my_gen = g;
        p->fn(tid, p->nthreads, p->ctx);
        if (__atomic_sub_fetch(&p->active, 1, __ATOMIC_ACQ_REL) == 0) {
            pthread_mutex_lock(&p->mu);
            pthread_cond_signal(&p->cv_done);
            pthread_mutex_unlock(&p->mu);
        }
    }
    return NULL;
}

static void tpool_init(tpool_t *p, int nthreads) {
    memset(p, 0, sizeof(*p));
    if (nthreads < 1) nthreads = 1;
    if (nthreads > MAX_THREADS) nthreads = MAX_THREADS;
    p->nthreads = nthreads;
    pthread_mutex_init(&p->mu, NULL);
    pthread_cond_init(&p->cv_start, NULL);
    pthread_cond_init(&p->cv_done, NULL);
    for (int i = 1; i < nthreads; i++) {
        tpool_arg_t *a = (tpool_arg_t *)malloc(sizeof(*a));
        a->pool = p; a->tid = i;
        pthread_create(&p->threads[i], NULL, tpool_worker, a);
    }
}

static void tpool_run(tpool_t *p, work_fn_t fn, void *ctx) {
    if (p->nthreads <= 1) { fn(0, 1, ctx); return; }
    p->fn = fn;
    p->ctx = ctx;
    __atomic_store_n(&p->active, p->nthreads - 1, __ATOMIC_RELEASE);
    pthread_mutex_lock(&p->mu);
    __atomic_add_fetch(&p->gen, 1, __ATOMIC_RELEASE);
    pthread_cond_broadcast(&p->cv_start);
    pthread_mutex_unlock(&p->mu);

    fn(0, p->nthreads, ctx);

    if (__atomic_load_n(&p->active, __ATOMIC_ACQUIRE) == 0) return;
    double until = silero_now() + TPOOL_SPIN_NS * 1e-9;
    for (int i = 0; __atomic_load_n(&p->active, __ATOMIC_ACQUIRE) > 0; i++) {
        tpool_relax();
        if ((i & 63) == 63 && silero_now() > until) {
            pthread_mutex_lock(&p->mu);
            while (__atomic_load_n(&p->active, __ATOMIC_ACQUIRE) > 0) pthread_cond_wait(&p->cv_done, &p->mu);
            pthread_mutex_unlock(&p->mu);
            break;
        }
    }
}

/* Run a parallel op, or inline on the calling thread when it is too small to be worth waking workers. */
#ifndef TPOOL_INLINE_WORK
#define TPOOL_INLINE_WORK 60000
#endif
static void tpool_run_sized(tpool_t *p, work_fn_t fn, void *ctx, size_t work) {
    if (work < TPOOL_INLINE_WORK) fn(0, 1, ctx); else tpool_run(p, fn, ctx);
}

static void tpool_destroy(tpool_t *p) {
    if (p->nthreads > 1) {
        pthread_mutex_lock(&p->mu);
        __atomic_store_n(&p->stop, 1, __ATOMIC_RELEASE);
        pthread_cond_broadcast(&p->cv_start);
        pthread_mutex_unlock(&p->mu);
        for (int i = 1; i < p->nthreads; i++) pthread_join(p->threads[i], NULL);
    }
    pthread_mutex_destroy(&p->mu);
    pthread_cond_destroy(&p->cv_start);
    pthread_cond_destroy(&p->cv_done);
}

typedef struct {
    void *map;
    size_t size;
    uint32_t num_tensors;
    const xtts_entry_t *entries;
    fft2400_plan_t fft;
    tpool_t pool;
    double prof_dp, prof_enc, prof_dec, prof_voc, prof_head;
    float *pe64, *pe128;
    int pe64_len, pe128_len;
    int fp16_rows;      /* 1: FP16 sums for single rows too (Shtorm's step by step transformer and flow head) */
    int no_fp16_math;   /* 1: keep FP32 sums in packed-FP16 layers (see linear_run_ex) */
} silero_t;

static int silero_open(silero_t *s, const char *path, int nthreads) {
    memset(s, 0, sizeof(*s));
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) < 0 || st.st_size < 16) { close(fd); return -1; }
    void *m = mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return -1;
    /* Start reading the weights in now, so the first phrase does not wait on page faults. */
    posix_madvise(m, (size_t)st.st_size, POSIX_MADV_WILLNEED);
    const uint8_t *b = (const uint8_t *)m;
    if (memcmp(b, "XTTS", 4) != 0) { munmap(m, (size_t)st.st_size); return -1; }
    uint32_t ver, n;
    memcpy(&ver, b + 4, 4);
    memcpy(&n, b + 8, 4);
    if (ver != 1 || 16 + (size_t)n * sizeof(xtts_entry_t) > (size_t)st.st_size) {
        munmap(m, (size_t)st.st_size); return -1;
    }
    s->map = m;
    s->size = (size_t)st.st_size;
    s->num_tensors = n;
    s->entries = (const xtts_entry_t *)(b + 16);
    fft2400_init(&s->fft);
    tpool_init(&s->pool, nthreads);
    return 0;
}

static void silero_close(silero_t *s) {
    if (!s->map) { memset(s, 0, sizeof(*s)); return; } /* never opened, or a failed open */
    tpool_destroy(&s->pool);
    free(s->pe64); free(s->pe128);
    if (s->map) munmap(s->map, s->size);
    memset(s, 0, sizeof(*s));
}

static tensor_t silero_get(const silero_t *s, const char *name) {
    for (uint32_t i = 0; i < s->num_tensors; i++) {
        if (strcmp(s->entries[i].name, name) == 0) {
            const xtts_entry_t *e = &s->entries[i];
            tensor_t t;
            memset(&t, 0, sizeof(t));
            t.dtype = e->dtype;
            memcpy(t.shape, e->shape, sizeof(t.shape));
            t.rows = e->shape[0];
            uint32_t cols = 1;
            for (uint32_t d = 1; d < e->ndim; d++) cols *= e->shape[d];
            t.cols = cols;
            const uint8_t *ptr = (const uint8_t *)s->map + e->offset;
            t.data = ptr;
            if (e->dtype == XTTS_DTYPE_Q8) {
                t.scales = (const float *)(ptr + (size_t)t.rows * t.cols);
            }
            return t;
        }
    }
    tensor_t none;
    memset(&none, 0, sizeof(none));
    return none;
}

/* ==================== Optimized ARM64 NEON Kernels ==================== */

static inline void dequant_row_q8(const int8_t *src, float scale, float *dst, int K) {
    int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    float32x4_t vsc = vdupq_n_f32(scale);
    for (; k + 16 <= K; k += 16) {
        int8x16_t w8 = vld1q_s8(src + k);
        int16x8_t lo = vmovl_s8(vget_low_s8(w8));
        int16x8_t hi = vmovl_s8(vget_high_s8(w8));
        vst1q_f32(dst + k,      vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(lo))), vsc));
        vst1q_f32(dst + k + 4,  vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(lo))), vsc));
        vst1q_f32(dst + k + 8,  vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_low_s16(hi))), vsc));
        vst1q_f32(dst + k + 12, vmulq_f32(vcvtq_f32_s32(vmovl_s16(vget_high_s16(hi))), vsc));
    }
#endif
    for (; k < K; k++) dst[k] = (float)src[k] * scale;
}

static inline float half_to_float(uint16_t h) {
    uint32_t sign = (uint32_t)(h & 0x8000u) << 16, exp = (h >> 10) & 0x1fu, man = h & 0x3ffu, bits;
    if (exp == 0) {
        if (man == 0) bits = sign;
        else { exp = 113; while (!(man & 0x400u)) { man <<= 1; exp--; } bits = sign | (exp << 23) | ((man & 0x3ffu) << 13); }
    } else if (exp == 31) bits = sign | 0x7f800000u | (man << 13);
    else bits = sign | ((exp + 112) << 23) | (man << 13);
    float f; memcpy(&f, &bits, 4); return f;
}

static inline void dequant_row_f16(const uint16_t *src, float *dst, int K) {
    int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    for (; k + 8 <= K; k += 8) {
        float16x8_t h = vreinterpretq_f16_u16(vld1q_u16(src + k));
        vst1q_f32(dst + k, vcvt_f32_f16(vget_low_f16(h)));
        vst1q_f32(dst + k + 4, vcvt_high_f32_f16(h));
    }
#endif
    for (; k < K; k++) dst[k] = half_to_float(src[k]);
}

static inline void dequant_row(const tensor_t *w, int o, float *dst, int K) {
    if (w->dtype == XTTS_DTYPE_Q8) dequant_row_q8((const int8_t *)w->data + (size_t)o * K, w->scales[o], dst, K);
    else dequant_row_f16((const uint16_t *)w->data + (size_t)o * K, dst, K);
}

#if defined(__ARM_NEON) && defined(__aarch64__)
/* exp for softmax and ELU below zero: degree 6 polynomial, error about 1e-7, input >= -30. */
static inline float32x4_t xtts_exp4(float32x4_t u) {
    float32x4_t one = vdupq_n_f32(1.0f), q = vrndnq_f32(vmulq_n_f32(u, 1.44269504088896341f));
    float32x4_t r = vfmsq_n_f32(vfmsq_n_f32(u, q, 0.693359375f), q, -2.12194440e-4f);
    float32x4_t p = vfmaq_f32(vdupq_n_f32(8.3333333e-3f), r, vdupq_n_f32(1.3888889e-3f));
    p = vfmaq_f32(vdupq_n_f32(4.1666667e-2f), r, p);
    p = vfmaq_f32(vdupq_n_f32(1.6666667e-1f), r, p);
    p = vfmaq_f32(vdupq_n_f32(0.5f), r, p);
    p = vfmaq_f32(one, r, p); p = vfmaq_f32(one, r, p);
    return vmulq_f32(p, vreinterpretq_f32_s32(vshlq_n_s32(vaddq_s32(vcvtq_s32_f32(q), vdupq_n_s32(127)), 23)));
}
#endif

static inline float dot1_f32(const float *w, const float *x, int K) {
    int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    float32x4_t a0 = vdupq_n_f32(0.0f), a1 = vdupq_n_f32(0.0f);
    for (; k + 8 <= K; k += 8) {
        a0 = vfmaq_f32(a0, vld1q_f32(w + k), vld1q_f32(x + k));
        a1 = vfmaq_f32(a1, vld1q_f32(w + k + 4), vld1q_f32(x + k + 4));
    }
    float s = vaddvq_f32(vaddq_f32(a0, a1));
#else
    float s = 0.0f;
#endif
    for (; k < K; k++) s += w[k] * x[k];
    return s;
}

/* 4x4 register-blocked FP32 GEMM microkernel:
 * 4 weight rows (w0..w3) x 4 input rows (x0..x3) -> 16 scalar outputs out[4][4] (out[ti][oi]).
 * Uses 16 NEON accumulators + 8 vector loads -> 16 FMAs per 4-element step (zero register spills). */
static inline void gemm4x4_f32(const float *w0, const float *w1, const float *w2, const float *w3,
                               const float *x0, const float *x1, const float *x2, const float *x3,
                               int K, float out[4][4]) {
    int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    float32x4_t c00 = vdupq_n_f32(0.0f), c01 = vdupq_n_f32(0.0f), c02 = vdupq_n_f32(0.0f), c03 = vdupq_n_f32(0.0f);
    float32x4_t c10 = vdupq_n_f32(0.0f), c11 = vdupq_n_f32(0.0f), c12 = vdupq_n_f32(0.0f), c13 = vdupq_n_f32(0.0f);
    float32x4_t c20 = vdupq_n_f32(0.0f), c21 = vdupq_n_f32(0.0f), c22 = vdupq_n_f32(0.0f), c23 = vdupq_n_f32(0.0f);
    float32x4_t c30 = vdupq_n_f32(0.0f), c31 = vdupq_n_f32(0.0f), c32 = vdupq_n_f32(0.0f), c33 = vdupq_n_f32(0.0f);
    for (; k + 4 <= K; k += 4) {
        float32x4_t vw0 = vld1q_f32(w0 + k);
        float32x4_t vw1 = vld1q_f32(w1 + k);
        float32x4_t vw2 = vld1q_f32(w2 + k);
        float32x4_t vw3 = vld1q_f32(w3 + k);

        float32x4_t vx0 = vld1q_f32(x0 + k);
        c00 = vfmaq_f32(c00, vx0, vw0);
        c01 = vfmaq_f32(c01, vx0, vw1);
        c02 = vfmaq_f32(c02, vx0, vw2);
        c03 = vfmaq_f32(c03, vx0, vw3);

        float32x4_t vx1 = vld1q_f32(x1 + k);
        c10 = vfmaq_f32(c10, vx1, vw0);
        c11 = vfmaq_f32(c11, vx1, vw1);
        c12 = vfmaq_f32(c12, vx1, vw2);
        c13 = vfmaq_f32(c13, vx1, vw3);

        float32x4_t vx2 = vld1q_f32(x2 + k);
        c20 = vfmaq_f32(c20, vx2, vw0);
        c21 = vfmaq_f32(c21, vx2, vw1);
        c22 = vfmaq_f32(c22, vx2, vw2);
        c23 = vfmaq_f32(c23, vx2, vw3);

        float32x4_t vx3 = vld1q_f32(x3 + k);
        c30 = vfmaq_f32(c30, vx3, vw0);
        c31 = vfmaq_f32(c31, vx3, vw1);
        c32 = vfmaq_f32(c32, vx3, vw2);
        c33 = vfmaq_f32(c33, vx3, vw3);
    }
    out[0][0] = vaddvq_f32(c00); out[0][1] = vaddvq_f32(c01); out[0][2] = vaddvq_f32(c02); out[0][3] = vaddvq_f32(c03);
    out[1][0] = vaddvq_f32(c10); out[1][1] = vaddvq_f32(c11); out[1][2] = vaddvq_f32(c12); out[1][3] = vaddvq_f32(c13);
    out[2][0] = vaddvq_f32(c20); out[2][1] = vaddvq_f32(c21); out[2][2] = vaddvq_f32(c22); out[2][3] = vaddvq_f32(c23);
    out[3][0] = vaddvq_f32(c30); out[3][1] = vaddvq_f32(c31); out[3][2] = vaddvq_f32(c32); out[3][3] = vaddvq_f32(c33);
#else
    memset(out, 0, 16 * sizeof(float));
#endif
    for (; k < K; k++) {
        float fw0 = w0[k], fw1 = w1[k], fw2 = w2[k], fw3 = w3[k];
        float fx0 = x0[k], fx1 = x1[k], fx2 = x2[k], fx3 = x3[k];
        out[0][0] += fx0*fw0; out[0][1] += fx0*fw1; out[0][2] += fx0*fw2; out[0][3] += fx0*fw3;
        out[1][0] += fx1*fw0; out[1][1] += fx1*fw1; out[1][2] += fx1*fw2; out[1][3] += fx1*fw3;
        out[2][0] += fx2*fw0; out[2][1] += fx2*fw1; out[2][2] += fx2*fw2; out[2][3] += fx2*fw3;
        out[3][0] += fx3*fw0; out[3][1] += fx3*fw1; out[3][2] += fx3*fw2; out[3][3] += fx3*fw3;
    }
}

/* Quantize one FP32 activation row x[K] -> symmetric INT8 q[K], returning scale = max_abs/127. */
static inline float quantize_row_f32_i8(const float *x, int8_t *q, int K) {
    float maxv = 0.0f;
    int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    float32x4_t vmax = vdupq_n_f32(0.0f);
    for (; k + 4 <= K; k += 4) vmax = vmaxq_f32(vmax, vabsq_f32(vld1q_f32(x + k)));
    maxv = vmaxvq_f32(vmax);
#endif
    for (; k < K; k++) { float a = fabsf(x[k]); if (a > maxv) maxv = a; }
    if (maxv < 1e-8f) { memset(q, 0, (size_t)K); return 0.0f; }
    float scale = maxv / 127.0f;
    float inv = 127.0f / maxv;
    k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    float32x4_t vinv = vdupq_n_f32(inv);
    for (; k + 16 <= K; k += 16) {
        int32x4_t i0 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k),      vinv));
        int32x4_t i1 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k + 4),  vinv));
        int32x4_t i2 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k + 8),  vinv));
        int32x4_t i3 = vcvtnq_s32_f32(vmulq_f32(vld1q_f32(x + k + 12), vinv));
        int16x8_t s01 = vcombine_s16(vqmovn_s32(i0), vqmovn_s32(i1));
        int16x8_t s23 = vcombine_s16(vqmovn_s32(i2), vqmovn_s32(i3));
        vst1q_s8(q + k, vcombine_s8(vqmovn_s16(s01), vqmovn_s16(s23)));
    }
#endif
    for (; k < K; k++) {
        int v = (int)lrintf(x[k] * inv);
        if (v > 127) v = 127; else if (v < -127) v = -127;
        q[k] = (int8_t)v;
    }
    return scale;
}

/* 4x4 INT8 x INT8 -> INT32 NEON microkernel (ARMv8.0 Cortex-A53: vmull_s8 + vmlal_s8 + vpadalq_s16).
 * Computes 256 MACs per 8x 128-bit vector loads (4x higher arithmetic density than FP32)!
 * Safe from int16 overflow: max |127*127 + 127*127| = 32258 < 32767. */
static inline void gemm4x4_i8(const int8_t *w0, const int8_t *w1, const int8_t *w2, const int8_t *w3,
                              const int8_t *x0, const int8_t *x1, const int8_t *x2, const int8_t *x3,
                              int K, int32_t out[4][4]) {
    int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0), c02 = vdupq_n_s32(0), c03 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0), c12 = vdupq_n_s32(0), c13 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0), c22 = vdupq_n_s32(0), c23 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0), c32 = vdupq_n_s32(0), c33 = vdupq_n_s32(0);
    for (; k + 16 <= K; k += 16) {
        int8x16_t vw0 = vld1q_s8(w0 + k), vw1 = vld1q_s8(w1 + k);
        int8x16_t vw2 = vld1q_s8(w2 + k), vw3 = vld1q_s8(w3 + k);
        int8x8_t w0l = vget_low_s8(vw0), w0h = vget_high_s8(vw0);
        int8x8_t w1l = vget_low_s8(vw1), w1h = vget_high_s8(vw1);
        int8x8_t w2l = vget_low_s8(vw2), w2h = vget_high_s8(vw2);
        int8x8_t w3l = vget_low_s8(vw3), w3h = vget_high_s8(vw3);

        #define MAC4(vx, a0, a1, a2, a3) do { \
            int8x8_t xl = vget_low_s8(vx), xh = vget_high_s8(vx); \
            a0 = vpadalq_s16(a0, vmlal_s8(vmull_s8(xl, w0l), xh, w0h)); \
            a1 = vpadalq_s16(a1, vmlal_s8(vmull_s8(xl, w1l), xh, w1h)); \
            a2 = vpadalq_s16(a2, vmlal_s8(vmull_s8(xl, w2l), xh, w2h)); \
            a3 = vpadalq_s16(a3, vmlal_s8(vmull_s8(xl, w3l), xh, w3h)); \
        } while (0)

        int8x16_t vx0 = vld1q_s8(x0 + k); MAC4(vx0, c00, c01, c02, c03);
        int8x16_t vx1 = vld1q_s8(x1 + k); MAC4(vx1, c10, c11, c12, c13);
        int8x16_t vx2 = vld1q_s8(x2 + k); MAC4(vx2, c20, c21, c22, c23);
        int8x16_t vx3 = vld1q_s8(x3 + k); MAC4(vx3, c30, c31, c32, c33);
        #undef MAC4
    }
    out[0][0] = vaddvq_s32(c00); out[0][1] = vaddvq_s32(c01); out[0][2] = vaddvq_s32(c02); out[0][3] = vaddvq_s32(c03);
    out[1][0] = vaddvq_s32(c10); out[1][1] = vaddvq_s32(c11); out[1][2] = vaddvq_s32(c12); out[1][3] = vaddvq_s32(c13);
    out[2][0] = vaddvq_s32(c20); out[2][1] = vaddvq_s32(c21); out[2][2] = vaddvq_s32(c22); out[2][3] = vaddvq_s32(c23);
    out[3][0] = vaddvq_s32(c30); out[3][1] = vaddvq_s32(c31); out[3][2] = vaddvq_s32(c32); out[3][3] = vaddvq_s32(c33);
#else
    memset(out, 0, 16 * sizeof(int32_t));
#endif
    for (; k < K; k++) {
        int32_t fw0 = w0[k], fw1 = w1[k], fw2 = w2[k], fw3 = w3[k];
        int32_t fx0 = x0[k], fx1 = x1[k], fx2 = x2[k], fx3 = x3[k];
        out[0][0] += fx0*fw0; out[0][1] += fx0*fw1; out[0][2] += fx0*fw2; out[0][3] += fx0*fw3;
        out[1][0] += fx1*fw0; out[1][1] += fx1*fw1; out[1][2] += fx1*fw2; out[1][3] += fx1*fw3;
        out[2][0] += fx2*fw0; out[2][1] += fx2*fw1; out[2][2] += fx2*fw2; out[2][3] += fx2*fw3;
        out[3][0] += fx3*fw0; out[3][1] += fx3*fw1; out[3][2] += fx3*fw2; out[3][3] += fx3*fw3;
    }
}

#if defined(__aarch64__) && defined(__clang__)
/* ARMv8.2 SDOT: 4x the int8 throughput of the widening multiply-accumulate below. Compiled for the
 * feature, used only when the CPU reports it (every Snapdragon 845+ and Apple core; old cores fall back). */
__attribute__((target("dotprod")))
static int32_t dot1_i8_sdot(const int8_t *w, const int8_t *x, int K) {
    int k = 0;
    int32x4_t a0 = vdupq_n_s32(0), a1 = vdupq_n_s32(0);
    for (; k + 32 <= K; k += 32) {
        a0 = vdotq_s32(a0, vld1q_s8(w + k), vld1q_s8(x + k));
        a1 = vdotq_s32(a1, vld1q_s8(w + k + 16), vld1q_s8(x + k + 16));
    }
    for (; k + 16 <= K; k += 16) a0 = vdotq_s32(a0, vld1q_s8(w + k), vld1q_s8(x + k));
    int32_t s = vaddvq_s32(vaddq_s32(a0, a1));
    for (; k < K; k++) s += (int32_t)w[k] * (int32_t)x[k];
    return s;
}
#if defined(__APPLE__)
static int xtts_has_sdot(void) { return 1; }
static int xtts_has_fp16(void) { return 1; }
#else
#include <sys/auxv.h>
static int xtts_has_sdot(void) {
    static int v = -1;
    if (v < 0) v = (getauxval(AT_HWCAP) & (1UL << 20)) ? 1 : 0; /* HWCAP_ASIMDDP */
    return v;
}
static int xtts_has_fp16(void) {
    static int v = -1;
    if (v < 0) v = (getauxval(AT_HWCAP) & (1UL << 10)) ? 1 : 0; /* HWCAP_ASIMDHP */
    return v;
}
#endif
#define XTTS_SDOT 1
#endif

static inline int32_t dot1_i8(const int8_t *w, const int8_t *x, int K) {
#ifdef XTTS_SDOT
    if (xtts_has_sdot()) return dot1_i8_sdot(w, x, K);
#endif
    int k = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    int32x4_t acc = vdupq_n_s32(0);
    for (; k + 16 <= K; k += 16) {
        int8x16_t vw = vld1q_s8(w + k), vx = vld1q_s8(x + k);
        acc = vpadalq_s16(acc, vmlal_s8(vmull_s8(vget_low_s8(vx), vget_low_s8(vw)),
                                        vget_high_s8(vx), vget_high_s8(vw)));
    }
    int32_t s = vaddvq_s32(acc);
#else
    int32_t s = 0;
#endif
    for (; k < K; k++) s += (int32_t)w[k] * (int32_t)x[k];
    return s;
}

/* Linear: X (T, In) -> Y (T, Out), W (Out, In) [Q8 or F32], B (Out) [F32]
 * When W is Q8 and use_i8_act=1: uses pre-quantized INT8 activations + 4x4 INT8 NEON GEMM!
 * When W is Q8 and use_i8_act=0 (e.g. vocoder head): uses FP32 activations for max SNR. */
typedef struct {
    const float *x;
    const int8_t *xq;
    const float *xs;
    float *y;
    tensor_t w;
    const float *b;
    int T, In, Out;
} linear_ctx_t;

static void linear_worker(int tid, int nt, void *vctx) {
    linear_ctx_t *c = (linear_ctx_t *)vctx;
    int o0 = (c->Out * tid) / nt;
    int o1 = (c->Out * (tid + 1)) / nt;
    int T = c->T, In = c->In, Out = c->Out;

    /* Fast path: INT8 weights x INT8 activations -> INT32 (zero weight dequant, 4x less RAM traffic!) */
    if (c->w.dtype == XTTS_DTYPE_Q8 && c->xq) {
        const int8_t *W = (const int8_t *)c->w.data;
        const float *WS = c->w.scales;
        const int TB = 64; /* 64 * 1536 * 1B = 96 KB -> fits easily in shared L2 cache! */
        for (int tb = 0; tb < T; tb += TB) {
            int te = tb + TB; if (te > T) te = T;
            int o = o0;
            for (; o + 4 <= o1; o += 4) {
                const int8_t *w0 = W + (size_t)(o + 0) * In;
                const int8_t *w1 = W + (size_t)(o + 1) * In;
                const int8_t *w2 = W + (size_t)(o + 2) * In;
                const int8_t *w3 = W + (size_t)(o + 3) * In;
                float ws0 = WS[o + 0], ws1 = WS[o + 1], ws2 = WS[o + 2], ws3 = WS[o + 3];
                float b0 = c->b ? c->b[o + 0] : 0.0f;
                float b1 = c->b ? c->b[o + 1] : 0.0f;
                float b2 = c->b ? c->b[o + 2] : 0.0f;
                float b3 = c->b ? c->b[o + 3] : 0.0f;
                int t = tb;
                for (; t + 4 <= te; t += 4) {
                    int32_t r[4][4];
                    gemm4x4_i8(w0, w1, w2, w3,
                               c->xq + (size_t)(t + 0) * In, c->xq + (size_t)(t + 1) * In,
                               c->xq + (size_t)(t + 2) * In, c->xq + (size_t)(t + 3) * In,
                               In, r);
                    for (int ti = 0; ti < 4; ti++) {
                        float xsc = c->xs[t + ti];
                        float *yt = c->y + (size_t)(t + ti) * Out + o;
                        yt[0] = b0 + (float)r[ti][0] * (ws0 * xsc);
                        yt[1] = b1 + (float)r[ti][1] * (ws1 * xsc);
                        yt[2] = b2 + (float)r[ti][2] * (ws2 * xsc);
                        yt[3] = b3 + (float)r[ti][3] * (ws3 * xsc);
                    }
                }
                for (; t < te; t++) {
                    const int8_t *xt = c->xq + (size_t)t * In;
                    float xsc = c->xs[t];
                    float *yt = c->y + (size_t)t * Out + o;
                    yt[0] = b0 + (float)dot1_i8(w0, xt, In) * (ws0 * xsc);
                    yt[1] = b1 + (float)dot1_i8(w1, xt, In) * (ws1 * xsc);
                    yt[2] = b2 + (float)dot1_i8(w2, xt, In) * (ws2 * xsc);
                    yt[3] = b3 + (float)dot1_i8(w3, xt, In) * (ws3 * xsc);
                }
            }
            for (; o < o1; o++) {
                const int8_t *w0 = W + (size_t)o * In;
                float ws0 = WS[o], b0 = c->b ? c->b[o] : 0.0f;
                for (int t = tb; t < te; t++) {
                    c->y[(size_t)t * Out + o] = b0 + (float)dot1_i8(w0, c->xq + (size_t)t * In, In) * (ws0 * c->xs[t]);
                }
            }
        }
        return;
    }

    int is_q8 = (c->w.dtype == XTTS_DTYPE_Q8 || c->w.dtype == XTTS_DTYPE_F16);
    float *wb = is_q8 ? (float *)malloc((size_t)4 * In * sizeof(float)) : NULL;
    const int TB = 32;
    for (int tb = 0; tb < T; tb += TB) {
        int te = tb + TB;
        if (te > T) te = T;
        int o = o0;
        for (; o + 4 <= o1; o += 4) {
            const float *w0, *w1, *w2, *w3;
            if (is_q8) {
                dequant_row(&c->w, o + 0, wb + (size_t)0 * In, In);
                dequant_row(&c->w, o + 1, wb + (size_t)1 * In, In);
                dequant_row(&c->w, o + 2, wb + (size_t)2 * In, In);
                dequant_row(&c->w, o + 3, wb + (size_t)3 * In, In);
                w0 = wb; w1 = wb + In; w2 = wb + 2 * In; w3 = wb + 3 * In;
            } else {
                const float *W = (const float *)c->w.data;
                w0 = W + (size_t)(o + 0) * In;
                w1 = W + (size_t)(o + 1) * In;
                w2 = W + (size_t)(o + 2) * In;
                w3 = W + (size_t)(o + 3) * In;
            }
            float b0 = c->b ? c->b[o + 0] : 0.0f;
            float b1 = c->b ? c->b[o + 1] : 0.0f;
            float b2 = c->b ? c->b[o + 2] : 0.0f;
            float b3 = c->b ? c->b[o + 3] : 0.0f;
            int t = tb;
            for (; t + 4 <= te; t += 4) {
                float r[4][4];
                gemm4x4_f32(w0, w1, w2, w3,
                            c->x + (size_t)(t + 0) * In, c->x + (size_t)(t + 1) * In,
                            c->x + (size_t)(t + 2) * In, c->x + (size_t)(t + 3) * In,
                            In, r);
                for (int ti = 0; ti < 4; ti++) {
                    float *yt = c->y + (size_t)(t + ti) * Out + o;
                    yt[0] = b0 + r[ti][0];
                    yt[1] = b1 + r[ti][1];
                    yt[2] = b2 + r[ti][2];
                    yt[3] = b3 + r[ti][3];
                }
            }
            for (; t < te; t++) {
                const float *xt = c->x + (size_t)t * In;
                float *yt = c->y + (size_t)t * Out + o;
                yt[0] = b0 + dot1_f32(w0, xt, In);
                yt[1] = b1 + dot1_f32(w1, xt, In);
                yt[2] = b2 + dot1_f32(w2, xt, In);
                yt[3] = b3 + dot1_f32(w3, xt, In);
            }
        }
        for (; o < o1; o++) {
            const float *w0;
            if (is_q8) {
                dequant_row(&c->w, o, wb, In);
                w0 = wb;
            } else {
                w0 = (const float *)c->w.data + (size_t)o * In;
            }
            float b0 = c->b ? c->b[o] : 0.0f;
            for (int t = tb; t < te; t++) {
                c->y[(size_t)t * Out + o] = b0 + dot1_f32(w0, c->x + (size_t)t * In, In);
            }
        }
    }
    free(wb);
}


/* ===== Packed FP16 GEMM: Y[T][O] = X[T][K] * W^T + b, W packed as [O/16][K][16] fp16 ===== */
typedef struct { const float *x; float *y; const uint16_t *w; const float *b; int T, K, O; } lp_ctx_t;

static void lp_tile(const float *x, int K, int kc, int kn, const float *wb, float acc[4][SILERO_NR], int mr) {
#if defined(__ARM_NEON) && defined(__aarch64__)
    if (mr == 4) {
        const float *x0 = x + kc, *x1 = x0 + K, *x2 = x1 + K, *x3 = x2 + K;
        float32x4_t c00 = vld1q_f32(acc[0]), c01 = vld1q_f32(acc[0] + 4), c02 = vld1q_f32(acc[0] + 8), c03 = vld1q_f32(acc[0] + 12);
        float32x4_t c10 = vld1q_f32(acc[1]), c11 = vld1q_f32(acc[1] + 4), c12 = vld1q_f32(acc[1] + 8), c13 = vld1q_f32(acc[1] + 12);
        float32x4_t c20 = vld1q_f32(acc[2]), c21 = vld1q_f32(acc[2] + 4), c22 = vld1q_f32(acc[2] + 8), c23 = vld1q_f32(acc[2] + 12);
        float32x4_t c30 = vld1q_f32(acc[3]), c31 = vld1q_f32(acc[3] + 4), c32 = vld1q_f32(acc[3] + 8), c33 = vld1q_f32(acc[3] + 12);
        int k = 0;
        for (; k + 4 <= kn; k += 4) {
            float32x4_t a0 = vld1q_f32(x0 + k), a1 = vld1q_f32(x1 + k), a2 = vld1q_f32(x2 + k), a3 = vld1q_f32(x3 + k);
            #define LP_STEP(l) do { const float *wk = wb + (size_t)(k + l) * SILERO_NR; \
                float32x4_t w0 = vld1q_f32(wk), w1 = vld1q_f32(wk + 4), w2 = vld1q_f32(wk + 8), w3 = vld1q_f32(wk + 12); \
                c00 = vfmaq_laneq_f32(c00, w0, a0, l); c01 = vfmaq_laneq_f32(c01, w1, a0, l); c02 = vfmaq_laneq_f32(c02, w2, a0, l); c03 = vfmaq_laneq_f32(c03, w3, a0, l); \
                c10 = vfmaq_laneq_f32(c10, w0, a1, l); c11 = vfmaq_laneq_f32(c11, w1, a1, l); c12 = vfmaq_laneq_f32(c12, w2, a1, l); c13 = vfmaq_laneq_f32(c13, w3, a1, l); \
                c20 = vfmaq_laneq_f32(c20, w0, a2, l); c21 = vfmaq_laneq_f32(c21, w1, a2, l); c22 = vfmaq_laneq_f32(c22, w2, a2, l); c23 = vfmaq_laneq_f32(c23, w3, a2, l); \
                c30 = vfmaq_laneq_f32(c30, w0, a3, l); c31 = vfmaq_laneq_f32(c31, w1, a3, l); c32 = vfmaq_laneq_f32(c32, w2, a3, l); c33 = vfmaq_laneq_f32(c33, w3, a3, l); \
            } while (0)
            LP_STEP(0); LP_STEP(1); LP_STEP(2); LP_STEP(3);
            #undef LP_STEP
        }
        for (; k < kn; k++) {
            const float *wk = wb + (size_t)k * SILERO_NR;
            float32x4_t w0 = vld1q_f32(wk), w1 = vld1q_f32(wk + 4), w2 = vld1q_f32(wk + 8), w3 = vld1q_f32(wk + 12);
            float32x4_t a0 = vdupq_n_f32(x0[k]), a1 = vdupq_n_f32(x1[k]), a2 = vdupq_n_f32(x2[k]), a3 = vdupq_n_f32(x3[k]);
            c00 = vfmaq_f32(c00, w0, a0); c01 = vfmaq_f32(c01, w1, a0); c02 = vfmaq_f32(c02, w2, a0); c03 = vfmaq_f32(c03, w3, a0);
            c10 = vfmaq_f32(c10, w0, a1); c11 = vfmaq_f32(c11, w1, a1); c12 = vfmaq_f32(c12, w2, a1); c13 = vfmaq_f32(c13, w3, a1);
            c20 = vfmaq_f32(c20, w0, a2); c21 = vfmaq_f32(c21, w1, a2); c22 = vfmaq_f32(c22, w2, a2); c23 = vfmaq_f32(c23, w3, a2);
            c30 = vfmaq_f32(c30, w0, a3); c31 = vfmaq_f32(c31, w1, a3); c32 = vfmaq_f32(c32, w2, a3); c33 = vfmaq_f32(c33, w3, a3);
        }
        vst1q_f32(acc[0], c00); vst1q_f32(acc[0] + 4, c01); vst1q_f32(acc[0] + 8, c02); vst1q_f32(acc[0] + 12, c03);
        vst1q_f32(acc[1], c10); vst1q_f32(acc[1] + 4, c11); vst1q_f32(acc[1] + 8, c12); vst1q_f32(acc[1] + 12, c13);
        vst1q_f32(acc[2], c20); vst1q_f32(acc[2] + 4, c21); vst1q_f32(acc[2] + 8, c22); vst1q_f32(acc[2] + 12, c23);
        vst1q_f32(acc[3], c30); vst1q_f32(acc[3] + 4, c31); vst1q_f32(acc[3] + 8, c32); vst1q_f32(acc[3] + 12, c33);
        return;
    }
    for (int i = 0; i < mr; i++) {
        const float *xi = x + (size_t)i * K + kc;
        float32x4_t c0 = vld1q_f32(acc[i]), c1 = vld1q_f32(acc[i] + 4), c2 = vld1q_f32(acc[i] + 8), c3 = vld1q_f32(acc[i] + 12);
        for (int k = 0; k < kn; k++) {
            const float *wk = wb + (size_t)k * SILERO_NR;
            float32x4_t a = vdupq_n_f32(xi[k]);
            c0 = vfmaq_f32(c0, vld1q_f32(wk), a); c1 = vfmaq_f32(c1, vld1q_f32(wk + 4), a);
            c2 = vfmaq_f32(c2, vld1q_f32(wk + 8), a); c3 = vfmaq_f32(c3, vld1q_f32(wk + 12), a);
        }
        vst1q_f32(acc[i], c0); vst1q_f32(acc[i] + 4, c1); vst1q_f32(acc[i] + 8, c2); vst1q_f32(acc[i] + 12, c3);
    }
#else
    for (int i = 0; i < mr; i++) {
        const float *xi = x + (size_t)i * K + kc;
        for (int k = 0; k < kn; k++) {
            float a = xi[k];
            const float *wk = wb + (size_t)k * SILERO_NR;
            for (int j = 0; j < SILERO_NR; j++) acc[i][j] += wk[j] * a;
        }
    }
#endif
}

#if defined(XTTS_SDOT)
/* FP16 arithmetic GEMM for many rows (vocoder, prefill): 8 lanes per instruction instead of 4.
 * Products are summed in FP16 over at most XTTS_H_CHUNK k-steps, then added into FP32, so the
 * rounding error stays at the level of the FP16 weights themselves. xh: activations in FP16. */
#ifndef XTTS_H_CHUNK
#define XTTS_H_CHUNK 64
#endif
/* Row i of the input starts at xh + i * stride (stride == K for a plain matrix, less for overlapping windows). */
__attribute__((target("fullfp16")))
static void lph_panel(const __fp16 *xh, int stride, int K, const __fp16 *wp, float acc[8][SILERO_NR], int mr) {
    for (int i = 0; i < 8; i++) for (int j = 0; j < SILERO_NR; j++) acc[i][j] = 0.0f;
    for (int kc = 0; kc < K; kc += XTTS_H_CHUNK) {
        int kn = K - kc < XTTS_H_CHUNK ? K - kc : XTTS_H_CHUNK;
        float16x8_t a00 = vdupq_n_f16(0), a01 = a00, a10 = a00, a11 = a00, a20 = a00, a21 = a00, a30 = a00, a31 = a00;
        float16x8_t a40 = a00, a41 = a00, a50 = a00, a51 = a00, a60 = a00, a61 = a00, a70 = a00, a71 = a00;
        const __fp16 *xr[8];
        for (int i = 0; i < 8; i++) xr[i] = xh + (size_t)(i < mr ? i : 0) * stride + kc;
        int k = 0;
#ifdef XTTS_H_DUP
        for (; k < kn; k++) {
            const __fp16 *wk = wp + (size_t)(kc + k) * SILERO_NR;
            float16x8_t w0 = vld1q_f16(wk), w1 = vld1q_f16(wk + 8), xv;
            xv = vld1q_dup_f16(xr[0] + k); a00 = vfmaq_f16(a00, w0, xv); a01 = vfmaq_f16(a01, w1, xv);
            xv = vld1q_dup_f16(xr[1] + k); a10 = vfmaq_f16(a10, w0, xv); a11 = vfmaq_f16(a11, w1, xv);
            xv = vld1q_dup_f16(xr[2] + k); a20 = vfmaq_f16(a20, w0, xv); a21 = vfmaq_f16(a21, w1, xv);
            xv = vld1q_dup_f16(xr[3] + k); a30 = vfmaq_f16(a30, w0, xv); a31 = vfmaq_f16(a31, w1, xv);
            xv = vld1q_dup_f16(xr[4] + k); a40 = vfmaq_f16(a40, w0, xv); a41 = vfmaq_f16(a41, w1, xv);
            xv = vld1q_dup_f16(xr[5] + k); a50 = vfmaq_f16(a50, w0, xv); a51 = vfmaq_f16(a51, w1, xv);
            xv = vld1q_dup_f16(xr[6] + k); a60 = vfmaq_f16(a60, w0, xv); a61 = vfmaq_f16(a61, w1, xv);
            xv = vld1q_dup_f16(xr[7] + k); a70 = vfmaq_f16(a70, w0, xv); a71 = vfmaq_f16(a71, w1, xv);
        }
#endif
        for (; k + 8 <= kn; k += 8) {
            float16x8_t x0 = vld1q_f16(xr[0] + k), x1 = vld1q_f16(xr[1] + k), x2 = vld1q_f16(xr[2] + k), x3 = vld1q_f16(xr[3] + k);
            float16x8_t x4 = vld1q_f16(xr[4] + k), x5 = vld1q_f16(xr[5] + k), x6 = vld1q_f16(xr[6] + k), x7 = vld1q_f16(xr[7] + k);
            #define HSTEP(l) do { const __fp16 *wk = wp + (size_t)(kc + k + l) * SILERO_NR; \
                float16x8_t w0 = vld1q_f16(wk), w1 = vld1q_f16(wk + 8); \
                a00 = vfmaq_laneq_f16(a00, w0, x0, l); a01 = vfmaq_laneq_f16(a01, w1, x0, l); \
                a10 = vfmaq_laneq_f16(a10, w0, x1, l); a11 = vfmaq_laneq_f16(a11, w1, x1, l); \
                a20 = vfmaq_laneq_f16(a20, w0, x2, l); a21 = vfmaq_laneq_f16(a21, w1, x2, l); \
                a30 = vfmaq_laneq_f16(a30, w0, x3, l); a31 = vfmaq_laneq_f16(a31, w1, x3, l); \
                a40 = vfmaq_laneq_f16(a40, w0, x4, l); a41 = vfmaq_laneq_f16(a41, w1, x4, l); \
                a50 = vfmaq_laneq_f16(a50, w0, x5, l); a51 = vfmaq_laneq_f16(a51, w1, x5, l); \
                a60 = vfmaq_laneq_f16(a60, w0, x6, l); a61 = vfmaq_laneq_f16(a61, w1, x6, l); \
                a70 = vfmaq_laneq_f16(a70, w0, x7, l); a71 = vfmaq_laneq_f16(a71, w1, x7, l); } while (0)
            HSTEP(0); HSTEP(1); HSTEP(2); HSTEP(3); HSTEP(4); HSTEP(5); HSTEP(6); HSTEP(7);
            #undef HSTEP
        }
        for (; k < kn; k++) {
            const __fp16 *wk = wp + (size_t)(kc + k) * SILERO_NR;
            float16x8_t w0 = vld1q_f16(wk), w1 = vld1q_f16(wk + 8);
            a00 = vfmaq_n_f16(a00, w0, xr[0][k]); a01 = vfmaq_n_f16(a01, w1, xr[0][k]);
            a10 = vfmaq_n_f16(a10, w0, xr[1][k]); a11 = vfmaq_n_f16(a11, w1, xr[1][k]);
            a20 = vfmaq_n_f16(a20, w0, xr[2][k]); a21 = vfmaq_n_f16(a21, w1, xr[2][k]);
            a30 = vfmaq_n_f16(a30, w0, xr[3][k]); a31 = vfmaq_n_f16(a31, w1, xr[3][k]);
            a40 = vfmaq_n_f16(a40, w0, xr[4][k]); a41 = vfmaq_n_f16(a41, w1, xr[4][k]);
            a50 = vfmaq_n_f16(a50, w0, xr[5][k]); a51 = vfmaq_n_f16(a51, w1, xr[5][k]);
            a60 = vfmaq_n_f16(a60, w0, xr[6][k]); a61 = vfmaq_n_f16(a61, w1, xr[6][k]);
            a70 = vfmaq_n_f16(a70, w0, xr[7][k]); a71 = vfmaq_n_f16(a71, w1, xr[7][k]);
        }
        #define HFLUSH(r, lo, hi) do { float *o = acc[r]; \
            vst1q_f32(o,      vaddq_f32(vld1q_f32(o),      vcvt_f32_f16(vget_low_f16(lo)))); \
            vst1q_f32(o + 4,  vaddq_f32(vld1q_f32(o + 4),  vcvt_high_f32_f16(lo))); \
            vst1q_f32(o + 8,  vaddq_f32(vld1q_f32(o + 8),  vcvt_f32_f16(vget_low_f16(hi)))); \
            vst1q_f32(o + 12, vaddq_f32(vld1q_f32(o + 12), vcvt_high_f32_f16(hi))); } while (0)
        HFLUSH(0, a00, a01); HFLUSH(1, a10, a11); HFLUSH(2, a20, a21); HFLUSH(3, a30, a31);
        HFLUSH(4, a40, a41); HFLUSH(5, a50, a51); HFLUSH(6, a60, a61); HFLUSH(7, a70, a71);
        #undef HFLUSH
    }
}

typedef struct { const __fp16 *xh; float *y; const uint16_t *w; const float *b; int T, K, O, stride; } lph_ctx_t;

static void lph_worker(int tid, int nt, void *vctx) {
    lph_ctx_t *c = (lph_ctx_t *)vctx;
    int P = (c->O + SILERO_NR - 1) / SILERO_NR;
    int p0 = (P * tid) / nt, p1 = (P * (tid + 1)) / nt;
    float acc[8][SILERO_NR];
    for (int p = p0; p < p1; p++) {
        int o0 = p * SILERO_NR, nw = c->O - o0 < SILERO_NR ? c->O - o0 : SILERO_NR;
        const __fp16 *wp = (const __fp16 *)(c->w + (size_t)p * c->K * SILERO_NR);
        for (int t = 0; t < c->T; t += 8) {
            int mr = c->T - t < 8 ? c->T - t : 8;
            lph_panel(c->xh + (size_t)t * c->stride, c->stride, c->K, wp, acc, mr);
            for (int i = 0; i < mr; i++) {
                float *yt = c->y + (size_t)(t + i) * c->O + o0;
                for (int j = 0; j < nw; j++) yt[j] = acc[i][j] + (c->b ? c->b[o0 + j] : 0.0f);
            }
        }
    }
}

/* One row (a step of a streaming transformer): the weights are used once, so expanding them to FP32 was most of the
 * work. Four k-steps have sums of their own, which keeps the pipes busy; FP16 sums are short, as in lph_panel. */
__attribute__((target("fullfp16")))
static void lph_row_worker(int tid, int nt, void *vctx) {
    lph_ctx_t *c = (lph_ctx_t *)vctx;
    int P = (c->O + SILERO_NR - 1) / SILERO_NR;
    const float16x8_t zero = vdupq_n_f16(0);
    for (int p = P * tid / nt; p < P * (tid + 1) / nt; p++) {
        const __fp16 *w = (const __fp16 *)(c->w + (size_t)p * c->K * SILERO_NR);
        float32x4_t s0 = vdupq_n_f32(0), s1 = s0, s2 = s0, s3 = s0;
        for (int kc = 0; kc < c->K; kc += XTTS_H_CHUNK * 4) {
            int end = c->K - kc < XTTS_H_CHUNK * 4 ? c->K : kc + XTTS_H_CHUNK * 4, k = kc;
            float16x8_t a0 = zero, a1 = zero, b0 = zero, b1 = zero, c0 = zero, c1 = zero, d0 = zero, d1 = zero;
            for (; k + 4 <= end; k += 4) {
                const __fp16 *q = w + (size_t)k * SILERO_NR;
                float16x4_t x = vld1_f16(c->xh + k);
                a0 = vfmaq_lane_f16(a0, vld1q_f16(q), x, 0);      a1 = vfmaq_lane_f16(a1, vld1q_f16(q + 8), x, 0);
                b0 = vfmaq_lane_f16(b0, vld1q_f16(q + 16), x, 1); b1 = vfmaq_lane_f16(b1, vld1q_f16(q + 24), x, 1);
                c0 = vfmaq_lane_f16(c0, vld1q_f16(q + 32), x, 2); c1 = vfmaq_lane_f16(c1, vld1q_f16(q + 40), x, 2);
                d0 = vfmaq_lane_f16(d0, vld1q_f16(q + 48), x, 3); d1 = vfmaq_lane_f16(d1, vld1q_f16(q + 56), x, 3);
            }
            for (; k < end; k++) {
                const __fp16 *q = w + (size_t)k * SILERO_NR;
                a0 = vfmaq_n_f16(a0, vld1q_f16(q), c->xh[k]); a1 = vfmaq_n_f16(a1, vld1q_f16(q + 8), c->xh[k]);
            }
            #define HADD(lo, hi) do { \
                s0 = vaddq_f32(s0, vcvt_f32_f16(vget_low_f16(lo))); s1 = vaddq_f32(s1, vcvt_high_f32_f16(lo)); \
                s2 = vaddq_f32(s2, vcvt_f32_f16(vget_low_f16(hi))); s3 = vaddq_f32(s3, vcvt_high_f32_f16(hi)); } while (0)
            HADD(a0, a1); HADD(b0, b1); HADD(c0, c1); HADD(d0, d1);
            #undef HADD
        }
        float out[SILERO_NR];
        vst1q_f32(out, s0); vst1q_f32(out + 4, s1); vst1q_f32(out + 8, s2); vst1q_f32(out + 12, s3);
        int o = p * SILERO_NR, n = c->O - o < SILERO_NR ? c->O - o : SILERO_NR;
        for (int j = 0; j < n; j++) c->y[o + j] = out[j] + (c->b ? c->b[o + j] : 0.0f);
    }
}

typedef struct { const float *x; __fp16 *xh; size_t n; } tohalf_ctx_t;
static void tohalf_worker(int tid, int nt, void *vctx) {
    tohalf_ctx_t *c = (tohalf_ctx_t *)vctx;
    size_t a = c->n * tid / nt, b = c->n * (tid + 1) / nt, i = a;
    for (; i + 8 <= b; i += 8)
        vst1q_f16(c->xh + i, vcombine_f16(vcvt_f16_f32(vld1q_f32(c->x + i)), vcvt_f16_f32(vld1q_f32(c->x + i + 4))));
    for (; i < b; i++) c->xh[i] = (__fp16)c->x[i];
}
#endif

static void lp_worker(int tid, int nt, void *vctx) {
    lp_ctx_t *c = (lp_ctx_t *)vctx;
    int P = (c->O + SILERO_NR - 1) / SILERO_NR;
    int p0 = (P * tid) / nt, p1 = (P * (tid + 1)) / nt;
    if (p0 >= p1) return;
#if defined(__ARM_NEON) && defined(__aarch64__)
    /* Single-frame decoding has no reuse for an expanded FP32 panel.
     * Convert in registers, keeping the original bias and FMA order. */
    if (c->T == 1 && c->O % SILERO_NR == 0) {
        for (int p = p0; p < p1; ++p) {
            int o = p * SILERO_NR;
            const uint16_t *w = c->w + (size_t)o * c->K;
            float32x4_t sum[4];
            for (int j = 0; j < 4; ++j)
                sum[j] = c->b ? vld1q_f32(c->b + o + 4*j) : vdupq_n_f32(0);
            for (int k = 0; k < c->K; ++k, w += SILERO_NR) {
                for (int j = 0; j < 4; ++j) {
                    float16x4_t h = vreinterpret_f16_u16(vld1_u16(w + 4*j));
                    sum[j] = vfmaq_n_f32(sum[j], vcvt_f32_f16(h), c->x[k]);
                }
            }
            for (int j = 0; j < 4; ++j) vst1q_f32(c->y + o + 4*j, sum[j]);
        }
        return;
    }
#endif
    float *wb = (float *)malloc((size_t)SILERO_KC * SILERO_NR * sizeof(float));
    if (!wb) return;
    const int TB = 64;
    float acc[4][SILERO_NR];
    for (int tb = 0; tb < c->T; tb += TB) {
        int te = tb + TB < c->T ? tb + TB : c->T;
        for (int p = p0; p < p1; p++) {
            int o0 = p * SILERO_NR, nw = c->O - o0 < SILERO_NR ? c->O - o0 : SILERO_NR;
            for (int kc = 0; kc < c->K; kc += SILERO_KC) {
                int kn = c->K - kc < SILERO_KC ? c->K - kc : SILERO_KC;
                dequant_row_f16(c->w + ((size_t)p * c->K + kc) * SILERO_NR, wb, kn * SILERO_NR);
                for (int t = tb; t < te; t += 4) {
                    int mr = te - t < 4 ? te - t : 4;
                    for (int i = 0; i < mr; i++) {
                        float *yt = c->y + (size_t)(t + i) * c->O + o0;
                        if (kc == 0) for (int j = 0; j < SILERO_NR; j++) acc[i][j] = (j < nw && c->b) ? c->b[o0 + j] : 0.0f;
                        else { for (int j = 0; j < nw; j++) acc[i][j] = yt[j]; for (int j = nw; j < SILERO_NR; j++) acc[i][j] = 0.0f; }
                    }
                    lp_tile(c->x + (size_t)t * c->K, c->K, kc, kn, wb, acc, mr);
                    for (int i = 0; i < mr; i++) memcpy(c->y + (size_t)(t + i) * c->O + o0, acc[i], (size_t)nw * sizeof(float));
                }
            }
        }
    }
    free(wb);
}

typedef struct {
    const float *x;
    int8_t *xq;
    float *xs;
    int T, In;
} quant_ctx_t;

static void quant_worker(int tid, int nt, void *vctx) {
    quant_ctx_t *q = (quant_ctx_t *)vctx;
    int t0 = (q->T * tid) / nt;
    int t1 = (q->T * (tid + 1)) / nt;
    for (int t = t0; t < t1; t++) {
        q->xs[t] = quantize_row_f32_i8(q->x + (size_t)t * q->In, q->xq + (size_t)t * q->In, q->In);
    }
}

static void linear_run_ex(silero_t *s, const float *x, float *y, tensor_t w, const float *b, int T, int use_i8_act) {
    int In = (int)w.cols, Out = (int)w.rows;
    size_t work = (size_t)T * In * Out;
    if (w.dtype == XTTS_DTYPE_F16P) {
#if defined(XTTS_SDOT)
        if (T == 1 && In <= 4096 && s->fp16_rows && xtts_has_fp16()) {
            __fp16 xh[4096];
            tohalf_ctx_t hc = { x, xh, (size_t)In };
            tohalf_worker(0, 1, &hc);
            lph_ctx_t ctx = { xh, y, (const uint16_t *)w.data, b, 1, In, Out, In };
            tpool_run_sized(&s->pool, lph_row_worker, &ctx, work);
            return;
        }
        /* Opt-out per engine (s->no_fp16_math) for layers that need FP32 sums. */
        if (T >= 8 && !s->no_fp16_math && xtts_has_fp16()) {
            __fp16 *xh = (__fp16 *)malloc((size_t)T * In * sizeof(__fp16));
            if (xh) {
                tohalf_ctx_t hc = { x, xh, (size_t)T * In };
                tpool_run_sized(&s->pool, tohalf_worker, &hc, (size_t)T * In * 8);
                lph_ctx_t ctx = { xh, y, (const uint16_t *)w.data, b, T, In, Out, In };
                tpool_run_sized(&s->pool, lph_worker, &ctx, work);
                free(xh);
                return;
            }
        }
#endif
        lp_ctx_t ctx = { x, y, (const uint16_t *)w.data, b, T, In, Out };
        tpool_run_sized(&s->pool, lp_worker, &ctx, work);
        return;
    }
    if (w.dtype == XTTS_DTYPE_Q8 && use_i8_act && In >= 64) {
        int8_t qbuf[4096]; float sbuf[1];
        int small = T == 1 && In <= 4096;
        int8_t *xq = small ? qbuf : (int8_t *)malloc((size_t)T * In);
        float  *xs = small ? sbuf : (float *)malloc((size_t)T * sizeof(float));
        quant_ctx_t qctx = { x, xq, xs, T, In };
        if (small) quant_worker(0, 1, &qctx); else tpool_run(&s->pool, quant_worker, &qctx);
        linear_ctx_t ctx = { x, xq, xs, y, w, b, T, In, Out };
        tpool_run_sized(&s->pool, linear_worker, &ctx, work);
        if (!small) { free(xs); free(xq); }
    } else {
        linear_ctx_t ctx = { x, NULL, NULL, y, w, b, T, In, Out };
        tpool_run_sized(&s->pool, linear_worker, &ctx, work);
    }
}

static void linear_run(silero_t *s, const float *x, float *y, tensor_t w, const float *b, int T) {
    linear_run_ex(s, x, y, w, b, T, 1);
}

static void conv1d_run(silero_t *s, const float *x, float *y, tensor_t w, const float *b, int T) {
    int Cin = (int)w.shape[1], K = (int)w.shape[2];
    if (K == 1) { linear_run(s, x, y, w, b, T); return; }
    int pad = K / 2;
    int col_dim = Cin * K;
    float *col = (float *)calloc((size_t)T * col_dim, sizeof(float));
    for (int t = 0; t < T; t++) {
        float *dst = col + (size_t)t * col_dim;
        for (int c = 0; c < Cin; c++) {
            float *dc = dst + (size_t)c * K;
            for (int k = 0; k < K; k++) {
                int ti = t + k - pad;
                if (ti >= 0 && ti < T) dc[k] = x[(size_t)ti * Cin + c];
            }
        }
    }
    linear_run(s, col, y, w, b, T);
    free(col);
}

/* Parallel Depthwise Conv1d + LayerNorm (fused per-frame range across threads) */
typedef struct {
    const float *x;
    float *y;
    const float *dw_w, *dw_b;
    const float *ln_w, *ln_b;
    int T, C, K;
    float eps;
} dw_ln_ctx_t;

static void dw_ln_worker(int tid, int nt, void *vctx) {
    dw_ln_ctx_t *p = (dw_ln_ctx_t *)vctx;
    int t0 = (p->T * tid) / nt;
    int t1 = (p->T * (tid + 1)) / nt;
    int T = p->T, C = p->C, K = p->K, pad = K / 2;
    for (int t = t0; t < t1; t++) {
        float *yt = p->y + (size_t)t * C;
        float mean = 0.0f;
        for (int c = 0; c < C; c++) {
            float sum = p->dw_b[c];
            const float *wc = p->dw_w + (size_t)c * K;
            for (int k = 0; k < K; k++) {
                int ti = t + k - pad;
                if (ti >= 0 && ti < T) sum += p->x[(size_t)ti * C + c] * wc[k];
            }
            yt[c] = sum;
            mean += sum;
        }
        mean /= (float)C;
        float var = 0.0f;
        for (int c = 0; c < C; c++) { float v = yt[c] - mean; var += v * v; }
        float inv = 1.0f / sqrtf(var / (float)C + p->eps);
        for (int c = 0; c < C; c++) yt[c] = (yt[c] - mean) * inv * p->ln_w[c] + p->ln_b[c];
    }
}

/* Parallel fast GELU: 0.5 * x * (1 + tanh(0.7978845608 * (x + 0.044715 * x^3)))
 * Fast rational tanh approximation accurate to ~1e-4, ~15x faster than erff on Cortex-A53. */
typedef struct { float *data; int n; } gelu_ctx_t;

static inline float fast_tanhf(float x) {
    if (x > 4.5f) return 1.0f;
    if (x < -4.5f) return -1.0f;
    float x2 = x * x;
    return x * (27.0f + x2) / (27.0f + 9.0f * x2);
}

static inline float erf_fast(float a) {
    float x = a < -4.0f ? -4.0f : (a > 4.0f ? 4.0f : a), x2 = x * x;
    float p = x2 * -2.72614225801306e-10f + 2.77068142495902e-08f;
    p = x2 * p + -2.10102402082508e-06f; p = x2 * p + -5.69250639462346e-05f;
    p = x2 * p + -7.34990630326855e-04f; p = x2 * p + -2.95459980854025e-03f;
    p = x2 * p + -1.60960333262415e-02f; p = x * p;
    float q = x2 * -1.45660718464996e-05f + -2.13374055278905e-04f;
    q = x2 * q + -1.68282697438203e-03f; q = x2 * q + -7.37332916720468e-03f;
    q = x2 * q + -1.42647390514189e-02f;
    return p / q;
}

/* Exact (erf) GELU as in the PyTorch model; erf by a rational approximation within ~1e-7. */
static void gelu_worker(int tid, int nt, void *vctx) {
    gelu_ctx_t *g = (gelu_ctx_t *)vctx;
    int i0 = (g->n * tid) / nt;
    int i1 = (g->n * (tid + 1)) / nt;
    float *d = g->data;
    int i = i0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    const float32x4_t lo = vdupq_n_f32(-4.0f), hi = vdupq_n_f32(4.0f), half = vdupq_n_f32(0.5f), one = vdupq_n_f32(1.0f);
    const float32x4_t r2 = vdupq_n_f32(0.70710678118654752f);
    for (; i + 4 <= i1; i += 4) {
        float32x4_t v = vld1q_f32(d + i);
        float32x4_t x = vminq_f32(vmaxq_f32(vmulq_f32(v, r2), lo), hi), x2 = vmulq_f32(x, x);
        float32x4_t p = vfmaq_f32(vdupq_n_f32(2.77068142495902e-08f), x2, vdupq_n_f32(-2.72614225801306e-10f));
        p = vfmaq_f32(vdupq_n_f32(-2.10102402082508e-06f), x2, p);
        p = vfmaq_f32(vdupq_n_f32(-5.69250639462346e-05f), x2, p);
        p = vfmaq_f32(vdupq_n_f32(-7.34990630326855e-04f), x2, p);
        p = vfmaq_f32(vdupq_n_f32(-2.95459980854025e-03f), x2, p);
        p = vfmaq_f32(vdupq_n_f32(-1.60960333262415e-02f), x2, p);
        p = vmulq_f32(x, p);
        float32x4_t q = vfmaq_f32(vdupq_n_f32(-2.13374055278905e-04f), x2, vdupq_n_f32(-1.45660718464996e-05f));
        q = vfmaq_f32(vdupq_n_f32(-1.68282697438203e-03f), x2, q);
        q = vfmaq_f32(vdupq_n_f32(-7.37332916720468e-03f), x2, q);
        q = vfmaq_f32(vdupq_n_f32(-1.42647390514189e-02f), x2, q);
        float32x4_t e = vdivq_f32(p, q);
        vst1q_f32(d + i, vmulq_f32(vmulq_f32(half, v), vaddq_f32(one, e)));
    }
#endif
    for (; i < i1; i++) d[i] = 0.5f * d[i] * (1.0f + erf_fast(d[i] * 0.70710678118654752f));
}

static void layernorm_f32(const float *x, float *y, const float *w, const float *b, int T, int D, float eps) {
    for (int t = 0; t < T; t++) {
        const float *xt = x + (size_t)t * D;
        float *yt = y + (size_t)t * D;
        float mean = 0.0f;
        for (int d = 0; d < D; d++) mean += xt[d];
        mean /= (float)D;
        float var = 0.0f;
        for (int d = 0; d < D; d++) { float v = xt[d] - mean; var += v * v; }
        float inv = 1.0f / sqrtf(var / (float)D + eps);
        for (int d = 0; d < D; d++) yt[d] = (xt[d] - mean) * inv * w[d] + b[d];
    }
}

/* Multi-Head Self-Attention (parallelized over query positions i) */
typedef struct {
    const float *qkv;
    float *ctx;
    int T, D, heads;
} mha_ctx_t;

static void mha_worker(int tid, int nt, void *vctx) {
    mha_ctx_t *m = (mha_ctx_t *)vctx;
    int T = m->T, D = m->D, heads = m->heads, hd = D / heads;
    float scale = 1.0f / sqrtf((float)hd);
    int i0 = (T * tid) / nt;
    int i1 = (T * (tid + 1)) / nt;
    float *scores = (float *)malloc((size_t)T * sizeof(float));
    for (int h = 0; h < heads; h++) {
        int hoff = h * hd;
        for (int i = i0; i < i1; i++) {
            const float *qi = m->qkv + (size_t)i * 3 * D + hoff;
            float maxs = -1e30f;
            for (int j = 0; j < T; j++) {
                const float *kj = m->qkv + (size_t)j * 3 * D + D + hoff;
                float sc = dot1_f32(qi, kj, hd) * scale;
                scores[j] = sc;
                if (sc > maxs) maxs = sc;
            }
            float sum = 0.0f;
            for (int j = 0; j < T; j++) { scores[j] = expf(scores[j] - maxs); sum += scores[j]; }
            float inv = 1.0f / sum;
            float *ci = m->ctx + (size_t)i * D + hoff;
            memset(ci, 0, (size_t)hd * sizeof(float));
            for (int j = 0; j < T; j++) {
                float p = scores[j] * inv;
                const float *vj = m->qkv + (size_t)j * 3 * D + 2 * D + hoff;
                int d = 0;
#if defined(__ARM_NEON) && defined(__aarch64__)
                float32x4_t vp = vdupq_n_f32(p);
                for (; d + 16 <= hd; d += 16) {
                    vst1q_f32(ci + d,      vfmaq_f32(vld1q_f32(ci + d),      vp, vld1q_f32(vj + d)));
                    vst1q_f32(ci + d + 4,  vfmaq_f32(vld1q_f32(ci + d + 4),  vp, vld1q_f32(vj + d + 4)));
                    vst1q_f32(ci + d + 8,  vfmaq_f32(vld1q_f32(ci + d + 8),  vp, vld1q_f32(vj + d + 8)));
                    vst1q_f32(ci + d + 12, vfmaq_f32(vld1q_f32(ci + d + 12), vp, vld1q_f32(vj + d + 12)));
                }
#endif
                for (; d < hd; d++) ci[d] += p * vj[d];
            }
        }
    }
    free(scores);
}

static void mha_run(silero_t *s, const float *x, float *y,
                    tensor_t in_w, const float *in_b,
                    tensor_t out_w, const float *out_b,
                    int T, int D, int heads) {
    float *qkv = (float *)malloc((size_t)T * 3 * D * sizeof(float));
    float *ctx = (float *)malloc((size_t)T * D * sizeof(float));
    linear_run(s, x, qkv, in_w, in_b, T);
    mha_ctx_t mc = { qkv, ctx, T, D, heads };
    tpool_run(&s->pool, mha_worker, &mc);
    linear_run(s, ctx, y, out_w, out_b, T);
    free(ctx); free(qkv);
}


typedef silero_t xtts_t;

#endif /* SKAZ_XTTS_CORE_H */
