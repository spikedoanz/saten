#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace tinygrad_cl {

struct RunStats {
  double upload_ms = 0.0;
  double enqueue_ms = 0.0;
  double gpu_ms = 0.0;
  double readback_ms = 0.0;
  int bucket_width = 0;
  int steps = 0;
};

class Runner {
 public:
  Runner();
  ~Runner();

  Runner(const Runner&) = delete;
  Runner& operator=(const Runner&) = delete;

  // Loads model.tgcl + weights.bin from model_dir, compiles OpenCL kernels on
  // the Adreno GPU (caching compiled binaries in cache_dir for instant warm load).
  bool Init(const std::string& model_dir, const std::string& cache_dir, std::string* err_out = nullptr);

  void Release();
  bool IsInitialized() const;
  std::string DeviceInfo() const;
  std::vector<int> SupportedWidths() const;

  // Runs one recognition pass on planar BGR float32 input [3, 48, src_width].
  // Automatically selects the smallest compiled bucket >= src_width, converts
  // to FP16 (zero-padding columns [src_width .. bucket_width)), runs tinygrad's
  // compiled OpenCL schedule on GPU (including fused argmax), and writes
  // out_tokens (length = bucket.steps).
  bool RunFloat32(const float* planar_bgr, int src_width,
                  std::vector<int32_t>& out_tokens,
                  RunStats* stats = nullptr,
                  std::string* err_out = nullptr);

 private:
  struct Impl;
  Impl* impl_;
};

}  // namespace tinygrad_cl
