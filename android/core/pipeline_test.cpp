// pipeline_test.cpp — verifikacija pipeline-a BEZ ONNX Runtime-a i bez telefona.
//
// Inferencija je iza interfejsa, pa se moze zameniti. Dva testa:
//
//   [1] Vernost spajanja grana — ubacuju se fixture izlazi modela
//       (spec_out.bin, time_out.bin) i rezultat se poredi sa stems.bin.
//       Ovo hvata cac indeksiranje i sabiranje spektralne i time grane, tj.
//       tacno ono mesto gde je na iOS-u zivela stride zamka. Ekvivalent
//       conversion/pipeline_dev.swift.
//
//   [2] Overlap-add rekonstrukcija — lazna inferencija vraca ulaz kao time
//       granu i nule kao spektralnu. Tada izlaz MORA biti identican ulazu,
//       jer je sum(w*x)/sum(w) = x. Ovo proverava pozicije segmenata, prozor,
//       klizni prozor i flush preko vise segmenata — za sta fixture nema
//       podatke (pokriva samo jedan segment).
//
//   ./pipeline_test [putanja/do/conversion/fixtures]

#include "pipeline.h"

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
    std::vector<float> v(expect);
    const size_t got = std::fread(v.data(), sizeof(float), expect, f);
    std::fclose(f);
    if (got != expect) {
        std::fprintf(stderr, "%s: procitano %zu od %zu float-ova\n", path.c_str(), got, expect);
        std::exit(2);
    }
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
    return (noise == 0.0) ? 1e9 : 10.0 * std::log10(sig / noise);
}

// Skuplja ceo izlaz u memoriju (samo za test; app pise u AAC).
class RecordingSink : public StemSink {
public:
    explicit RecordingSink(int total) : total_(total) {
        for (auto& s : data_)
            for (auto& c : s) c.assign(total, 0.0f);
    }
    bool write(int stem, const float* left, const float* right, int count) override {
        if (written_[stem] + count > total_) return false;
        std::copy(left, left + count, data_[stem][0].begin() + written_[stem]);
        std::copy(right, right + count, data_[stem][1].begin() + written_[stem]);
        written_[stem] += count;
        return true;
    }
    const std::vector<float>& channel(int stem, int ch) const { return data_[stem][ch]; }
    int written(int stem) const { return written_[stem]; }

private:
    int total_;
    int written_[6] = {0, 0, 0, 0, 0, 0};
    std::vector<float> data_[6][2];
};

// [1] Vraca fixture izlaze modela, nezavisno od ulaza.
class FixtureInference : public Inference {
public:
    FixtureInference(std::vector<float> spec, std::vector<float> time)
        : spec_(std::move(spec)), time_(std::move(time)) {}
    bool run(const float*, const float*, float* specOut, float* timeOut) override {
        std::copy(spec_.begin(), spec_.end(), specOut);
        std::copy(time_.begin(), time_.end(), timeOut);
        return true;
    }

private:
    std::vector<float> spec_, time_;
};

// [2] Vraca ulaz kao time granu za svaki stem, spektralnu granu kao nule.
class EchoInference : public Inference {
public:
    bool run(const float*, const float* mix, float* specOut, float* timeOut) override {
        const int TL = DemucsParams::kSegmentSamples;
        const int S = DemucsParams::kStems;
        const int C = DemucsParams::kChannels;
        std::fill(specOut, specOut + static_cast<size_t>(S) * 4 * DemucsParams::kFreqBins *
                                        DemucsParams::kFrames,
                  0.0f);
        for (int s = 0; s < S; ++s)
            for (int c = 0; c < C; ++c)
                std::copy(mix + static_cast<size_t>(c) * TL,
                          mix + static_cast<size_t>(c + 1) * TL,
                          timeOut + (static_cast<size_t>(s) * C + c) * TL);
        return true;
    }
};

int main(int argc, char** argv) {
    const std::string fix = (argc > 1) ? argv[1] : "../../conversion/fixtures";
    const int N = DemucsParams::kSegmentSamples;
    const int F = DemucsParams::kFreqBins;
    const int T = DemucsParams::kFrames;
    const int S = DemucsParams::kStems;
    const int C = DemucsParams::kChannels;
    int failures = 0;

    // ---------------- [1] fixture vernost ----------------
    std::printf("[1] Spajanje grana protiv fixtures (%s)\n", fix.c_str());
    {
        const std::vector<float> mix = loadFloats(fix + "/mix.bin", static_cast<size_t>(C) * N);
        const std::vector<float> stemsRef =
            loadFloats(fix + "/stems.bin", static_cast<size_t>(S) * C * N);
        FixtureInference inf(
            loadFloats(fix + "/spec_out.bin", static_cast<size_t>(S) * 4 * F * T),
            loadFloats(fix + "/time_out.bin", static_cast<size_t>(S) * C * N));

        // overlap = 0 je OVDE OBAVEZNO. Pri podrazumevanom preklapanju je
        // stride < N, pa ulaz duzine jednog segmenta (343980) daje DVA
        // segmenta — drugi je kratak rep od 34398 semplova. Fixture inferencija
        // vraca isti izlaz bez obzira na poziciju, pa bi taj drugi segment
        // ubacio pogresne podatke u rep: prvih 1000 semplova 136 dB, zadnjih
        // 1000 -4 dB. To je bila greska u testu, ne u pipeline-u.
        // Overlap-add preko vise segmenata pokriva test [2].
        SeparatorConfig cfg;
        cfg.overlap = 0.0;
        RecordingSink sink(N);
        Separator sep(inf, cfg);
        const size_t segs = Separator::segmentPositions(N, N).size();
        if (segs != 1) {
            std::printf("    ocekivan 1 segment, dobijeno %zu\n", segs);
            return 1;
        }
        if (!sep.run(mix.data(), mix.data() + N, N, sink)) {
            std::printf("    pipeline je vratio gresku\n");
            return 1;
        }

        static const char* names[6] = {"drums", "bass", "other", "vocals", "guitar", "piano"};
        double worst = 1e9;
        for (int s = 0; s < S; ++s) {
            double per[2];
            for (int c = 0; c < C; ++c) {
                const float* ref = stemsRef.data() + (static_cast<size_t>(s) * C + c) * N;
                per[c] = snrDB(ref, sink.channel(s, c).data(), N);
                if (per[c] < worst) worst = per[c];
            }
            std::printf("    %-8s  L %7.1f dB  R %7.1f dB\n", names[s], per[0], per[1]);
        }
        const bool ok = worst >= 100.0;
        std::printf("    najgori    %7.1f dB   %s\n", worst, ok ? "OK" : "✗ PAD");
        if (!ok) ++failures;
    }

    // ---------------- [2] overlap-add ----------------
    // Visestruki segmenti + kratak zadnji, da se pokriju i granice i rep.
    // Stride mora pratiti cfg koji se zaista koristi, inace ispisani broj
    // segmenata ne opisuje prolaz koji sledi.
    const SeparatorConfig olaCfg;
    const int stride = static_cast<int>(N * (1.0 - olaCfg.overlap));
    const int total = 3 * stride + 5000;
    std::printf("\n[2] Overlap-add preko %d semplova (%d segmenata, zadnji kratak)\n", total,
                static_cast<int>(Separator::segmentPositions(total, stride).size()));
    {
        std::vector<float> left(total), right(total);
        for (int i = 0; i < total; ++i) {
            const double t = static_cast<double>(i) / DemucsParams::kSampleRate;
            left[i] = static_cast<float>(0.6 * std::sin(2.0 * 3.14159265 * 220.0 * t));
            right[i] = static_cast<float>(0.5 * std::sin(2.0 * 3.14159265 * 330.0 * t + 0.7));
        }

        EchoInference inf;
        RecordingSink sink(total);
        Separator sep(inf, olaCfg);
        if (!sep.run(left.data(), right.data(), total, sink)) {
            std::printf("    pipeline je vratio gresku\n");
            return 1;
        }

        bool lenOk = true;
        for (int s = 0; s < S; ++s) {
            if (sink.written(s) != total) {
                std::printf("    stem %d: upisano %d, ocekivano %d\n", s, sink.written(s), total);
                lenOk = false;
            }
        }
        if (!lenOk) ++failures;

        double worst = 1e9;
        for (int s = 0; s < S; ++s) {
            worst = std::min(worst, snrDB(left.data(), sink.channel(s, 0).data(), total));
            worst = std::min(worst, snrDB(right.data(), sink.channel(s, 1).data(), total));
        }
        const bool ok = worst >= 100.0;
        std::printf("    rekonstrukcija ulaza, najgori  %7.1f dB   %s\n", worst,
                    ok ? "OK" : "✗ PAD");
        if (!ok) ++failures;
    }

    std::printf("\n%s\n", failures == 0 ? "✓ pipeline je veran (oba testa >= 100 dB)"
                                        : "✗ pipeline NIJE veran");
    return failures == 0 ? 0 : 1;
}
