#include <jni.h>
#include <cmath>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include "source_separation_api.h"

namespace {
void Fail(JNIEnv *env, const char *message) {
  env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}

std::string Utf8(JNIEnv *env, jstring value) {
  const char *chars = env->GetStringUTFChars(value, nullptr);
  if (!chars) throw std::runtime_error("无法读取模型路径");
  std::string result(chars);
  env->ReleaseStringUTFChars(value, chars);
  return result;
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_music2ktv_data_vocal_SherpaSeparator_create(
    JNIEnv *env, jobject, jstring vocals, jstring accompaniment, jint threads) {
  try {
    const auto vocal_path = Utf8(env, vocals);
    const auto accompaniment_path = Utf8(env, accompaniment);
    SherpaOnnxOfflineSourceSeparationConfig config{};
    config.model.spleeter.vocals = vocal_path.c_str();
    config.model.spleeter.accompaniment = accompaniment_path.c_str();
    config.model.num_threads = threads;
    config.model.provider = "cpu";
    auto *separator = SherpaOnnxCreateOfflineSourceSeparation(&config);
    if (!separator) throw std::runtime_error("Spleeter 模型初始化失败");
    return reinterpret_cast<jlong>(separator);
  } catch (const std::exception &error) {
    if (!env->ExceptionCheck()) Fail(env, error.what());
    return 0;
  }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_music2ktv_data_vocal_SherpaSeparator_process(
    JNIEnv *env, jobject, jlong handle, jfloatArray left, jfloatArray right) {
  try {
    const auto n = env->GetArrayLength(left);
    std::vector<float> l(n), r(n);
    env->GetFloatArrayRegion(left, 0, n, l.data());
    env->GetFloatArrayRegion(right, 0, n, r.data());
    if (env->ExceptionCheck()) return nullptr;
    const float *input[] = {l.data(), r.data()};
    auto *separator = reinterpret_cast<const SherpaOnnxOfflineSourceSeparation *>(handle);
    auto output = std::unique_ptr<const SherpaOnnxSourceSeparationOutput,
        decltype(&SherpaOnnxDestroySourceSeparationOutput)>(
        SherpaOnnxOfflineSourceSeparationProcess(separator, input, 2, n, 44100),
        SherpaOnnxDestroySourceSeparationOutput);
    if (!output || !output->stems || output->num_stems != 2 || output->sample_rate != 44100)
      throw std::runtime_error("Spleeter 返回了无效分轨");
    const auto &stem = output->stems[1];  // Spleeter 固定顺序：vocals、accompaniment。
    if (stem.num_channels != 2 || stem.n <= 0 || stem.n > n || !stem.samples ||
        !stem.samples[0] || !stem.samples[1])
      throw std::runtime_error("Spleeter 分轨长度或声道无效");
    auto result = env->NewObjectArray(2, env->FindClass("[F"), nullptr);
    if (!result) return nullptr;
    for (int c = 0; c < 2; ++c) {
      for (int i = 0; i < stem.n; ++i)
        if (!std::isfinite(stem.samples[c][i]))
          throw std::runtime_error("Spleeter 分轨包含非有限采样");
      auto samples = env->NewFloatArray(stem.n);
      if (!samples) return nullptr;
      env->SetFloatArrayRegion(samples, 0, stem.n, stem.samples[c]);
      env->SetObjectArrayElement(result, c, samples);
      env->DeleteLocalRef(samples);
    }
    return result;
  } catch (const std::exception &error) {
    if (!env->ExceptionCheck()) Fail(env, error.what());
    return nullptr;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_com_music2ktv_data_vocal_SherpaSeparator_destroy(
    JNIEnv *, jobject, jlong handle) {
  SherpaOnnxDestroyOfflineSourceSeparation(
      reinterpret_cast<const SherpaOnnxOfflineSourceSeparation *>(handle));
}
