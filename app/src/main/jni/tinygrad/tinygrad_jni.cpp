#include <jni.h>
#include <android/log.h>
#include <chrono>
#include <string>
#include <vector>

#include "tinygrad_cl_runner.h"

#define JNI_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "GatenOcr", __VA_ARGS__)
#define JNI_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "GatenOcr", __VA_ARGS__)

namespace {

std::string FromJString(JNIEnv* env, jstring s) {
  if (!s) return {};
  const char* utf = env->GetStringUTFChars(s, nullptr);
  if (!utf) return {};
  std::string out(utf);
  env->ReleaseStringUTFChars(s, utf);
  return out;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_gaten_app_ocr_TinygradClBridge_nativeCreate(JNIEnv*, jclass) {
  auto* runner = new tinygrad_cl::Runner();
  return reinterpret_cast<jlong>(runner);
}

JNIEXPORT jstring JNICALL
Java_com_gaten_app_ocr_TinygradClBridge_nativeInit(
    JNIEnv* env, jclass, jlong handle, jstring model_dir_j, jstring cache_dir_j) {
  auto* runner = reinterpret_cast<tinygrad_cl::Runner*>(handle);
  if (!runner) return env->NewStringUTF("Null native handle");
  std::string model_dir = FromJString(env, model_dir_j);
  std::string cache_dir = FromJString(env, cache_dir_j);
  std::string err;
  if (!runner->Init(model_dir, cache_dir, &err)) {
    JNI_LOGW("tinygrad-cl init failed: %s", err.c_str());
    return env->NewStringUTF(err.c_str());
  }
  return nullptr;
}

JNIEXPORT jstring JNICALL
Java_com_gaten_app_ocr_TinygradClBridge_nativeDeviceInfo(JNIEnv* env, jclass, jlong handle) {
  auto* runner = reinterpret_cast<tinygrad_cl::Runner*>(handle);
  if (!runner) return env->NewStringUTF("");
  return env->NewStringUTF(runner->DeviceInfo().c_str());
}

JNIEXPORT jintArray JNICALL
Java_com_gaten_app_ocr_TinygradClBridge_nativeRecognize(
    JNIEnv* env, jclass, jlong handle, jfloatArray input_arr, jint src_width) {
  auto* runner = reinterpret_cast<tinygrad_cl::Runner*>(handle);
  if (!runner || !input_arr || src_width <= 0) return nullptr;

  jsize len = env->GetArrayLength(input_arr);
  if (len < 3 * 48 * src_width) return nullptr;

  jfloat* ptr = env->GetFloatArrayElements(input_arr, nullptr);
  if (!ptr) return nullptr;

  std::vector<int32_t> tokens;
  tinygrad_cl::RunStats st;
  std::string err;
  bool ok = runner->RunFloat32(ptr, static_cast<int>(src_width), tokens, &st, &err);
  env->ReleaseFloatArrayElements(input_arr, ptr, JNI_ABORT);

  if (!ok) {
    JNI_LOGW("tinygrad-cl run failed: %s", err.c_str());
    return nullptr;
  }

  JNI_LOGI("tinygrad-cl timing: srcW=%d bktW=%d steps=%d upload=%.2fms enq=%.2fms gpu=%.2fms total=%.2fms",
           static_cast<int>(src_width), st.bucket_width, st.steps,
           st.upload_ms, st.enqueue_ms, st.gpu_ms,
           st.upload_ms + st.enqueue_ms + st.gpu_ms);

  jintArray out = env->NewIntArray(static_cast<jsize>(tokens.size()));
  if (!out) return nullptr;
  env->SetIntArrayRegion(out, 0, static_cast<jsize>(tokens.size()),
                         reinterpret_cast<const jint*>(tokens.data()));
  return out;
}

JNIEXPORT void JNICALL
Java_com_gaten_app_ocr_TinygradClBridge_nativeDestroy(JNIEnv*, jclass, jlong handle) {
  auto* runner = reinterpret_cast<tinygrad_cl::Runner*>(handle);
  delete runner;
}

}  // extern "C"
