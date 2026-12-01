// dsp_test.cpp — verifikacija C++ DSP-a protiv demucs fixtures.
//
// Ekvivalent stft_dev.swift / istft_dev.swift, samo za C++ port. Radi i na
// Mac-u (host) i na telefonu (NDK), sa istim fixtures fajlovima.
//
//   ./dsp_test [putanja/do/conversion/fixtures]
//
// Prolaz = SNR >= 100 dB na oba testa. Swift strana postize ~132 dB; sve ispod
// ~100 dB znaci da je neka konstanta ili konvencija promasena, a NE "malo
// numericke greske" — ovaj racun je deterministican.

#include "demucs_dsp.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

using namespace mazut;

static std::vector<float> loadFloats(const std::string& path, size_t expect) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) {
        std::fprintf(stderr, "ne mogu da otvorim %s\n", path.c_str());
        std::fprintf(stderr, "napravi fixtures: conversion/.venv/bin/python gen_fixture.py\n");
        std::exit(2);
    }
    std::fseek(f, 0, SEEK_END);
    const size_t bytes = static_cast<size_t>(std::ftell(f));
    std::fseek(f, 0, SEEK_SET);
    if (bytes != expect * sizeof(float)) {
        std::fprintf(stderr, "%s: %zu B, ocekivano %zu B\n", path.c_str(), bytes,
                     expect * sizeof(float));
        std::exit(2);
    }
    std::vector<float> v(expect);
    if (std::fread(v.data(), sizeof(float), expect, f) != expect) {
        std::fprintf(stderr, "kratko citanje %s\n", path.c_str());
        std::exit(2);
    }
    std::fclose(f);
    return v;
}

static double snrDB(const float* ref, const float* est, size_t n) {
    double sig = 0.0, noise = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double r = ref[i];
        const double d = r - est[i];
        sig += r * r;
        noise += d * d;
    }
    if (noise == 0.0) return 1e9;
    return 10.0 * std::log10(sig / noise);
}

int main(int argc, char** argv) {
    const std::string fix = (argc > 1) ? argv[1] : "../../conversion/fixtures";

    const int F = DemucsParams::kFreqBins;
    const int T = DemucsParams::kFrames;
    const int N = DemucsParams::kSegmentSamples;
    const int S = DemucsParams::kStems;
    const int C = DemucsParams::kChannels;

    const size_t magCount = static_cast<size_t>(4) * F * T;
    const size_t specCount = static_cast<size_t>(S) * 4 * F * T;

    std::printf("fixtures: %s\n", fix.c_str());
    const std::vector<float> mix = loadFloats(fix + "/mix.bin", static_cast<size_t>(C) * N);
    const std::vector<float> magRef = loadFloats(fix + "/mag.bin", magCount);

    DemucsDSP dsp;
    int failures = 0;

    // --- STFT: mix -> mag ---
    std::vector<float> mag(magCount);
    auto t0 = std::chrono::steady_clock::now();
    dsp.magnitude(mix.data(), mix.data() + N, mag.data());
    auto t1 = std::chrono::steady_clock::now();
    const double stftMs = std::chrono::duration<double, std::milli>(t1 - t0).count();

    const double magSnr = snrDB(magRef.data(), mag.data(), magCount);
    std::printf("STFT  mag        SNR %7.1f dB   (%.0f ms)   %s\n", magSnr, stftMs,
                magSnr >= 100.0 ? "OK" : "✗ PAD");
    if (magSnr < 100.0) ++failures;

    // Po cac kanalu, da se vidi da li greska pogadja re ili im (znak/konvencija).
    for (int ch = 0; ch < 4; ++ch) {
        static const char* names[4] = {"L_re", "L_im", "R_re", "R_im"};
        const size_t off = static_cast<size_t>(ch) * F * T;
        std::printf("        %-5s      SNR %7.1f dB\n", names[ch],
                    snrDB(magRef.data() + off, mag.data() + off, static_cast<size_t>(F) * T));
    }

    // --- ISTFT: spec_out -> ispec ---
    const std::vector<float> spec = loadFloats(fix + "/spec_out.bin", specCount);
    const std::vector<float> ispecRef =
        loadFloats(fix + "/ispec.bin", static_cast<size_t>(S) * C * N);

    std::vector<float> wave(N);
    double worst = 1e9;
    double istftMs = 0.0;
    static const char* stems[6] = {"drums", "bass", "other", "vocals", "guitar", "piano"};

    for (int s = 0; s < S; ++s) {
        for (int c = 0; c < C; ++c) {
            const size_t reOff = (static_cast<size_t>(s) * 4 + 2 * c) * F * T;
            const size_t imOff = (static_cast<size_t>(s) * 4 + 2 * c + 1) * F * T;
            auto a = std::chrono::steady_clock::now();
            dsp.istftChannel(spec.data() + reOff, spec.data() + imOff, wave.data());
            auto b = std::chrono::steady_clock::now();
            istftMs += std::chrono::duration<double, std::milli>(b - a).count();

            const size_t refOff = (static_cast<size_t>(s) * C + c) * N;
            const double snr = snrDB(ispecRef.data() + refOff, wave.data(), N);
            if (snr < worst) worst = snr;
            if (c == 0) std::printf("ISTFT %-8s   SNR %7.1f dB", stems[s], snr);
            else std::printf("  /  %7.1f dB\n", snr);
        }
    }
    std::printf("ISTFT najgori    SNR %7.1f dB   (%.0f ms za 12 kanala)   %s\n", worst,
                istftMs, worst >= 100.0 ? "OK" : "✗ PAD");
    if (worst < 100.0) ++failures;

    std::printf("\n%s\n", failures == 0 ? "✓ DSP port je veran (oba testa >= 100 dB)"
                                        : "✗ DSP port NIJE veran — vidi konstante u demucs_dsp.h");
    std::printf("Swift/vDSP referenca: ~132 dB, STFT ~14 ms, ISTFT ~96 ms (iPhone, Release)\n");
    return failures == 0 ? 0 : 1;
}
