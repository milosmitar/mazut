// jni_separator.cpp — jedini JNI prelaz u razdvajanju.
//
// Ceo pipeline je u C++, pa se granica prelazi tacno jednom po pesmi, plus
// po jedan povratni poziv na svaki flush (nekoliko po segmentu, ~180 za pesmu).
// Kroz Java ORT API bi spec_out (66 MB) i time_out (16 MB) presli granicu po
// segmentu — 30× za pesmu od 3.5 min.
//
// Audio ulazi kao DIREKTNI ByteBuffer, pa se ne kopira. Isto i izlaz: baferi
// pipeline-a se Kotlinu daju kao NewDirectByteBuffer bez kopiranja.

#include <jni.h>

#include <android/log.h>

#include <chrono>
#include <string>
#include <vector>

#include "ort_inference.h"
#include "pipeline.h"
#include "resampler.h"

#define LOG_TAG "MazutNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

double nowMs() {
    return std::chrono::duration<double, std::milli>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// Meri koliko odlazi na inferenciju, da se moze odvojiti od DSP-a i upisa.
// Isti razlog kao `profil/segment` na iOS-u: bez razbijanja po fazama se
// optimizuje naslepo.
class TimedInference : public mazut::Inference {
public:
    explicit TimedInference(mazut::OrtInference& ort) : ort_(ort) {}

    bool run(const float* mag, const float* mix, float* so, float* to) override {
        if (!ort_.run(mag, mix, so, to)) return false;
        ms_ += ort_.lastRunMs();
        ++calls_;
        return true;
    }

    double ms() const { return ms_; }
    int calls() const { return calls_; }

private:
    mazut::OrtInference& ort_;
    double ms_ = 0.0;
    int calls_ = 0;
};

// Prosledjuje gotove semplove u Kotlin StemSink.
class JniSink : public mazut::StemSink {
public:
    JniSink(JNIEnv* env, jobject sink) : env_(env), sink_(sink) {
        jclass cls = env->GetObjectClass(sink);
        mid_ = env->GetMethodID(cls, "write", "(ILjava/nio/ByteBuffer;Ljava/nio/ByteBuffer;I)Z");
        env->DeleteLocalRef(cls);
    }

    double ms() const { return ms_; }
    long frames() const { return frames_; }

    bool write(int stem, const float* left, const float* right, int count) override {
        if (mid_ == nullptr) return false;
        const double t0 = nowMs();
        // Baferi vaze samo za trajanje poziva — Kotlin strana mora da ih
        // potrosi odmah, bez cuvanja reference.
        jobject lb = env_->NewDirectByteBuffer(const_cast<float*>(left),
                                               static_cast<jlong>(count) * 4);
        jobject rb = env_->NewDirectByteBuffer(const_cast<float*>(right),
                                               static_cast<jlong>(count) * 4);
        const jboolean ok = env_->CallBooleanMethod(sink_, mid_, stem, lb, rb, count);
        env_->DeleteLocalRef(lb);
        env_->DeleteLocalRef(rb);
        ms_ += nowMs() - t0;
        frames_ += count;
        if (env_->ExceptionCheck()) {
            env_->ExceptionDescribe();
            env_->ExceptionClear();
            return false;
        }
        return ok == JNI_TRUE;
    }

private:
    JNIEnv* env_;
    jobject sink_;
    jmethodID mid_ = nullptr;
    double ms_ = 0.0;
    long frames_ = 0;
};

std::string progressCall(JNIEnv* env, jobject progress, jmethodID mid, double f) {
    if (progress == nullptr || mid == nullptr) return {};
    env->CallVoidMethod(progress, mid, static_cast<jdouble>(f));
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return "the progress callback threw an exception";
    }
    return {};
}

jstring err(JNIEnv* env, const std::string& msg) {
    LOGE("%s", msg.c_str());
    return env->NewStringUTF(msg.c_str());
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_tarmi_mazut_NativeSeparator_nativeOpen(JNIEnv* env, jobject,
                                                                        jstring modelPath,
                                                                        jint threads,
                                                                        jboolean spin) {
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    auto* ort = new mazut::OrtInference();
    const bool ok = ort->open(path, threads, spin == JNI_TRUE);
    env->ReleaseStringUTFChars(modelPath, path);
    if (!ok) {
        LOGE("nativeOpen: %s", ort->lastError().c_str());
        delete ort;
        return 0;
    }
    LOGI("model ucitan, niti: %d, spin: %d", threads, spin == JNI_TRUE);
    return reinterpret_cast<jlong>(ort);
}

JNIEXPORT jstring JNICALL Java_com_tarmi_mazut_NativeSeparator_nativeLastError(JNIEnv* env, jobject,
                                                                               jlong handle) {
    if (handle == 0) return env->NewStringUTF("model not loaded");
    auto* ort = reinterpret_cast<mazut::OrtInference*>(handle);
    return env->NewStringUTF(ort->lastError().c_str());
}

JNIEXPORT void JNICALL Java_com_tarmi_mazut_NativeSeparator_nativeClose(JNIEnv*, jobject,
                                                                        jlong handle) {
    delete reinterpret_cast<mazut::OrtInference*>(handle);
}

JNIEXPORT jint JNICALL Java_com_tarmi_mazut_NativeSeparator_nativeSampleRate(JNIEnv*, jobject) {
    return mazut::DemucsParams::kSampleRate;
}

// Vraca null kad je sve proslo, inace poruku greske.
JNIEXPORT jstring JNICALL Java_com_tarmi_mazut_NativeSeparator_nativeSeparate(
    JNIEnv* env, jobject, jlong handle, jobject leftBuf, jobject rightBuf, jint frames,
    jint inputRate, jobject sink, jobject progress) {
    if (handle == 0) return err(env, "model not loaded");
    if (frames <= 0) return err(env, "no samples");

    auto* ort = reinterpret_cast<mazut::OrtInference*>(handle);
    const auto* left = static_cast<const float*>(env->GetDirectBufferAddress(leftBuf));
    const auto* right = static_cast<const float*>(env->GetDirectBufferAddress(rightBuf));
    if (left == nullptr || right == nullptr)
        return err(env, "audio buffers are not direct ByteBuffers");

    jmethodID progressMid = nullptr;
    if (progress != nullptr) {
        jclass cls = env->GetObjectClass(progress);
        progressMid = env->GetMethodID(cls, "onProgress", "(D)V");
        env->DeleteLocalRef(cls);
    }

    // Presempliranje na 44100 — model ne radi ni na cemu drugom. Prolaz kroz
    // ovo je besplatan kad je ulaz vec 44100 (passthrough).
    const double tStart = nowMs();
    const int target = mazut::DemucsParams::kSampleRate;
    double resampleMs = 0.0;
    std::vector<float> rsL, rsR;
    const float* mixL = left;
    const float* mixR = right;
    int total = frames;
    if (inputRate != target) {
        const double t0 = nowMs();
        mazut::Resampler rs(inputRate, target);
        LOGI("presempliram %d → %d Hz (%d faza, %d koeficijenata)", inputRate, target,
             rs.phases(), rs.taps());
        rsL = rs.process(left, static_cast<size_t>(frames));
        rsR = rs.process(right, static_cast<size_t>(frames));
        mixL = rsL.data();
        mixR = rsR.data();
        total = static_cast<int>(rsL.size());
        resampleMs = nowMs() - t0;
    }

    JniSink jniSink(env, sink);
    TimedInference timed(*ort);
    mazut::Separator sep(timed);

    std::string progressError;
    const bool ok = sep.run(mixL, mixR, total, jniSink, [&](double f) {
        if (progressError.empty()) progressError = progressCall(env, progress, progressMid, f);
    });

    // progressError se mora proveriti i kad je run() uspeo: pipeline nema nacin
    // da se prekine iz povratnog poziva, pa bi izuzetak iz Kotlina inace ostao
    // samo kao linija u logcat-u, a nativeSeparate bi vratio uspeh.
    if (ok && !progressError.empty()) return err(env, progressError);

    if (!ok) {
        // Prazan ORT error znaci da inferencija nije ta koja je pukla nego
        // upis u Kotlin sink (ili povratni poziv za napredak).
        const std::string& e = ort->lastError();
        if (!e.empty()) return err(env, "inference: " + e);
        if (!progressError.empty()) return err(env, progressError);
        return err(env, "stem writing returned false");
    }

    const double wall = nowMs() - tStart;
    const double infer = timed.ms();
    const double sinkMs = jniSink.ms();
    const double rest = wall - infer - sinkMs - resampleMs;
    const int segs = timed.calls();
    LOGI("profil: %d segmenata, ukupno %.0f s", segs, wall / 1000.0);
    LOGI("  inferencija    %6.0f s  (%4.1f %%)  %5.0f ms/segment", infer / 1000.0,
         100.0 * infer / wall, segs > 0 ? infer / segs : 0.0);
    LOGI("  upis stem-ova  %6.0f s  (%4.1f %%)  %5.0f ms/segment", sinkMs / 1000.0,
         100.0 * sinkMs / wall, segs > 0 ? sinkMs / segs : 0.0);
    LOGI("  DSP + ostalo   %6.0f s  (%4.1f %%)  %5.0f ms/segment", rest / 1000.0,
         100.0 * rest / wall, segs > 0 ? rest / segs : 0.0);
    LOGI("  presempliranje %6.0f s  (%4.1f %%)", resampleMs / 1000.0, 100.0 * resampleMs / wall);
    return nullptr;
}

}  // extern "C"
