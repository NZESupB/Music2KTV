// Copyright (c) 2023 Xiaomi Corporation
// SPDX-License-Identifier: Apache-2.0
// 源分离声明节选自 sherpa-onnx v2.0.4 的公开 c-api.h；保持原 ABI。
// https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/sherpa-onnx/c-api/c-api.h
#pragma once
#include <cstdint>

extern "C" {
struct SherpaOnnxOfflineSourceSeparationSpleeterModelConfig {
  const char *vocals;
  const char *accompaniment;
};
struct SherpaOnnxOfflineSourceSeparationUvrModelConfig {
  const char *model;
};
struct SherpaOnnxOfflineSourceSeparationModelConfig {
  SherpaOnnxOfflineSourceSeparationSpleeterModelConfig spleeter;
  SherpaOnnxOfflineSourceSeparationUvrModelConfig uvr;
  int32_t num_threads;
  int32_t debug;
  const char *provider;
};
struct SherpaOnnxOfflineSourceSeparationConfig {
  SherpaOnnxOfflineSourceSeparationModelConfig model;
};
struct SherpaOnnxOfflineSourceSeparation;
struct SherpaOnnxSourceSeparationStem {
  float **samples;
  int32_t num_channels;
  int32_t n;
};
struct SherpaOnnxSourceSeparationOutput {
  const SherpaOnnxSourceSeparationStem *stems;
  int32_t num_stems;
  int32_t sample_rate;
};
const SherpaOnnxOfflineSourceSeparation *SherpaOnnxCreateOfflineSourceSeparation(
    const SherpaOnnxOfflineSourceSeparationConfig *config);
void SherpaOnnxDestroyOfflineSourceSeparation(
    const SherpaOnnxOfflineSourceSeparation *ss);
const SherpaOnnxSourceSeparationOutput *SherpaOnnxOfflineSourceSeparationProcess(
    const SherpaOnnxOfflineSourceSeparation *ss, const float *const *samples,
    int32_t num_channels, int32_t num_samples, int32_t sample_rate);
void SherpaOnnxDestroySourceSeparationOutput(
    const SherpaOnnxSourceSeparationOutput *output);
}
