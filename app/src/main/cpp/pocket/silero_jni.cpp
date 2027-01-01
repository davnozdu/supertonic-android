// JNI for the Skaz Silero C engine (silero/silero_engine.h on the shared XTTS core).
// Lives in libpockettts_jni.so next to the Shtorm C engine, so both use one native library.
#include <jni.h>
#include <new>
#include "silero/silero_engine.h"

namespace {
struct SileroHandle { silero_t s; };
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_brahmadeo_supertonic_tts_silero_NativeSilero_nativeOpen(JNIEnv* env, jobject, jstring path, jint threads) {
    const char* p = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    if (!p) return 0;
    auto* h = new (std::nothrow) SileroHandle();
    int ok = h && silero_open(&h->s, p, threads) == 0;
    env->ReleaseStringUTFChars(path, p);
    if (!ok) { delete h; return 0; }
    if (silero_validate(&h->s) != 0) { silero_close(&h->s); delete h; return 0; }
    return reinterpret_cast<jlong>(h);
}

// Returns 48 kHz float PCM, an empty array for no audio, null on error.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_brahmadeo_supertonic_tts_silero_NativeSilero_nativeSynthesize(JNIEnv* env, jobject, jlong handle,
        jintArray ids, jintArray types, jint speaker, jfloat rate, jintArray durIdx, jintArray durVal) {
    auto* h = reinterpret_cast<SileroHandle*>(handle);
    if (!h || !ids || !types || !durIdx || !durVal) return nullptr;
    jsize n = env->GetArrayLength(ids), nd = env->GetArrayLength(durIdx);
    if (env->GetArrayLength(types) != n || env->GetArrayLength(durVal) != nd) return nullptr;
    jint* pi = env->GetIntArrayElements(ids, nullptr);
    jint* pt = env->GetIntArrayElements(types, nullptr);
    jint* pdi = env->GetIntArrayElements(durIdx, nullptr);
    jint* pdv = env->GetIntArrayElements(durVal, nullptr);
    float* pcm = nullptr;
    int count = (pi && pt && pdi && pdv)
        ? silero_synthesize_ex(&h->s, reinterpret_cast<const int32_t*>(pi), reinterpret_cast<const int32_t*>(pt), n, speaker, rate,
                               reinterpret_cast<const int32_t*>(pdi), reinterpret_cast<const int32_t*>(pdv), nd, nullptr, &pcm)
        : -1;
    if (pi) env->ReleaseIntArrayElements(ids, pi, JNI_ABORT);
    if (pt) env->ReleaseIntArrayElements(types, pt, JNI_ABORT);
    if (pdi) env->ReleaseIntArrayElements(durIdx, pdi, JNI_ABORT);
    if (pdv) env->ReleaseIntArrayElements(durVal, pdv, JNI_ABORT);
    if (count < 0) { free(pcm); return nullptr; }
    jfloatArray out = env->NewFloatArray(count);
    if (out && count > 0) env->SetFloatArrayRegion(out, 0, count, pcm);
    free(pcm);
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_brahmadeo_supertonic_tts_silero_NativeSilero_nativeClose(JNIEnv*, jobject, jlong handle) {
    auto* h = reinterpret_cast<SileroHandle*>(handle);
    if (!h) return;
    silero_close(&h->s);
    delete h;
}
