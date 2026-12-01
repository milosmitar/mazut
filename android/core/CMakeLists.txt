# Native core: isti izvor se gradi i za host (Mac/Linux, verifikacija) i za
# Android (NDK, preko externalNativeBuild u app/build.gradle.kts).
#
# mazut_core (DSP + pipeline) ne zavisi ni od cega. ORT sloj je odvojen u
# mazut_ort, da verifikacija DSP-a i pipeline-a moze da se gradi bez ORT-a.
cmake_minimum_required(VERSION 3.22)
project(mazut_core CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
  # DSP u debug buildu nema smisla meriti — isto pravilo kao za Swift stranu
  # (CLAUDE.md: "Never profile/benchmark separation in Debug").
  set(CMAKE_BUILD_TYPE Release)
endif()

add_library(mazut_core STATIC demucs_dsp.cpp pipeline.cpp resampler.cpp)
target_include_directories(mazut_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})

# ONNX Runtime: iz AAR-a, raspakovanog sa ./fetch_onnxruntime.sh.
# U Gradle buildu se ovo zameni prefab-om iz onnxruntime-android zavisnosti.
set(ORT_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/onnxruntime)
if(EXISTS ${ORT_DIR}/include/onnxruntime_cxx_api.h)
  add_library(mazut_ort STATIC ort_inference.cpp)
  target_include_directories(mazut_ort PUBLIC ${ORT_DIR}/include)
  target_link_libraries(mazut_ort PUBLIC mazut_core
                        ${ORT_DIR}/lib-arm64-v8a/libonnxruntime.so)
  set(HAVE_ORT TRUE)
else()
  message(STATUS "bez ORT-a: pokreni ./fetch_onnxruntime.sh")
endif()

# Testovi se grade samo za host; na telefonu se core poziva preko JNI-ja.
if(NOT ANDROID)
  set(FIX ${CMAKE_CURRENT_SOURCE_DIR}/../../conversion/fixtures)
  foreach(t dsp_test pipeline_test resampler_test)
    add_executable(${t} ${t}.cpp)
    target_link_libraries(${t} PRIVATE mazut_core)
  endforeach()
  enable_testing()
  add_test(NAME dsp_fixtures      COMMAND dsp_test ${FIX})
  add_test(NAME pipeline_fixtures COMMAND pipeline_test ${FIX})
  # resampler nema fixtures — referenca mu je analiticka.
  add_test(NAME resampler_analytic COMMAND resampler_test)
endif()

# e2e test trazi i ORT i model; na host-u nema arm64 .so, pa samo za Android.
if(ANDROID AND HAVE_ORT)
  add_executable(e2e_test e2e_test.cpp)
  target_link_libraries(e2e_test PRIVATE mazut_ort)
endif()
