// e2e_test.cpp — cela faza 2 na pravom modelu, na telefonu.
// STFT(mix) → ONNX Runtime → ISTFT+time → overlap-add → poredi sa stems.bin.
// Ekvivalent conversion/pipeline_dev.swift, samo sa ORT-om umesto Core ML-a.
//
//   ./e2e_test <model.onnx> [fixtures] [niti] [iteracija]
//
// Iteracija > 1 je bitno: PRVA inferencija nosi warmup (alokacija arena,
// stranicanje 109 MB tezina sa diska), pa je merodavna tek druga i dalje.
// Bench app je merio medijanu od 3 posle warmup-a — da bi brojevi bili
// uporedivi, i ovde treba isto.
//
// OCEKIVANI BROJEVI: ovde se NE meri 120+ dB kao u pipeline_test, jer referenca
// (stems.bin) dolazi iz PyTorch-a, pa u rezultat ulazi i greska ONNX-a prema
// PyTorch-u. Merenja sa Mac-a: spec 82.2 dB / time 75.5 dB, najgori stem 57.4 dB
// (bolje od Core ML fp16 koji ide u iOS build: 56.6 / 53.7).

#include "ort_inference.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <algorithm>
#include <string>
#include <vector>

using namespace mazut;

static std::vector<float> loadFloats(const std::string& path, size_t expect) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) {
        std::fprintf(stderr, "ne mogu da otvorim %s\n", path.c_str());
        std::exit(2);
    }
    std::vector<float> v(expect);
    const size_t got = std::fread(v.data(), sizeof(float), expect, f);
    std::fclose(f);
    if (got != expect) {
        std::fprintf(stderr, "%s: procitano %zu od %zu\n", path.c_str(), got, expect);
        std::exit(2);
    }
    return v;
}

static double snrDB(const float* ref, const float* est, size_t n) {
    double sig = 0.0, noise = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double r = ref[i], d = r - est[i];
        sig += r * r;
        noise += d * d;
    }
    return noise == 0.0 ? 1e9 : 10.0 * std::log10(sig / noise);
}

class RecordingSink : public StemSink {
public:
    explicit RecordingSink(int total) : total_(total) {
        for (auto& s : data_)
            for (auto& c : s) c.assign(total, 0.0f);
    }
    bool write(int stem, const float* l, const float* r, int count) override {
        if (written_[stem] + count > total_) return false;
        std::copy(l, l + count, data_[stem][0].begin() + written_[stem]);
        std::copy(r, r + count, data_[stem][1].begin() + written_[stem]);
        written_[stem] += count;
        return true;
    }
    // Sink se koristi u svakom prolazu, a `written_` je pozicija upisa — bez
    // reset-a drugi prolaz odbija upis jer bi presao `total_`.
    void reset() {
        for (int s = 0; s < 6; ++s) written_[s] = 0;
    }
    const std::vector<float>& channel(int s, int c) const { return data_[s][c]; }

private:
    int total_;
    int written_[6] = {0, 0, 0, 0, 0, 0};
    std::vector<float> data_[6][2];
};

// Omotac oko OrtInference koji sabira vreme inferencije, da se DSP i model mogu
// razdvojiti. Na Androidu je to bitno: inferencija je na CPU-u, pa se DSP NE
// krije za njom kao na iOS-u.
class TimedInference : public Inference {
public:
    explicit TimedInference(OrtInference& ort) : ort_(ort) {}
    bool run(const float* mag, const float* mix, float* so, float* to) override {
        if (!ort_.run(mag, mix, so, to)) return false;
        totalMs_ += ort_.lastRunMs();
        ++calls_;
        return true;
    }
    double totalMs() const { return totalMs_; }
    int calls() const { return calls_; }

private:
    OrtInference& ort_;
    double totalMs_ = 0.0;
    int calls_ = 0;
};

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "upotreba: %s <model.onnx> [fixtures] [niti] [iteracija]\n",
                     argv[0]);
        return 2;
    }
    const std::string model = argv[1];
    const std::string fix = (argc > 2) ? argv[2] : "fixtures";
    const int threads = (argc > 3) ? std::atoi(argv[3]) : 0;
    const int iters = (argc > 4) ? std::max(1, std::atoi(argv[4])) : 3;

    const int N = DemucsParams::kSegmentSamples;
    const int S = DemucsParams::kStems;
    const int C = DemucsParams::kChannels;

    OrtInference ort;
    std::printf("ucitavam %s (niti: %s)\n", model.c_str(),
                threads > 0 ? std::to_string(threads).c_str() : "sve");
    if (!ort.open(model, threads)) {
        std::fprintf(stderr, "✗ %s\n", ort.lastError().c_str());
        return 1;
    }
    std::printf("✓ ugovor ulaza/izlaza se poklapa\n\n");

    const std::vector<float> mix = loadFloats(fix + "/mix.bin", static_cast<size_t>(C) * N);
    const std::vector<float> stemsRef =
        loadFloats(fix + "/stems.bin", static_cast<size_t>(S) * C * N);

    // overlap = 0 → tacno jedan segment, pa je poredjenje sa stems.bin
    // 1:1. (Pri 0.1 bi stride bio 309582 i dobila bi se dva segmenta.)
    SeparatorConfig cfg;
    cfg.overlap = 0.0;
    RecordingSink sink(N);
    std::vector<double> wall, inf;
    for (int it = 0; it < iters; ++it) {
        TimedInference timed(ort);
        Separator sep(timed, cfg);
        sink.reset();
        const auto t0 = std::chrono::steady_clock::now();
        if (!sep.run(mix.data(), mix.data() + N, N, sink)) {
            // Prazan ORT error znaci da inferencija nije ta koja je pukla nego
            // pipeline ili sink.
            const std::string& e = ort.lastError();
            std::fprintf(stderr, "✗ pipeline je vratio false; ORT: \"%s\"%s\n", e.c_str(),
                         e.empty() ? "  (prazno → greska je u pipeline-u ili sink-u)" : "");
            return 1;
        }
        wall.push_back(
            std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0)
                .count());
        inf.push_back(timed.totalMs());
        std::printf("  prolaz %d: inferencija %6.0f ms, DSP %5.0f ms, ukupno %6.0f ms%s\n", it + 1,
                    inf.back(), wall.back() - inf.back(), wall.back(),
                    it == 0 ? "   (warmup — ne racuna se)" : "");
    }
    std::printf("\n");
    // Medijana bez prvog prolaza; ako je samo jedan prolaz, nema sta da se bira.
    std::vector<double> wSteady(wall.begin() + (iters > 1 ? 1 : 0), wall.end());
    std::vector<double> iSteady(inf.begin() + (iters > 1 ? 1 : 0), inf.end());
    std::sort(wSteady.begin(), wSteady.end());
    std::sort(iSteady.begin(), iSteady.end());
    const double wallMs = wSteady[wSteady.size() / 2];
    const double infMs = iSteady[iSteady.size() / 2];

    static const char* names[6] = {"drums", "bass", "other", "vocals", "guitar", "piano"};
    double worst = 1e9;
    std::printf("SNR prema PyTorch stems.bin (ukljucuje gresku ONNX vs PyTorch):\n");
    for (int s = 0; s < S; ++s) {
        double per[2];
        for (int c = 0; c < C; ++c) {
            per[c] = snrDB(stemsRef.data() + (static_cast<size_t>(s) * C + c) * N,
                           sink.channel(s, c).data(), N);
            worst = std::min(worst, per[c]);
        }
        std::printf("  %-8s  L %6.1f dB  R %6.1f dB\n", names[s], per[0], per[1]);
    }

    const double dspMs = wallMs - infMs;
    // Izvedeno iz cfg.overlap, ne iz zakucanog 0.9: posle prelaska na 0.25 je
    // zakucana verzija prijavljivala 30 segmenata umesto 36 (~19 % manje).
    const SeparatorConfig projCfg;
    const int segs =
        static_cast<int>(std::ceil(210.0 / (7.8 * (1.0 - projCfg.overlap))));
    std::printf("\nvreme za jedan segment (7.8 s audija), medijana bez warmup-a:\n");
    std::printf("  inferencija %8.0f ms\n", infMs);
    std::printf("  DSP + ostalo%8.0f ms  (%.0f %% uz inferenciju)\n", dspMs,
                100.0 * dspMs / infMs);
    std::printf("  ukupno      %8.0f ms\n", wallMs);
    std::printf("\nprocena za pesmu 3.5 min (%d segmenata, sekvencijalno): %.0f s\n", segs,
                segs * wallMs / 1000.0);

    const bool ok = worst >= 40.0;
    std::printf("\n%s  najgori kanal %.1f dB (prag 40 dB)\n", ok ? "✓ PROLAZI" : "✗ PADA", worst);
    return ok ? 0 : 1;
}
