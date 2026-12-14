cmake_minimum_required(VERSION 3.22.1)
project(music2ktv_vocal LANGUAGES CXX)

add_library(sherpa-c-api SHARED IMPORTED)
set_target_properties(sherpa-c-api PROPERTIES IMPORTED_LOCATION
    "${SHERPA_ROOT}/jni/${ANDROID_ABI}/libsherpa-onnx-c-api.so")
add_library(onnxruntime SHARED IMPORTED)
set_target_properties(onnxruntime PROPERTIES IMPORTED_LOCATION
    "${SHERPA_ROOT}/jni/${ANDROID_ABI}/libonnxruntime.so")

add_library(music2ktv_vocal SHARED vocal_jni.cpp)
target_compile_features(music2ktv_vocal PRIVATE cxx_std_17)
target_compile_options(music2ktv_vocal PRIVATE -Wall -Wextra -Werror)
target_link_libraries(music2ktv_vocal sherpa-c-api onnxruntime)
target_link_options(music2ktv_vocal PRIVATE "-Wl,-z,max-page-size=16384")
