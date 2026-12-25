cmake_minimum_required(VERSION 3.13)

project(appmodules)

# Official React Native New Architecture app target (globs only top-level OnLoad.cpp).
include(${REACT_ANDROID_DIR}/cmake-utils/ReactNative-application.cmake)

# Saten / Gaten tinygrad Adreno OpenCL OCR inference runtime (zero external deps,
# dynamically loads /vendor/lib64/libOpenCL.so via dlopen at runtime).
add_library(tinygrad_ocr SHARED
    tinygrad/tinygrad_cl_runner.cpp
    tinygrad/tinygrad_jni.cpp
)
target_include_directories(tinygrad_ocr PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/tinygrad)
target_compile_features(tinygrad_ocr PRIVATE cxx_std_17)
target_compile_options(tinygrad_ocr PRIVATE -O3 -fvisibility=hidden)
target_link_libraries(tinygrad_ocr PRIVATE dl log jnigraphics)
