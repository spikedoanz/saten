#include "tinygrad_cl_runner.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <unordered_set>

#if defined(__ANDROID__)
#include <android/log.h>
#define TG_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "TinygradCL", __VA_ARGS__)
#define TG_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "TinygradCL", __VA_ARGS__)
#else
#define TG_LOGI(...) do { std::fprintf(stderr, "[TinygradCL] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define TG_LOGE(...) do { std::fprintf(stderr, "[TinygradCL ERROR] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace tinygrad_cl {

namespace {

using cl_int = int32_t;
using cl_uint = uint32_t;
using cl_ulong = uint64_t;
using cl_bool = cl_uint;
using cl_bitfield = cl_ulong;
using cl_device_type = cl_bitfield;
using cl_mem_flags = cl_bitfield;
using cl_command_queue_properties = cl_bitfield;
using cl_device_info = cl_uint;
using cl_program_info = cl_uint;
using cl_program_build_info = cl_uint;
using cl_mem_object_type = cl_uint;

using cl_platform_id = void*;
using cl_device_id = void*;
using cl_context = void*;
using cl_command_queue = void*;
using cl_mem = void*;
using cl_program = void*;
using cl_kernel = void*;
using cl_event = void*;
using cl_context_properties = intptr_t;

struct cl_image_format {
  cl_uint image_channel_order;
  cl_uint image_channel_data_type;
};

struct cl_image_desc {
  cl_mem_object_type image_type;
  size_t image_width;
  size_t image_height;
  size_t image_depth;
  size_t image_array_size;
  size_t image_row_pitch;
  size_t image_slice_pitch;
  cl_uint num_mip_levels;
  cl_uint num_samples;
  cl_mem buffer;
};
#if defined(__LP64__)
static_assert(sizeof(cl_image_desc) == 72, "cl_image_desc ABI mismatch on 64-bit");
#endif

constexpr cl_int CL_SUCCESS = 0;
constexpr cl_bool CL_FALSE = 0;
constexpr cl_bool CL_TRUE = 1;
constexpr cl_device_type CL_DEVICE_TYPE_DEFAULT = (1 << 0);
constexpr cl_device_type CL_DEVICE_TYPE_GPU = (1 << 2);
constexpr cl_mem_flags CL_MEM_READ_WRITE = (1 << 0);
constexpr cl_mem_flags CL_MEM_COPY_HOST_PTR = (1 << 5);
constexpr cl_device_info CL_DEVICE_NAME = 0x102B;
constexpr cl_device_info CL_DRIVER_VERSION = 0x102D;
constexpr cl_program_info CL_PROGRAM_BINARY_SIZES = 0x1165;
constexpr cl_program_info CL_PROGRAM_BINARIES = 0x1166;
constexpr cl_program_build_info CL_PROGRAM_BUILD_LOG = 0x1183;

constexpr cl_uint CL_RGBA = 0x10B5;
constexpr cl_uint CL_HALF_FLOAT = 0x10DD;
constexpr cl_uint CL_FLOAT = 0x10DE;
constexpr cl_mem_object_type CL_MEM_OBJECT_IMAGE2D = 0x10F1;

// Qualcomm Adreno performance hint extension (cl_qcom_perf_hint)
constexpr cl_context_properties CL_CONTEXT_PERF_HINT_QCOM = 0x40C2;
constexpr cl_context_properties CL_PERF_HINT_HIGH_QCOM = 0x40C3;

struct ClApi {
  void* lib = nullptr;

  cl_int (*clGetPlatformIDs)(cl_uint, cl_platform_id*, cl_uint*) = nullptr;
  cl_int (*clGetDeviceIDs)(cl_platform_id, cl_device_type, cl_uint, cl_device_id*, cl_uint*) = nullptr;
  cl_int (*clGetDeviceInfo)(cl_device_id, cl_device_info, size_t, void*, size_t*) = nullptr;
  cl_context (*clCreateContext)(const cl_context_properties*, cl_uint, const cl_device_id*, void*, void*, cl_int*) = nullptr;
  cl_command_queue (*clCreateCommandQueue)(cl_context, cl_device_id, cl_command_queue_properties, cl_int*) = nullptr;
  cl_mem (*clCreateBuffer)(cl_context, cl_mem_flags, size_t, void*, cl_int*) = nullptr;
  cl_mem (*clCreateImage)(cl_context, cl_mem_flags, const cl_image_format*, const cl_image_desc*, void*, cl_int*) = nullptr;
  cl_program (*clCreateProgramWithSource)(cl_context, cl_uint, const char**, const size_t*, cl_int*) = nullptr;
  cl_program (*clCreateProgramWithBinary)(cl_context, cl_uint, const cl_device_id*, const size_t*, const unsigned char**, cl_int*, cl_int*) = nullptr;
  cl_int (*clBuildProgram)(cl_program, cl_uint, const cl_device_id*, const char*, void*, void*) = nullptr;
  cl_int (*clGetProgramInfo)(cl_program, cl_program_info, size_t, void*, size_t*) = nullptr;
  cl_int (*clGetProgramBuildInfo)(cl_program, cl_device_id, cl_program_build_info, size_t, void*, size_t*) = nullptr;
  cl_kernel (*clCreateKernel)(cl_program, const char*, cl_int*) = nullptr;
  cl_int (*clSetKernelArg)(cl_kernel, cl_uint, size_t, const void*) = nullptr;
  cl_int (*clEnqueueWriteBuffer)(cl_command_queue, cl_mem, cl_bool, size_t, size_t, const void*, cl_uint, const cl_event*, cl_event*) = nullptr;
  cl_int (*clEnqueueReadBuffer)(cl_command_queue, cl_mem, cl_bool, size_t, size_t, void*, cl_uint, const cl_event*, cl_event*) = nullptr;
  cl_int (*clEnqueueNDRangeKernel)(cl_command_queue, cl_kernel, cl_uint, const size_t*, const size_t*, const size_t*, cl_uint, const cl_event*, cl_event*) = nullptr;
  cl_int (*clFinish)(cl_command_queue) = nullptr;
  cl_int (*clFlush)(cl_command_queue) = nullptr;
  cl_int (*clReleaseKernel)(cl_kernel) = nullptr;
  cl_int (*clReleaseProgram)(cl_program) = nullptr;
  cl_int (*clReleaseMemObject)(cl_mem) = nullptr;
  cl_int (*clReleaseCommandQueue)(cl_command_queue) = nullptr;
  cl_int (*clReleaseContext)(cl_context) = nullptr;

  bool Load(std::string* err) {
    const char* paths[] = {
      "libOpenCL.so",
      "/vendor/lib64/libOpenCL.so",
      "/system/vendor/lib64/libOpenCL.so",
      "/system/lib64/libOpenCL.so"
    };
    for (const char* p : paths) {
      lib = dlopen(p, RTLD_NOW | RTLD_LOCAL);
      if (lib) break;
    }
    if (!lib) {
      const char* dle = dlerror();
      if (err) *err = std::string("dlopen(libOpenCL.so) failed: ") + (dle ? dle : "unknown");
      return false;
    }

#define LOAD_SYM(name)                                                       \
  name = reinterpret_cast<decltype(name)>(dlsym(lib, #name));                \
  if (!name) {                                                               \
    if (err) *err = std::string("dlsym failed for ") + #name;                \
    return false;                                                            \
  }
    LOAD_SYM(clGetPlatformIDs);
    LOAD_SYM(clGetDeviceIDs);
    LOAD_SYM(clGetDeviceInfo);
    LOAD_SYM(clCreateContext);
    LOAD_SYM(clCreateCommandQueue);
    LOAD_SYM(clCreateBuffer);
    LOAD_SYM(clCreateImage);
    LOAD_SYM(clCreateProgramWithSource);
    LOAD_SYM(clCreateProgramWithBinary);
    LOAD_SYM(clBuildProgram);
    LOAD_SYM(clGetProgramInfo);
    LOAD_SYM(clGetProgramBuildInfo);
    LOAD_SYM(clCreateKernel);
    LOAD_SYM(clSetKernelArg);
    LOAD_SYM(clEnqueueWriteBuffer);
    LOAD_SYM(clEnqueueReadBuffer);
    LOAD_SYM(clEnqueueNDRangeKernel);
    LOAD_SYM(clFinish);
    LOAD_SYM(clFlush);
    LOAD_SYM(clReleaseKernel);
    LOAD_SYM(clReleaseProgram);
    LOAD_SYM(clReleaseMemObject);
    LOAD_SYM(clReleaseCommandQueue);
    LOAD_SYM(clReleaseContext);
#undef LOAD_SYM
    return true;
  }
};

struct ArgBind {
  uint32_t slot;
  uint32_t kind;     // 0=input, 1=raw_weight, 2=scratch, 3=packed_weight
  uint32_t buf_idx;
  uint32_t is_image;
  uint32_t img_w;
  uint32_t img_h;
  uint32_t img_pitch;
  uint32_t img_itemsize;
};

struct Dispatch {
  uint32_t kernel_idx;
  uint32_t work_dim;
  uint32_t has_local;
  size_t gws[3];
  size_t lws[3];
  std::vector<ArgBind> args;
};

struct Bucket {
  uint32_t width = 0;
  uint32_t steps = 0;
  uint32_t input_bytes = 0;
  uint32_t output_bytes = 0;
  uint32_t out_scratch_idx = 0;
  std::vector<uint64_t> scratch_sizes;
  std::vector<Dispatch> dispatches;
  std::vector<cl_kernel> bound_kernels;
};

struct KernelDef {
  std::string name;
  std::string src;
};

struct WeightDef {
  uint64_t offset;
  uint64_t size;
};

inline uint16_t FloatToHalf(float f) {
  uint32_t x;
  std::memcpy(&x, &f, 4);
  uint32_t sign = (x >> 16) & 0x8000u;
  int32_t exp = static_cast<int32_t>((x >> 23) & 0xFFu) - 127 + 15;
  uint32_t mant = x & 0x7FFFFFu;
  if (exp <= 0) {
    if (exp < -10) return static_cast<uint16_t>(sign);
    mant = (mant | 0x800000u) >> (1 - exp);
    if ((mant & 0x1000u) && ((mant & 0x3FFFu) != 0x1000u)) mant += 0x2000u;
    return static_cast<uint16_t>(sign | (mant >> 13));
  } else if (exp >= 31) {
    if (exp == 143 && mant != 0) return static_cast<uint16_t>(sign | 0x7E00u);
    return static_cast<uint16_t>(sign | 0x7C00u);
  }
  if ((mant & 0x1000u) && ((mant & 0x3FFFu) != 0x1000u)) {
    mant += 0x2000u;
    if (mant & 0x800000u) {
      mant = 0;
      exp += 1;
      if (exp >= 31) return static_cast<uint16_t>(sign | 0x7C00u);
    }
  }
  return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (mant >> 13));
}

uint64_t Fnv1a64(const void* data, size_t len, uint64_t seed = 14695981039346656037ULL) {
  const auto* p = static_cast<const uint8_t*>(data);
  uint64_t h = seed;
  for (size_t i = 0; i < len; ++i) {
    h ^= p[i];
    h *= 1099511628211ULL;
  }
  return h;
}

class BinaryReader {
 public:
  BinaryReader(const uint8_t* data, size_t size) : data_(data), size_(size), pos_(0) {}
  bool Ok() const { return ok_; }
  template <typename T>
  T Read() {
    T v{};
    if (pos_ + sizeof(T) > size_) { ok_ = false; return v; }
    std::memcpy(&v, data_ + pos_, sizeof(T));
    pos_ += sizeof(T);
    return v;
  }
  std::string ReadString(size_t len) {
    if (pos_ + len > size_) { ok_ = false; return {}; }
    std::string s(reinterpret_cast<const char*>(data_ + pos_), len);
    pos_ += len;
    return s;
  }
  bool ReadBytes(void* dst, size_t len) {
    if (pos_ + len > size_) { ok_ = false; return false; }
    std::memcpy(dst, data_ + pos_, len);
    pos_ += len;
    return true;
  }
 private:
  const uint8_t* data_;
  size_t size_;
  size_t pos_;
  bool ok_ = true;
};

Dispatch ReadDispatch(BinaryReader& r) {
  Dispatch d;
  d.kernel_idx = r.Read<uint32_t>();
  d.work_dim = r.Read<uint32_t>();
  d.has_local = r.Read<uint32_t>();
  uint32_t num_args = r.Read<uint32_t>();
  for (int k = 0; k < 3; ++k) d.gws[k] = r.Read<uint32_t>();
  for (int k = 0; k < 3; ++k) d.lws[k] = r.Read<uint32_t>();
  d.args.resize(num_args);
  for (uint32_t ai = 0; ai < num_args; ++ai) {
    d.args[ai].slot = r.Read<uint32_t>();
    d.args[ai].kind = r.Read<uint32_t>();
    d.args[ai].buf_idx = r.Read<uint32_t>();
    d.args[ai].is_image = r.Read<uint32_t>();
    d.args[ai].img_w = r.Read<uint32_t>();
    d.args[ai].img_h = r.Read<uint32_t>();
    d.args[ai].img_pitch = r.Read<uint32_t>();
    d.args[ai].img_itemsize = r.Read<uint32_t>();
  }
  return d;
}

double MsSince(std::chrono::steady_clock::time_point t0) {
  return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

}  // namespace

struct Runner::Impl {
  ClApi cl;
  bool initialized = false;
  bool fp16 = true;
  bool has_images = false;
  std::string device_name;
  std::string driver_version;

  cl_device_id device = nullptr;
  cl_context context = nullptr;
  cl_command_queue queue = nullptr;

  std::vector<cl_program> programs;
  std::vector<cl_mem> raw_weight_bufs;
  std::vector<cl_mem> packed_weight_bufs;
  std::vector<cl_mem> scratch_bufs;
  std::vector<cl_mem> image_views;  // zero-copy image2d_t views owned & released on teardown
  cl_mem input_buf = nullptr;

  std::vector<Bucket> buckets;
  std::vector<uint16_t> staging_fp16;
  std::vector<float> staging_fp32;

  bool BindDispatchKernel(const Dispatch& d, const std::vector<KernelDef>& kdefs,
                          cl_kernel* out_kernel, std::vector<cl_mem>* temp_views,
                          std::string* err_out) {
    cl_int status = CL_SUCCESS;
    cl_kernel k = cl.clCreateKernel(programs[d.kernel_idx], kdefs[d.kernel_idx].name.c_str(), &status);
    if (status != CL_SUCCESS || !k) {
      if (err_out) *err_out = "clCreateKernel failed (" + std::to_string(status) + ") for " + kdefs[d.kernel_idx].name;
      return false;
    }
    for (const auto& a : d.args) {
      cl_mem backing = nullptr;
      if (a.kind == 0) backing = input_buf;
      else if (a.kind == 1) backing = raw_weight_bufs[a.buf_idx];
      else if (a.kind == 2) backing = scratch_bufs[a.buf_idx];
      else if (a.kind == 3) backing = packed_weight_bufs[a.buf_idx];
      if (!backing) {
        if (err_out) *err_out = "Null backing buffer in " + kdefs[d.kernel_idx].name;
        cl.clReleaseKernel(k);
        return false;
      }

      cl_mem arg_mem = backing;
      if (a.is_image) {
        cl_image_format fmt{};
        fmt.image_channel_order = CL_RGBA;
        fmt.image_channel_data_type = (a.img_itemsize == 2) ? CL_HALF_FLOAT : CL_FLOAT;
        cl_image_desc desc{};
        desc.image_type = CL_MEM_OBJECT_IMAGE2D;
        desc.image_width = a.img_w;
        desc.image_height = a.img_h;
        desc.image_row_pitch = a.img_pitch;
        desc.buffer = backing;
        cl_mem img = cl.clCreateImage(context, CL_MEM_READ_WRITE, &fmt, &desc, nullptr, &status);
        if (status != CL_SUCCESS || !img) {
          if (err_out) {
            *err_out = "clCreateImage failed (" + std::to_string(status) + ") in " +
                       kdefs[d.kernel_idx].name + " " + std::to_string(a.img_w) + "x" +
                       std::to_string(a.img_h) + " pitch=" + std::to_string(a.img_pitch);
          }
          cl.clReleaseKernel(k);
          return false;
        }
        if (temp_views) temp_views->push_back(img);
        else image_views.push_back(img);
        arg_mem = img;
      }

      cl_int serr = cl.clSetKernelArg(k, a.slot, sizeof(cl_mem), &arg_mem);
      if (serr != CL_SUCCESS) {
        if (err_out) *err_out = "clSetKernelArg failed (" + std::to_string(serr) + ") in " + kdefs[d.kernel_idx].name;
        cl.clReleaseKernel(k);
        return false;
      }
    }
    *out_kernel = k;
    return true;
  }

  void Release() {
    for (auto& b : buckets) {
      for (cl_kernel k : b.bound_kernels) if (k) cl.clReleaseKernel(k);
      b.bound_kernels.clear();
    }
    buckets.clear();
    for (cl_mem m : image_views) if (m) cl.clReleaseMemObject(m);
    image_views.clear();
    for (cl_program p : programs) if (p) cl.clReleaseProgram(p);
    programs.clear();
    for (cl_mem m : raw_weight_bufs) if (m) cl.clReleaseMemObject(m);
    raw_weight_bufs.clear();
    for (cl_mem m : packed_weight_bufs) if (m) cl.clReleaseMemObject(m);
    packed_weight_bufs.clear();
    for (cl_mem m : scratch_bufs) if (m) cl.clReleaseMemObject(m);
    scratch_bufs.clear();
    if (input_buf) { cl.clReleaseMemObject(input_buf); input_buf = nullptr; }
    if (queue) { cl.clReleaseCommandQueue(queue); queue = nullptr; }
    if (context) { cl.clReleaseContext(context); context = nullptr; }
    initialized = false;
  }
};

Runner::Runner() : impl_(new Impl()) {}
Runner::~Runner() { Release(); delete impl_; }
void Runner::Release() { impl_->Release(); }
bool Runner::IsInitialized() const { return impl_->initialized; }
std::string Runner::DeviceInfo() const {
  return impl_->device_name + " (" + impl_->driver_version + ")";
}
std::vector<int> Runner::SupportedWidths() const {
  std::vector<int> ws;
  for (const auto& b : impl_->buckets) ws.push_back(static_cast<int>(b.width));
  return ws;
}

bool Runner::Init(const std::string& model_dir, const std::string& cache_dir, std::string* err_out) {
  auto t_start = std::chrono::steady_clock::now();
  Release();

  if (!impl_->cl.Load(err_out)) return false;
  auto& cl = impl_->cl;

  cl_uint nplat = 0;
  if (cl.clGetPlatformIDs(0, nullptr, &nplat) != CL_SUCCESS || nplat == 0) {
    if (err_out) *err_out = "No OpenCL platforms found";
    return false;
  }
  std::vector<cl_platform_id> plats(nplat);
  cl.clGetPlatformIDs(nplat, plats.data(), nullptr);

  cl_platform_id chosen_plat = nullptr;
  cl_device_id dev = nullptr;
  for (cl_platform_id plat : plats) {
    cl_uint ndev = 0;
    if (cl.clGetDeviceIDs(plat, CL_DEVICE_TYPE_GPU, 1, &dev, &ndev) == CL_SUCCESS && ndev > 0) {
      chosen_plat = plat;
      break;
    }
    if (cl.clGetDeviceIDs(plat, CL_DEVICE_TYPE_DEFAULT, 1, &dev, &ndev) == CL_SUCCESS && ndev > 0) {
      chosen_plat = plat;
      break;
    }
  }
  if (!dev) {
    if (err_out) *err_out = "No OpenCL GPU device found";
    return false;
  }
  impl_->device = dev;

  char info_buf[1024] = {};
  cl.clGetDeviceInfo(dev, CL_DEVICE_NAME, sizeof(info_buf) - 1, info_buf, nullptr);
  impl_->device_name = info_buf;
  std::memset(info_buf, 0, sizeof(info_buf));
  cl.clGetDeviceInfo(dev, CL_DRIVER_VERSION, sizeof(info_buf) - 1, info_buf, nullptr);
  impl_->driver_version = info_buf;

  // Request Adreno high-performance clock hint so short 20-90ms OCR bursts run at full GPU
  // frequency (680 MHz instead of 220 MHz idle). Include CL_CONTEXT_PLATFORM (0x1084) as required
  // by Qualcomm's OpenCL ICD; falls back cleanly on non-Qualcomm drivers.
  cl_int status = CL_SUCCESS;
  const cl_context_properties qcom_props[] = {
      0x1084 /* CL_CONTEXT_PLATFORM */, reinterpret_cast<cl_context_properties>(chosen_plat),
      CL_CONTEXT_PERF_HINT_QCOM, CL_PERF_HINT_HIGH_QCOM,
      0
  };
  impl_->context = cl.clCreateContext(qcom_props, 1, &dev, nullptr, nullptr, &status);
  if (status != CL_SUCCESS || !impl_->context) {
    impl_->context = cl.clCreateContext(nullptr, 1, &dev, nullptr, nullptr, &status);
  }
  if (status != CL_SUCCESS || !impl_->context) {
    if (err_out) *err_out = "clCreateContext failed: " + std::to_string(status);
    return false;
  }
  impl_->queue = cl.clCreateCommandQueue(impl_->context, dev, 0, &status);
  if (status != CL_SUCCESS || !impl_->queue) {
    if (err_out) *err_out = "clCreateCommandQueue failed: " + std::to_string(status);
    Release();
    return false;
  }

  // Parse TGCL v2 model file
  std::string model_path = model_dir + "/model.tgcl";
  std::ifstream mf(model_path, std::ios::binary | std::ios::ate);
  if (!mf) {
    if (err_out) *err_out = "Cannot open " + model_path;
    Release();
    return false;
  }
  size_t model_size = static_cast<size_t>(mf.tellg());
  mf.seekg(0);
  std::vector<uint8_t> model_bytes(model_size);
  if (!mf.read(reinterpret_cast<char*>(model_bytes.data()), model_size)) {
    if (err_out) *err_out = "Failed reading " + model_path;
    Release();
    return false;
  }

  BinaryReader r(model_bytes.data(), model_bytes.size());
  char magic[4] = {};
  if (!r.ReadBytes(magic, 4) || std::memcmp(magic, "TGCL", 4) != 0) {
    if (err_out) *err_out = "Invalid model.tgcl magic";
    Release();
    return false;
  }
  uint32_t version = r.Read<uint32_t>();
  uint32_t flags = r.Read<uint32_t>();
  if (version != 2) {
    if (err_out) *err_out = "Unsupported TGCL version " + std::to_string(version) + " (expected 2)";
    Release();
    return false;
  }
  impl_->fp16 = (flags & 1u) != 0;
  impl_->has_images = (flags & 2u) != 0;

  uint32_t num_kernels = r.Read<uint32_t>();
  uint32_t num_raw_weights = r.Read<uint32_t>();
  uint32_t num_packed_weights = r.Read<uint32_t>();
  uint32_t num_init_dispatches = r.Read<uint32_t>();
  uint32_t num_buckets = r.Read<uint32_t>();

  std::vector<KernelDef> kdefs(num_kernels);
  for (uint32_t i = 0; i < num_kernels; ++i) {
    kdefs[i].name = r.ReadString(r.Read<uint32_t>());
    kdefs[i].src = r.ReadString(r.Read<uint32_t>());
  }
  std::vector<WeightDef> wdefs(num_raw_weights);
  for (uint32_t i = 0; i < num_raw_weights; ++i) {
    wdefs[i].offset = r.Read<uint64_t>();
    wdefs[i].size = r.Read<uint64_t>();
  }
  std::vector<uint64_t> packed_sizes(num_packed_weights);
  for (uint32_t i = 0; i < num_packed_weights; ++i) {
    packed_sizes[i] = r.Read<uint64_t>();
  }
  std::vector<Dispatch> init_dispatches;
  init_dispatches.reserve(num_init_dispatches);
  for (uint32_t i = 0; i < num_init_dispatches; ++i) {
    init_dispatches.push_back(ReadDispatch(r));
  }

  impl_->buckets.resize(num_buckets);
  size_t max_input_bytes = 0;
  std::vector<uint64_t> max_scratch_sizes;
  std::unordered_set<uint32_t> raw_weights_used_in_run;

  for (uint32_t bi = 0; bi < num_buckets; ++bi) {
    auto& b = impl_->buckets[bi];
    b.width = r.Read<uint32_t>();
    b.steps = r.Read<uint32_t>();
    b.input_bytes = r.Read<uint32_t>();
    b.output_bytes = r.Read<uint32_t>();
    b.out_scratch_idx = r.Read<uint32_t>();
    uint32_t num_scratch = r.Read<uint32_t>();
    uint32_t num_dispatches = r.Read<uint32_t>();
    max_input_bytes = std::max<size_t>(max_input_bytes, b.input_bytes);
    b.scratch_sizes.resize(num_scratch);
    if (max_scratch_sizes.size() < num_scratch) max_scratch_sizes.resize(num_scratch, 0);
    for (uint32_t s = 0; s < num_scratch; ++s) {
      b.scratch_sizes[s] = r.Read<uint64_t>();
      max_scratch_sizes[s] = std::max(max_scratch_sizes[s], b.scratch_sizes[s]);
    }
    b.dispatches.reserve(num_dispatches);
    for (uint32_t di = 0; di < num_dispatches; ++di) {
      Dispatch d = ReadDispatch(r);
      for (const auto& a : d.args) {
        if (a.kind == 1) raw_weights_used_in_run.insert(a.buf_idx);
      }
      b.dispatches.push_back(std::move(d));
    }
  }
  if (!r.Ok()) {
    if (err_out) *err_out = "Truncated model.tgcl";
    Release();
    return false;
  }

  // Load or compile OpenCL programs with Adreno binary cache
  uint64_t cache_hash = Fnv1a64(model_bytes.data(), model_bytes.size());
  cache_hash = Fnv1a64(impl_->device_name.data(), impl_->device_name.size(), cache_hash);
  cache_hash = Fnv1a64(impl_->driver_version.data(), impl_->driver_version.size(), cache_hash);
  char cache_fname[128];
  std::snprintf(cache_fname, sizeof(cache_fname), "/tgcl2_cache_%016llx.bin",
                static_cast<unsigned long long>(cache_hash));
  std::string cache_path = cache_dir.empty() ? "" : (cache_dir + cache_fname);

  auto t_prog = std::chrono::steady_clock::now();
  bool loaded_from_cache = false;
  impl_->programs.resize(num_kernels, nullptr);

  if (!cache_path.empty()) {
    std::ifstream cf(cache_path, std::ios::binary | std::ios::ate);
    if (cf) {
      size_t csz = static_cast<size_t>(cf.tellg());
      cf.seekg(0);
      std::vector<uint8_t> cbytes(csz);
      if (cf.read(reinterpret_cast<char*>(cbytes.data()), csz)) {
        BinaryReader cr(cbytes.data(), cbytes.size());
        uint32_t cmagic = cr.Read<uint32_t>();
        uint32_t ccount = cr.Read<uint32_t>();
        if (cmagic == 0x43414349u && ccount == num_kernels) {
          bool all_ok = true;
          for (uint32_t i = 0; i < num_kernels; ++i) {
            uint32_t blen = cr.Read<uint32_t>();
            if (!cr.Ok() || blen == 0) { all_ok = false; break; }
            std::vector<unsigned char> bin(blen);
            if (!cr.ReadBytes(bin.data(), blen)) { all_ok = false; break; }
            size_t len_sz = blen;
            const unsigned char* ptr = bin.data();
            cl_int bstat = CL_SUCCESS;
            cl_program p = cl.clCreateProgramWithBinary(impl_->context, 1, &dev, &len_sz, &ptr, &bstat, &status);
            if (status != CL_SUCCESS || bstat != CL_SUCCESS || !p) { all_ok = false; break; }
            if (cl.clBuildProgram(p, 1, &dev, nullptr, nullptr, nullptr) != CL_SUCCESS) {
              cl.clReleaseProgram(p);
              all_ok = false;
              break;
            }
            impl_->programs[i] = p;
          }
          if (all_ok) loaded_from_cache = true;
          else for (auto& p : impl_->programs) if (p) { cl.clReleaseProgram(p); p = nullptr; }
        }
      }
    }
  }

  if (!loaded_from_cache) {
    std::vector<std::vector<unsigned char>> binaries(num_kernels);
    for (uint32_t i = 0; i < num_kernels; ++i) {
      const char* src_ptr = kdefs[i].src.c_str();
      size_t src_len = kdefs[i].src.size();
      cl_program p = cl.clCreateProgramWithSource(impl_->context, 1, &src_ptr, &src_len, &status);
      if (status != CL_SUCCESS || !p) {
        if (err_out) *err_out = "clCreateProgramWithSource failed for " + kdefs[i].name;
        Release();
        return false;
      }
      cl_int berr = cl.clBuildProgram(p, 1, &dev, "-cl-mad-enable -cl-fast-relaxed-math", nullptr, nullptr);
      if (berr != CL_SUCCESS) {
        berr = cl.clBuildProgram(p, 1, &dev, nullptr, nullptr, nullptr);
      }
      if (berr != CL_SUCCESS) {
        size_t log_sz = 0;
        cl.clGetProgramBuildInfo(p, dev, CL_PROGRAM_BUILD_LOG, 0, nullptr, &log_sz);
        std::string log(log_sz, '\0');
        cl.clGetProgramBuildInfo(p, dev, CL_PROGRAM_BUILD_LOG, log_sz, log.data(), nullptr);
        if (err_out) *err_out = "OpenCL build error in " + kdefs[i].name + ": " + log;
        cl.clReleaseProgram(p);
        Release();
        return false;
      }
      impl_->programs[i] = p;
      if (!cache_path.empty()) {
        size_t bsz = 0;
        if (cl.clGetProgramInfo(p, CL_PROGRAM_BINARY_SIZES, sizeof(bsz), &bsz, nullptr) == CL_SUCCESS && bsz > 0) {
          binaries[i].resize(bsz);
          unsigned char* bptr = binaries[i].data();
          cl.clGetProgramInfo(p, CL_PROGRAM_BINARIES, sizeof(bptr), &bptr, nullptr);
        }
      }
    }
    if (!cache_path.empty()) {
      std::string tmp_path = cache_path + ".tmp";
      std::ofstream cf(tmp_path, std::ios::binary);
      if (cf) {
        uint32_t cmagic = 0x43414349u;
        cf.write(reinterpret_cast<const char*>(&cmagic), 4);
        cf.write(reinterpret_cast<const char*>(&num_kernels), 4);
        bool all_have = true;
        for (uint32_t i = 0; i < num_kernels; ++i) {
          uint32_t blen = static_cast<uint32_t>(binaries[i].size());
          if (blen == 0) { all_have = false; break; }
          cf.write(reinterpret_cast<const char*>(&blen), 4);
          cf.write(reinterpret_cast<const char*>(binaries[i].data()), blen);
        }
        cf.close();
        if (all_have) std::rename(tmp_path.c_str(), cache_path.c_str());
        else std::remove(tmp_path.c_str());
      }
    }
  }
  double prog_ms = MsSince(t_prog);

  // Upload raw weights.bin to Adreno VRAM
  auto t_wt = std::chrono::steady_clock::now();
  std::string weights_path = model_dir + "/weights.bin";
  std::ifstream wf(weights_path, std::ios::binary | std::ios::ate);
  if (!wf) {
    if (err_out) *err_out = "Cannot open " + weights_path;
    Release();
    return false;
  }
  size_t wfile_sz = static_cast<size_t>(wf.tellg());
  wf.seekg(0);
  std::vector<uint8_t> wblob(wfile_sz + 64, 0);
  if (!wf.read(reinterpret_cast<char*>(wblob.data()), wfile_sz)) {
    if (err_out) *err_out = "Failed reading " + weights_path;
    Release();
    return false;
  }
  impl_->raw_weight_bufs.resize(num_raw_weights, nullptr);
  for (uint32_t i = 0; i < num_raw_weights; ++i) {
    cl_mem m = cl.clCreateBuffer(
        impl_->context, CL_MEM_READ_WRITE | CL_MEM_COPY_HOST_PTR,
        std::max<size_t>(static_cast<size_t>(wdefs[i].size), 64),
        wblob.data() + wdefs[i].offset, &status);
    if (status != CL_SUCCESS || !m) {
      if (err_out) *err_out = "clCreateBuffer failed for raw weight " + std::to_string(i);
      Release();
      return false;
    }
    impl_->raw_weight_bufs[i] = m;
  }
  wblob.clear();
  wblob.shrink_to_fit();

  // Allocate packed weight texture backing buffers & execute Phase-0 init dispatches ONCE!
  impl_->packed_weight_bufs.resize(num_packed_weights, nullptr);
  size_t total_packed = 0;
  for (uint32_t i = 0; i < num_packed_weights; ++i) {
    size_t sz = std::max<size_t>(static_cast<size_t>(packed_sizes[i]), 64);
    total_packed += sz;
    cl_mem m = cl.clCreateBuffer(impl_->context, CL_MEM_READ_WRITE, sz, nullptr, &status);
    if (status != CL_SUCCESS || !m) {
      if (err_out) *err_out = "clCreateBuffer failed for packed weight " + std::to_string(i);
      Release();
      return false;
    }
    impl_->packed_weight_bufs[i] = m;
  }

  if (!init_dispatches.empty()) {
    std::vector<cl_kernel> init_kernels;
    std::vector<cl_mem> init_views;
    init_kernels.reserve(init_dispatches.size());
    for (const auto& d : init_dispatches) {
      cl_kernel k = nullptr;
      if (!impl_->BindDispatchKernel(d, kdefs, &k, &init_views, err_out)) {
        for (cl_kernel ik : init_kernels) cl.clReleaseKernel(ik);
        for (cl_mem v : init_views) cl.clReleaseMemObject(v);
        Release();
        return false;
      }
      init_kernels.push_back(k);
      const size_t* lws_ptr = d.has_local ? d.lws : nullptr;
      cl_int err = cl.clEnqueueNDRangeKernel(impl_->queue, k, d.work_dim, nullptr, d.gws, lws_ptr, 0, nullptr, nullptr);
      if (err != CL_SUCCESS) {
        if (err_out) *err_out = "Phase-0 init kernel enqueue failed (" + std::to_string(err) + ")";
        for (cl_kernel ik : init_kernels) cl.clReleaseKernel(ik);
        for (cl_mem v : init_views) cl.clReleaseMemObject(v);
        Release();
        return false;
      }
    }
    cl.clFinish(impl_->queue);
    for (cl_kernel ik : init_kernels) cl.clReleaseKernel(ik);
    for (cl_mem v : init_views) cl.clReleaseMemObject(v);

    // Free raw weight buffers that are only consumed by Phase-0 weight packing!
    for (uint32_t i = 0; i < num_raw_weights; ++i) {
      if (raw_weights_used_in_run.find(i) == raw_weights_used_in_run.end() && impl_->raw_weight_bufs[i]) {
        cl.clReleaseMemObject(impl_->raw_weight_bufs[i]);
        impl_->raw_weight_bufs[i] = nullptr;
      }
    }
  }

  // Allocate shared input + shared scratch buffer pool
  impl_->input_buf = cl.clCreateBuffer(impl_->context, CL_MEM_READ_WRITE, std::max<size_t>(max_input_bytes, 64), nullptr, &status);
  if (status != CL_SUCCESS || !impl_->input_buf) {
    if (err_out) *err_out = "clCreateBuffer failed for input";
    Release();
    return false;
  }
  impl_->scratch_bufs.resize(max_scratch_sizes.size(), nullptr);
  size_t total_scratch = 0;
  for (size_t s = 0; s < max_scratch_sizes.size(); ++s) {
    size_t sz = std::max<size_t>(static_cast<size_t>(max_scratch_sizes[s]), 64);
    total_scratch += sz;
    cl_mem m = cl.clCreateBuffer(impl_->context, CL_MEM_READ_WRITE, sz, nullptr, &status);
    if (status != CL_SUCCESS || !m) {
      if (err_out) *err_out = "clCreateBuffer failed for scratch " + std::to_string(s);
      Release();
      return false;
    }
    impl_->scratch_bufs[s] = m;
  }
  double wt_ms = MsSince(t_wt);

  // Pre-bind every Phase-1 dispatch kernel + image2d_t view ONCE!
  for (auto& b : impl_->buckets) {
    b.bound_kernels.resize(b.dispatches.size(), nullptr);
    for (size_t di = 0; di < b.dispatches.size(); ++di) {
      if (!impl_->BindDispatchKernel(b.dispatches[di], kdefs, &b.bound_kernels[di], nullptr, err_out)) {
        Release();
        return false;
      }
    }
  }

  std::sort(impl_->buckets.begin(), impl_->buckets.end(),
            [](const Bucket& a, const Bucket& b) { return a.width < b.width; });

  impl_->initialized = true;
  TG_LOGI("Ready on %s (%s) [IMAGE=%d FP16=%d]: %u kernels (%s in %.1f ms), packed=%.1f MB + scratch=%.1f MB (%.1f ms), total=%.1f ms",
          impl_->device_name.c_str(), impl_->driver_version.c_str(),
          impl_->has_images ? 2 : 0, impl_->fp16 ? 1 : 0,
          num_kernels, loaded_from_cache ? "cached" : "compiled", prog_ms,
          static_cast<double>(total_packed) / 1e6, static_cast<double>(total_scratch) / 1e6, wt_ms,
          MsSince(t_start));
  return true;
}

bool Runner::RunFloat32(const float* planar_bgr, int src_width,
                        std::vector<int32_t>& out_tokens,
                        RunStats* stats,
                        std::string* err_out) {
  if (!impl_->initialized || impl_->buckets.empty()) {
    if (err_out) *err_out = "Runner not initialized";
    return false;
  }

  const Bucket* bkt = &impl_->buckets.back();
  for (const auto& b : impl_->buckets) {
    if (static_cast<int>(b.width) >= src_width) {
      bkt = &b;
      break;
    }
  }

  constexpr int H = 48;
  constexpr int C = 3;
  const int bw = static_cast<int>(bkt->width);
  const int copy_w = std::min(src_width, bw);

  auto t0 = std::chrono::steady_clock::now();
  auto& cl = impl_->cl;

  const void* upload_ptr = nullptr;
  if (impl_->fp16) {
    impl_->staging_fp16.assign(static_cast<size_t>(C * H * bw), 0u);
    uint16_t* dst = impl_->staging_fp16.data();
    for (int c = 0; c < C; ++c) {
      for (int y = 0; y < H; ++y) {
        const float* srow = planar_bgr + (c * H + y) * src_width;
        uint16_t* drow = dst + (c * H + y) * bw;
        for (int x = 0; x < copy_w; ++x) drow[x] = FloatToHalf(srow[x]);
      }
    }
    upload_ptr = impl_->staging_fp16.data();
  } else {
    impl_->staging_fp32.assign(static_cast<size_t>(C * H * bw), 0.0f);
    float* dst = impl_->staging_fp32.data();
    for (int c = 0; c < C; ++c) {
      for (int y = 0; y < H; ++y) {
        const float* srow = planar_bgr + (c * H + y) * src_width;
        float* drow = dst + (c * H + y) * bw;
        std::memcpy(drow, srow, static_cast<size_t>(copy_w) * sizeof(float));
      }
    }
    upload_ptr = impl_->staging_fp32.data();
  }

  cl_int err = cl.clEnqueueWriteBuffer(impl_->queue, impl_->input_buf, CL_FALSE,
                                       0, bkt->input_bytes, upload_ptr, 0, nullptr, nullptr);
  if (err != CL_SUCCESS) {
    if (err_out) *err_out = "clEnqueueWriteBuffer failed: " + std::to_string(err);
    return false;
  }
  double upload_ms = MsSince(t0);

  auto t_enq = std::chrono::steady_clock::now();
  for (size_t di = 0; di < bkt->dispatches.size(); ++di) {
    const auto& d = bkt->dispatches[di];
    const size_t* lws_ptr = d.has_local ? d.lws : nullptr;
    err = cl.clEnqueueNDRangeKernel(impl_->queue, bkt->bound_kernels[di],
                                    d.work_dim, nullptr, d.gws, lws_ptr,
                                    0, nullptr, nullptr);
    if (err != CL_SUCCESS) {
      if (err_out) *err_out = "clEnqueueNDRangeKernel failed (" + std::to_string(err) + ") at dispatch " + std::to_string(di);
      return false;
    }
  }
  cl.clFlush(impl_->queue);
  double enqueue_ms = MsSince(t_enq);

  auto t_gpu = std::chrono::steady_clock::now();
  out_tokens.resize(bkt->steps);
  err = cl.clEnqueueReadBuffer(impl_->queue, impl_->scratch_bufs[bkt->out_scratch_idx],
                               CL_TRUE, 0, bkt->output_bytes, out_tokens.data(),
                               0, nullptr, nullptr);
  if (err != CL_SUCCESS) {
    if (err_out) *err_out = "clEnqueueReadBuffer failed: " + std::to_string(err);
    return false;
  }
  double gpu_ms = MsSince(t_gpu);

  if (stats) {
    stats->prep_ms = 0.0;
    stats->upload_ms = upload_ms;
    stats->enqueue_ms = enqueue_ms;
    stats->gpu_ms = gpu_ms;
    stats->readback_ms = 0.0;
    stats->bucket_width = bw;
    stats->steps = static_cast<int>(bkt->steps);
  }
  return true;
}

bool Runner::RunRgbaStrip(const uint8_t* rgba_pixels, int img_w, int img_h, int row_stride_bytes,
                          const std::vector<StripItem>& items, int strip_width,
                          std::vector<int32_t>& out_tokens,
                          RunStats* stats,
                          std::string* err_out) {
  if (!impl_->initialized || impl_->buckets.empty()) {
    if (err_out) *err_out = "Runner not initialized";
    return false;
  }
  if (!rgba_pixels || img_w <= 0 || img_h <= 0 || strip_width <= 0 || items.empty()) {
    if (err_out) *err_out = "Invalid strip arguments";
    return false;
  }

  const Bucket* bkt = &impl_->buckets.back();
  for (const auto& b : impl_->buckets) {
    if (static_cast<int>(b.width) >= strip_width) {
      bkt = &b;
      break;
    }
  }

  constexpr int H = 48;
  constexpr int C = 3;
  const int bw = static_cast<int>(bkt->width);
  const float norm_scale = 2.0f / 255.0f;

  auto t_prep = std::chrono::steady_clock::now();

  if (impl_->fp16) {
    impl_->staging_fp16.assign(static_cast<size_t>(C * H * bw), 0u);
  } else {
    impl_->staging_fp32.assign(static_cast<size_t>(C * H * bw), 0.0f);
  }

  // Bilinear-sample each crop directly from Android RGBA_8888 (R=0, G=1, B=2) into planar BGR
  // (plane 0 = B, plane 1 = G, plane 2 = R) normalized to [-1, 1].
  for (const auto& item : items) {
    const int left = std::clamp(item.left, 0, img_w - 1);
    const int top = std::clamp(item.top, 0, img_h - 1);
    const int right = std::clamp(item.right, left + 1, img_w);
    const int bottom = std::clamp(item.bottom, top + 1, img_h);
    const int src_w = right - left;
    const int src_h = bottom - top;
    const int dst_x0 = item.dst_x;
    const int dst_w = item.dst_w;
    if (dst_w <= 0 || dst_x0 < 0 || dst_x0 + dst_w > bw) continue;

    // Precompute source coordinates & weights along both axes
    std::vector<int> x0_arr(dst_w), x1_arr(dst_w);
    std::vector<float> wx_arr(dst_w);
    int y0_arr[H], y1_arr[H];
    float wy_arr[H];

    if (!item.rotated) {
      const float sx_ratio = static_cast<float>(src_w) / static_cast<float>(dst_w);
      const float sy_ratio = static_cast<float>(src_h) / static_cast<float>(H);
      for (int dx = 0; dx < dst_w; ++dx) {
        float fx = (static_cast<float>(dx) + 0.5f) * sx_ratio - 0.5f;
        if (fx < 0.0f) fx = 0.0f;
        float max_x = static_cast<float>(src_w - 1);
        if (fx > max_x) fx = max_x;
        int ix = static_cast<int>(fx);
        x0_arr[dx] = left + ix;
        x1_arr[dx] = left + std::min(ix + 1, src_w - 1);
        wx_arr[dx] = fx - static_cast<float>(ix);
      }
      for (int dy = 0; dy < H; ++dy) {
        float fy = (static_cast<float>(dy) + 0.5f) * sy_ratio - 0.5f;
        if (fy < 0.0f) fy = 0.0f;
        float max_y = static_cast<float>(src_h - 1);
        if (fy > max_y) fy = max_y;
        int iy = static_cast<int>(fy);
        y0_arr[dy] = top + iy;
        y1_arr[dy] = top + std::min(iy + 1, src_h - 1);
        wy_arr[dy] = fy - static_cast<float>(iy);
      }

      if (impl_->fp16) {
        uint16_t* dst_b_base = impl_->staging_fp16.data();
        uint16_t* dst_g_base = dst_b_base + H * bw;
        uint16_t* dst_r_base = dst_g_base + H * bw;
        for (int dy = 0; dy < H; ++dy) {
          const uint8_t* row0 = rgba_pixels + static_cast<size_t>(y0_arr[dy]) * row_stride_bytes;
          const uint8_t* row1 = rgba_pixels + static_cast<size_t>(y1_arr[dy]) * row_stride_bytes;
          const float wy1 = wy_arr[dy];
          const float wy0 = 1.0f - wy1;
          const size_t row_off = static_cast<size_t>(dy) * bw + dst_x0;
          uint16_t* db = dst_b_base + row_off;
          uint16_t* dg = dst_g_base + row_off;
          uint16_t* dr = dst_r_base + row_off;
          for (int dx = 0; dx < dst_w; ++dx) {
            const int sx0 = x0_arr[dx] * 4;
            const int sx1 = x1_arr[dx] * 4;
            const float wx1 = wx_arr[dx];
            const float wx0 = 1.0f - wx1;
            const float w00 = wy0 * wx0;
            const float w01 = wy0 * wx1;
            const float w10 = wy1 * wx0;
            const float w11 = wy1 * wx1;
            const uint8_t* p00 = row0 + sx0;
            const uint8_t* p01 = row0 + sx1;
            const uint8_t* p10 = row1 + sx0;
            const uint8_t* p11 = row1 + sx1;
            const float r = p00[0] * w00 + p01[0] * w01 + p10[0] * w10 + p11[0] * w11;
            const float g = p00[1] * w00 + p01[1] * w01 + p10[1] * w10 + p11[1] * w11;
            const float b = p00[2] * w00 + p01[2] * w01 + p10[2] * w10 + p11[2] * w11;
            db[dx] = FloatToHalf(b * norm_scale - 1.0f);
            dg[dx] = FloatToHalf(g * norm_scale - 1.0f);
            dr[dx] = FloatToHalf(r * norm_scale - 1.0f);
          }
        }
      } else {
        float* dst_b_base = impl_->staging_fp32.data();
        float* dst_g_base = dst_b_base + H * bw;
        float* dst_r_base = dst_g_base + H * bw;
        for (int dy = 0; dy < H; ++dy) {
          const uint8_t* row0 = rgba_pixels + static_cast<size_t>(y0_arr[dy]) * row_stride_bytes;
          const uint8_t* row1 = rgba_pixels + static_cast<size_t>(y1_arr[dy]) * row_stride_bytes;
          const float wy1 = wy_arr[dy];
          const float wy0 = 1.0f - wy1;
          const size_t row_off = static_cast<size_t>(dy) * bw + dst_x0;
          float* db = dst_b_base + row_off;
          float* dg = dst_g_base + row_off;
          float* dr = dst_r_base + row_off;
          for (int dx = 0; dx < dst_w; ++dx) {
            const int sx0 = x0_arr[dx] * 4;
            const int sx1 = x1_arr[dx] * 4;
            const float wx1 = wx_arr[dx];
            const float wx0 = 1.0f - wx1;
            const float w00 = wy0 * wx0;
            const float w01 = wy0 * wx1;
            const float w10 = wy1 * wx0;
            const float w11 = wy1 * wx1;
            const uint8_t* p00 = row0 + sx0;
            const uint8_t* p01 = row0 + sx1;
            const uint8_t* p10 = row1 + sx0;
            const uint8_t* p11 = row1 + sx1;
            db[dx] = (p00[2] * w00 + p01[2] * w01 + p10[2] * w10 + p11[2] * w11) * norm_scale - 1.0f;
            dg[dx] = (p00[1] * w00 + p01[1] * w01 + p10[1] * w10 + p11[1] * w11) * norm_scale - 1.0f;
            dr[dx] = (p00[0] * w00 + p01[0] * w01 + p10[0] * w10 + p11[0] * w11) * norm_scale - 1.0f;
          }
        }
      }
    } else {
      // 90 deg CCW rotation for vertical tategaki crops:
      // dstX [0..dst_w) traverses source Y [top..bottom),
      // dstY [0..H) traverses source X [right-1..left].
      const float sy_ratio = static_cast<float>(src_h) / static_cast<float>(dst_w);
      const float sx_ratio = static_cast<float>(src_w) / static_cast<float>(H);
      for (int dx = 0; dx < dst_w; ++dx) {
        float fy = (static_cast<float>(dx) + 0.5f) * sy_ratio - 0.5f;
        if (fy < 0.0f) fy = 0.0f;
        float max_y = static_cast<float>(src_h - 1);
        if (fy > max_y) fy = max_y;
        int iy = static_cast<int>(fy);
        x0_arr[dx] = top + iy;
        x1_arr[dx] = top + std::min(iy + 1, src_h - 1);
        wx_arr[dx] = fy - static_cast<float>(iy);
      }
      for (int dy = 0; dy < H; ++dy) {
        float fx = static_cast<float>(src_w) - (static_cast<float>(dy) + 0.5f) * sx_ratio - 0.5f;
        if (fx < 0.0f) fx = 0.0f;
        float max_x = static_cast<float>(src_w - 1);
        if (fx > max_x) fx = max_x;
        int ix = static_cast<int>(fx);
        y0_arr[dy] = left + ix;
        y1_arr[dy] = left + std::min(ix + 1, src_w - 1);
        wy_arr[dy] = fx - static_cast<float>(ix);
      }

      if (impl_->fp16) {
        uint16_t* dst_b_base = impl_->staging_fp16.data();
        uint16_t* dst_g_base = dst_b_base + H * bw;
        uint16_t* dst_r_base = dst_g_base + H * bw;
        for (int dy = 0; dy < H; ++dy) {
          const int sx0 = y0_arr[dy] * 4;
          const int sx1 = y1_arr[dy] * 4;
          const float wx1 = wy_arr[dy];
          const float wx0 = 1.0f - wx1;
          const size_t row_off = static_cast<size_t>(dy) * bw + dst_x0;
          uint16_t* db = dst_b_base + row_off;
          uint16_t* dg = dst_g_base + row_off;
          uint16_t* dr = dst_r_base + row_off;
          for (int dx = 0; dx < dst_w; ++dx) {
            const uint8_t* row0 = rgba_pixels + static_cast<size_t>(x0_arr[dx]) * row_stride_bytes;
            const uint8_t* row1 = rgba_pixels + static_cast<size_t>(x1_arr[dx]) * row_stride_bytes;
            const float wy1 = wx_arr[dx];
            const float wy0 = 1.0f - wy1;
            const float w00 = wy0 * wx0;
            const float w01 = wy0 * wx1;
            const float w10 = wy1 * wx0;
            const float w11 = wy1 * wx1;
            const uint8_t* p00 = row0 + sx0;
            const uint8_t* p01 = row0 + sx1;
            const uint8_t* p10 = row1 + sx0;
            const uint8_t* p11 = row1 + sx1;
            const float r = p00[0] * w00 + p01[0] * w01 + p10[0] * w10 + p11[0] * w11;
            const float g = p00[1] * w00 + p01[1] * w01 + p10[1] * w10 + p11[1] * w11;
            const float b = p00[2] * w00 + p01[2] * w01 + p10[2] * w10 + p11[2] * w11;
            db[dx] = FloatToHalf(b * norm_scale - 1.0f);
            dg[dx] = FloatToHalf(g * norm_scale - 1.0f);
            dr[dx] = FloatToHalf(r * norm_scale - 1.0f);
          }
        }
      } else {
        float* dst_b_base = impl_->staging_fp32.data();
        float* dst_g_base = dst_b_base + H * bw;
        float* dst_r_base = dst_g_base + H * bw;
        for (int dy = 0; dy < H; ++dy) {
          const int sx0 = y0_arr[dy] * 4;
          const int sx1 = y1_arr[dy] * 4;
          const float wx1 = wy_arr[dy];
          const float wx0 = 1.0f - wx1;
          const size_t row_off = static_cast<size_t>(dy) * bw + dst_x0;
          float* db = dst_b_base + row_off;
          float* dg = dst_g_base + row_off;
          float* dr = dst_r_base + row_off;
          for (int dx = 0; dx < dst_w; ++dx) {
            const uint8_t* row0 = rgba_pixels + static_cast<size_t>(x0_arr[dx]) * row_stride_bytes;
            const uint8_t* row1 = rgba_pixels + static_cast<size_t>(x1_arr[dx]) * row_stride_bytes;
            const float wy1 = wx_arr[dx];
            const float wy0 = 1.0f - wy1;
            const float w00 = wy0 * wx0;
            const float w01 = wy0 * wx1;
            const float w10 = wy1 * wx0;
            const float w11 = wy1 * wx1;
            const uint8_t* p00 = row0 + sx0;
            const uint8_t* p01 = row0 + sx1;
            const uint8_t* p10 = row1 + sx0;
            const uint8_t* p11 = row1 + sx1;
            db[dx] = (p00[2] * w00 + p01[2] * w01 + p10[2] * w10 + p11[2] * w11) * norm_scale - 1.0f;
            dg[dx] = (p00[1] * w00 + p01[1] * w01 + p10[1] * w10 + p11[1] * w11) * norm_scale - 1.0f;
            dr[dx] = (p00[0] * w00 + p01[0] * w01 + p10[0] * w10 + p11[0] * w11) * norm_scale - 1.0f;
          }
        }
      }
    }
  }
  double prep_ms = MsSince(t_prep);

  auto t_up = std::chrono::steady_clock::now();
  auto& cl = impl_->cl;
  const void* upload_ptr = impl_->fp16
      ? static_cast<const void*>(impl_->staging_fp16.data())
      : static_cast<const void*>(impl_->staging_fp32.data());
  cl_int err = cl.clEnqueueWriteBuffer(impl_->queue, impl_->input_buf, CL_FALSE,
                                       0, bkt->input_bytes, upload_ptr, 0, nullptr, nullptr);
  if (err != CL_SUCCESS) {
    if (err_out) *err_out = "clEnqueueWriteBuffer failed: " + std::to_string(err);
    return false;
  }
  double upload_ms = MsSince(t_up);

  auto t_enq = std::chrono::steady_clock::now();
  for (size_t di = 0; di < bkt->dispatches.size(); ++di) {
    const auto& d = bkt->dispatches[di];
    const size_t* lws_ptr = d.has_local ? d.lws : nullptr;
    err = cl.clEnqueueNDRangeKernel(impl_->queue, bkt->bound_kernels[di],
                                    d.work_dim, nullptr, d.gws, lws_ptr,
                                    0, nullptr, nullptr);
    if (err != CL_SUCCESS) {
      if (err_out) *err_out = "clEnqueueNDRangeKernel failed (" + std::to_string(err) + ") at dispatch " + std::to_string(di);
      return false;
    }
  }
  cl.clFlush(impl_->queue);
  double enqueue_ms = MsSince(t_enq);

  auto t_gpu = std::chrono::steady_clock::now();
  out_tokens.resize(bkt->steps);
  err = cl.clEnqueueReadBuffer(impl_->queue, impl_->scratch_bufs[bkt->out_scratch_idx],
                               CL_TRUE, 0, bkt->output_bytes, out_tokens.data(),
                               0, nullptr, nullptr);
  if (err != CL_SUCCESS) {
    if (err_out) *err_out = "clEnqueueReadBuffer failed: " + std::to_string(err);
    return false;
  }
  double gpu_ms = MsSince(t_gpu);

  if (stats) {
    stats->prep_ms = prep_ms;
    stats->upload_ms = upload_ms;
    stats->enqueue_ms = enqueue_ms;
    stats->gpu_ms = gpu_ms;
    stats->readback_ms = 0.0;
    stats->bucket_width = bw;
    stats->steps = static_cast<int>(bkt->steps);
  }
  return true;
}

}  // namespace tinygrad_cl
