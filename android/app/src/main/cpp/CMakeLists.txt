# JNI omotac oko android/core. Core se gradi iz ISTOG izvora koji se verifikuje
# na host-u (../../../../core/test.sh) — nema kopije koja moze da se raziđe.
cmake_minimum_required(VERSION 3.22)
project(mazutjni CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(CORE ${CMAKE_CURRENT_SOURCE_DIR}/../../../../core)
set(ORT ${CORE}/third_party/onnxruntime)

if(NOT EXISTS ${ORT}/include/onnxruntime_cxx_api.h)
  message(FATAL_ERROR
    "Nema ORT header-a u ${ORT}.\n"
    "Pokreni:  cd android/core && ./fetch_onnxruntime.sh")
endif()

add_library(mazutjni SHARED
  jni_separator.cpp
  ${CORE}/demucs_dsp.cpp
  ${CORE}/pipeline.cpp
  ${CORE}/ort_inference.cpp
  ${CORE}/resampler.cpp)

target_include_directories(mazutjni PRIVATE ${CORE} ${ORT}/include)

# libonnxruntime.so se linkuje iz third_party/, a u APK ga pakuje Gradle
# zavisnost onnxruntime-android (ista verzija, isti SONAME).
target_link_libraries(mazutjni PRIVATE
  ${ORT}/lib-arm64-v8a/libonnxruntime.so
  log)
