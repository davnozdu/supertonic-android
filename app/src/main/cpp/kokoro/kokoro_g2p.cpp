#include <jni.h>
#include <espeak-ng/speak_lib.h>
#include <mutex>
#include <string>
#include "foreign_phonemes.h"

static std::mutex guard;
static bool ready = false;
static std::string dataPath;   // what Kokoro asked for
static std::string openPath;   // what eSpeak has open now
static std::string openVoice;

// eSpeak keeps one data folder and one voice per process: Kokoro (Russian) and Piper (other languages) take turns.
static bool use(const std::string &path, const std::string &voice) {
    if (openPath != path) {
        if (!openPath.empty()) espeak_Terminate();
        openPath.clear(); openVoice.clear();
        if (espeak_Initialize(AUDIO_OUTPUT_SYNCHRONOUS, 0, path.c_str(), espeakINITIALIZE_DONT_EXIT) <= 0) return false;
        openPath = path;
    }
    if (openVoice != voice) {
        openVoice.clear();
        if (espeak_SetVoiceByName(voice.c_str()) != EE_OK) return false;
        openVoice = voice;
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_brahmadeo_supertonic_tts_kokoro_KokoroPhonemizer_initialize(JNIEnv *env, jobject, jstring path) {
    std::lock_guard<std::mutex> lock(guard);
    const char *bytes = env->GetStringUTFChars(path, nullptr);
    if (!bytes) return false;
    std::string next(bytes);
    env->ReleaseStringUTFChars(path, bytes);
    ready = use(next, "ru");
    dataPath = next;
    return ready;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_brahmadeo_supertonic_tts_kokoro_KokoroPhonemizer_phonemes(JNIEnv *env, jobject, jstring text) {
    std::lock_guard<std::mutex> lock(guard);
    if (!ready || !use(dataPath, "ru")) { env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Kokoro phonemizer not initialized"); return nullptr; }
    const char *bytes = env->GetStringUTFChars(text, nullptr);
    if (!bytes) return nullptr;
    std::string input(bytes);
    env->ReleaseStringUTFChars(text, bytes);
    const void *cursor = input.c_str();
    std::string output;
    size_t clauses = 0;
    while (cursor && *static_cast<const char *>(cursor) && clauses++ < 1024) {
        const void *before = cursor;
        const char *ipa = espeak_TextToPhonemes(&cursor, espeakCHARS_UTF8, espeakPHONEMES_IPA | espeakPHONEMES_TIE | ('^' << 8));
        if (ipa && *ipa) { if (!output.empty()) output += ' '; output += ipa; }
        if (cursor == before) break;
    }
    return env->NewStringUTF(output.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_brahmadeo_supertonic_tts_kokoro_KokoroPhonemizer_foreign(JNIEnv *env, jobject, jstring path, jstring voice, jstring text) {
    std::lock_guard<std::mutex> lock(guard);
    const auto read = [env](jstring value) {
        const char *bytes = env->GetStringUTFChars(value, nullptr);
        std::string result(bytes ? bytes : "");
        if (bytes) env->ReleaseStringUTFChars(value, bytes);
        return result;
    };
    if (!use(read(path), read(voice))) { env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "eSpeak voice is not available"); return nullptr; }
    return env->NewStringUTF(foreign_phonemes(read(text)).c_str());
}
