#include "ort_inference.h"

#include <chrono>
#include <cstdio>
#include <onnxruntime_cxx_api.h>

namespace mazut {

namespace {

std::string shapeStr(const std::vector<int64_t>& s) {
    std::string out = "[";
    for (size_t i = 0; i < s.size(); ++i) {
        if (i) out += ",";
        out += std::to_string(s[i]);
    }
    return out + "]";
}

}  // namespace

struct OrtInference::Impl {
    Ort::Env env{ORT_LOGGING_LEVEL_WARNING, "mazut"};
    Ort::SessionOptions opts;
    std::unique_ptr<Ort::Session> session;
    Ort::MemoryInfo memInfo = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);
};

OrtInference::OrtInference() : impl_(std::make_unique<Impl>()) {}
OrtInference::~OrtInference() = default;

bool OrtInference::open(const std::string& modelPath, int threads, bool spin) {
    const int S = DemucsParams::kStems;
    const int C = DemucsParams::kChannels;
    const int F = DemucsParams::kFreqBins;
    const int T = DemucsParams::kFrames;
    const int N = DemucsParams::kSegmentSamples;

    try {
        if (threads > 0) impl_->opts.SetIntraOpNumThreads(threads);
        impl_->opts.AddConfigEntry("session.intra_op.allow_spinning", spin ? "1" : "0");
        impl_->opts.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        impl_->session = std::make_unique<Ort::Session>(impl_->env, modelPath.c_str(), impl_->opts);
    } catch (const std::exception& e) {
        error_ = std::string("cannot load the model: ") + e.what();
        return false;
    }

    // Ugovor se PROVERAVA, ne pretpostavlja. Na iOS-u je Core ML vracao
    // time_out sa kanal-stride 343984 umesto 343980 (×16 poravnanje) i tiho
    // razvalio time granu onome kto to ignorise. Pipeline ovde pretpostavlja
    // guste bafere, pa ako se oblik razlikuje — padamo odmah i glasno.
    struct Want {
        const char* name;
        std::vector<int64_t> shape;
    };
    const std::vector<Want> wantIn = {
        {"mag", {1, 4, F, T}},
        {"mix", {1, C, N}},
    };
    const std::vector<Want> wantOut = {
        {"spec_out", {1, S, 4, F, T}},
        {"time_out", {1, S, C, N}},
    };

    auto check = [&](bool input, const std::vector<Want>& want) -> bool {
        const size_t count =
            input ? impl_->session->GetInputCount() : impl_->session->GetOutputCount();
        if (count != want.size()) {
            error_ = std::string(input ? "inputs" : "outputs") + ": " + std::to_string(count) +
                     ", expected " + std::to_string(want.size());
            return false;
        }
        Ort::AllocatorWithDefaultOptions alloc;
        for (size_t i = 0; i < count; ++i) {
            const auto nameOwned = input ? impl_->session->GetInputNameAllocated(i, alloc)
                                         : impl_->session->GetOutputNameAllocated(i, alloc);
            const std::string name = nameOwned.get();
            const auto info = input ? impl_->session->GetInputTypeInfo(i)
                                    : impl_->session->GetOutputTypeInfo(i);
            const std::vector<int64_t> shape = info.GetTensorTypeAndShapeInfo().GetShape();
            const auto type = info.GetTensorTypeAndShapeInfo().GetElementType();

            if (name != want[i].name) {
                error_ = std::string(input ? "input " : "output ") + std::to_string(i) +
                         " is \"" + name + "\", expected \"" + want[i].name + "\"";
                return false;
            }
            if (shape != want[i].shape) {
                error_ = std::string(want[i].name) + ": shape " + shapeStr(shape) +
                         ", expected " + shapeStr(want[i].shape);
                return false;
            }
            // fp32 je obavezan. Na iOS-u je fp16 izlaz rusio citanje kao Float
            // (EXC_BAD_ACCESS); ovde bi tiho dao besmislice.
            if (type != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
                error_ = std::string(want[i].name) + ": dtype is not fp32";
                return false;
            }
        }
        return true;
    };

    if (!check(true, wantIn) || !check(false, wantOut)) return false;
    error_.clear();
    return true;
}

bool OrtInference::run(const float* mag, const float* mix, float* specOut, float* timeOut) {
    if (!impl_->session) {
        error_ = "open() was not called";
        return false;
    }
    const int S = DemucsParams::kStems;
    const int C = DemucsParams::kChannels;
    const int F = DemucsParams::kFreqBins;
    const int T = DemucsParams::kFrames;
    const int N = DemucsParams::kSegmentSamples;

    const int64_t magShape[4] = {1, 4, F, T};
    const int64_t mixShape[3] = {1, C, N};
    const int64_t specShape[5] = {1, S, 4, F, T};
    const int64_t timeShape[4] = {1, S, C, N};

    const size_t magCount = static_cast<size_t>(4) * F * T;
    const size_t mixCount = static_cast<size_t>(C) * N;
    const size_t specCount = static_cast<size_t>(S) * 4 * F * T;
    const size_t timeCount = static_cast<size_t>(S) * C * N;

    try {
        // Tenzori OBMOTAVAJU bafere pozivaoca — bez kopiranja, ni na ulazu ni na
        // izlazu. Zato Run() sa unaprijed alociranim izlazima, a ne varijanta
        // koja vraca nove Ort::Value.
        Ort::Value in[2] = {
            Ort::Value::CreateTensor<float>(impl_->memInfo, const_cast<float*>(mag), magCount,
                                            magShape, 4),
            Ort::Value::CreateTensor<float>(impl_->memInfo, const_cast<float*>(mix), mixCount,
                                            mixShape, 3),
        };
        Ort::Value out[2] = {
            Ort::Value::CreateTensor<float>(impl_->memInfo, specOut, specCount, specShape, 5),
            Ort::Value::CreateTensor<float>(impl_->memInfo, timeOut, timeCount, timeShape, 4),
        };
        const char* inNames[2] = {"mag", "mix"};
        const char* outNames[2] = {"spec_out", "time_out"};

        const auto t0 = std::chrono::steady_clock::now();
        impl_->session->Run(Ort::RunOptions{nullptr}, inNames, in, 2, outNames, out, 2);
        lastRunMs_ = std::chrono::duration<double, std::milli>(
                         std::chrono::steady_clock::now() - t0)
                         .count();
    } catch (const std::exception& e) {
        error_ = std::string("inference crashed: ") + e.what();
        return false;
    }
    return true;
}

}  // namespace mazut
