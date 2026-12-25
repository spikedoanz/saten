#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace tinygrad_cl {

struct RunStats {
  double prep_ms = 0.0;
  double upload_ms = 0.0;
  double enqueue_ms = 0.0;
  double gpu_ms = 0.0;
  double readback_ms = 0.0;
  int bucket_width = 0;
  int steps = 0;
};

struct StripItem {
  int left = 0;
  int top = 0;
  int right = 0;
  int bottom = 0;
  int dst_x = 0;      // Starting X offset in the 48px-tall strip
  int dst_w = 0;      // Resized width of this line in the strip
  bool rotated = false; // 90 deg CCW rotation for vertical tategaki lines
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
  bool RunFloat32(const float* planar_bgr, int src_width,
                  std::vector<int32_t>& out_tokens,
                  RunStats* stats = nullptr,
                  std::string* err_out = nullptr);

  // Zero-copy native preprocess + strip-pack directly from locked RGBA_8888 Bitmap pixels:
  // bilinear-resizes one or more crops into a single [3, 48, bucket_width] FP16/FP32 strip
  // (with 0.0 mid-grey padding in gaps & tail), runs one GPU pass, and writes out_tokens.
  bool RunRgbaStrip(const uint8_t* rgba_pixels, int img_w, int img_h, int row_stride_bytes,
                    const std::vector<StripItem>& items, int strip_width,
                    std::vector<int32_t>& out_tokens,
                    RunStats* stats = nullptr,
                    std::string* err_out = nullptr);

 private:
  struct Impl;
  Impl* impl_;
};

}  // namespace tinygrad_cl
