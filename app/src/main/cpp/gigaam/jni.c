/* GigaAM v4: одна фраза → номера токенов. Текст по словарю собирает Kotlin (asr/GigaAm.kt). */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "gigaam.h"

#define J(name) Java_com_brahmadeo_supertonic_tts_asr_NativeGigaAm_##name

/* Файл отображается в память: fd можно закрыть сразу после вызова. */
JNIEXPORT jlong JNICALL J(open)(JNIEnv *env, jobject self, jint fd, jint threads) {
    (void)env; (void)self;
    char err[256] = "";
    return (jlong)(intptr_t)gigaam_open_fd(fd, "", threads, err, sizeof err);
}

/* 16 кГц моно, −1…1. null — ошибка. */
JNIEXPORT jintArray JNICALL J(hear)(JNIEnv *env, jobject self, jlong h, jfloatArray pcm) {
    (void)self;
    jsize n = (*env)->GetArrayLength(env, pcm);
    int cap = n / 640 * 10 + 64, count = -1; /* кадр 40 мс, до десяти токенов */
    float *x = malloc(((size_t)n + 1) * sizeof *x);
    int *ids = malloc((size_t)cap * sizeof *ids);
    if (x && ids && h) {
        (*env)->GetFloatArrayRegion(env, pcm, 0, n, x);
        count = gigaam_transcribe((gigaam *)(intptr_t)h, x, (size_t)n, 10, ids, cap);
    }
    jintArray out = count < 0 ? NULL : (*env)->NewIntArray(env, count);
    if (out) (*env)->SetIntArrayRegion(env, out, 0, count, (const jint *)ids);
    free(x); free(ids);
    return out;
}

JNIEXPORT void JNICALL J(close)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    if (h) gigaam_close((gigaam *)(intptr_t)h);
}
