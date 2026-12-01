#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include "spatial.h"

#define FN(name) Java_com_brahmadeo_supertonic_tts_spatial_SteamAudio_##name

JNIEXPORT jlong JNICALL FN(voiceCreate)(JNIEnv* env, jclass c, jint rate) { return (jlong) (intptr_t) voice_create(rate); }
JNIEXPORT void JNICALL FN(voiceProcess)(JNIEnv* env, jclass c, jlong h, jfloatArray in, jint n, jint speaker, jfloat angle, jfloat elevation, jfloat meters, jfloat room, jint kind, jfloatArray out) {
    if (!h || !in || !out || n < 0 || n > (*env)->GetArrayLength(env, in) || n > (*env)->GetArrayLength(env, out) / 2) return;
    jfloat* i = (*env)->GetFloatArrayElements(env, in, NULL);
    if (!i) return;
    jfloat* o = (*env)->GetFloatArrayElements(env, out, NULL);
    if (!o) { (*env)->ReleaseFloatArrayElements(env, in, i, JNI_ABORT); return; }
    voice_process((Voice*) (intptr_t) h, i, n, speaker, angle, elevation, meters, room, kind, o);
    (*env)->ReleaseFloatArrayElements(env, out, o, 0);
    (*env)->ReleaseFloatArrayElements(env, in, i, JNI_ABORT);
}
JNIEXPORT void JNICALL FN(voiceRelease)(JNIEnv* env, jclass c, jlong h) { voice_release((Voice*) (intptr_t) h); }
JNIEXPORT void JNICALL FN(voiceRestart)(JNIEnv* env, jclass c, jlong h) { voice_restart((Voice*) (intptr_t) h); }
JNIEXPORT jlong JNICALL FN(bedCreate)(JNIEnv* env, jclass c, jint rate, jboolean music, jint depth) { return (jlong) (intptr_t) bed_create(rate, music, depth); }
JNIEXPORT void JNICALL FN(bedProcess)(JNIEnv* env, jclass c, jlong h, jfloatArray in, jint n, jfloatArray out) {
    if (!h || !in || !out || n < 0 || n > (*env)->GetArrayLength(env, in) / 2 || n > (*env)->GetArrayLength(env, out) / 2) return;
    jfloat* i = (*env)->GetFloatArrayElements(env, in, NULL);
    if (!i) return;
    jfloat* o = (*env)->GetFloatArrayElements(env, out, NULL);
    if (!o) { (*env)->ReleaseFloatArrayElements(env, in, i, JNI_ABORT); return; }
    bed_process((Bed*) (intptr_t) h, i, n, o);
    (*env)->ReleaseFloatArrayElements(env, out, o, 0);
    (*env)->ReleaseFloatArrayElements(env, in, i, JNI_ABORT);
}
JNIEXPORT void JNICALL FN(bedRelease)(JNIEnv* env, jclass c, jlong h) { bed_release((Bed*) (intptr_t) h); }
JNIEXPORT void JNICALL FN(bedRestart)(JNIEnv* env, jclass c, jlong h) { bed_restart((Bed*) (intptr_t) h); }
JNIEXPORT void JNICALL FN(setHrtf)(JNIEnv* env, jclass c, jstring path) {
    const char* p = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
    spatial_set_hrtf(p);
    if (p) (*env)->ReleaseStringUTFChars(env, path, p);
}
