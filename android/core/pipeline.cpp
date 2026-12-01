#include "pipeline.h"

#include <algorithm>
#include <cmath>

namespace mazut {

namespace {
constexpr double kPi = 3.14159265358979323846;
}

Separator::Separator(Inference& inference, SeparatorConfig cfg)
    : inference_(inference), cfg_(cfg) {}

std::vector<int> Separator::segmentPositions(int total, int stride) {
    std::vector<int> pos;
    for (int p = 0; p < total; p += stride) pos.push_back(p);
    return pos;
}

std::vector<float> Separator::olaWindow(int length) {
    std::vector<float> w(length);
    for (int n = 0; n < length; ++n) {
        w[n] = static_cast<float>(0.5 - 0.5 * std::cos(2.0 * kPi * n / length) + 1e-3);
    }
    return w;
}

bool Separator::run(const float* left, const float* right, int total, StemSink& sink,
                    const std::function<void(double)>& onProgress) {
    if (total <= 0) return true;

    const int TL = DemucsParams::kSegmentSamples;
    const int F = DemucsParams::kFreqBins;
    const int T = DemucsParams::kFrames;
    const int S = DemucsParams::kStems;
    const int C = DemucsParams::kChannels;

    const int stride = static_cast<int>(static_cast<double>(TL) * (1.0 - cfg_.overlap));
    const std::vector<int> positions = segmentPositions(total, stride);
    const std::vector<float> win = olaWindow(TL);

    // Ulazni/izlazni baferi se alociraju JEDNOM. Izlaz je 83 MB; alociranje po
    // segmentu bi na telefonu bilo besmisleno trosenje.
    std::vector<float> chunk(static_cast<size_t>(C) * TL);
    std::vector<float> mag(static_cast<size_t>(4) * F * T);
    std::vector<float> specOut(static_cast<size_t>(S) * 4 * F * T);
    std::vector<float> timeOut(static_cast<size_t>(S) * C * TL);
    std::vector<float> wave(TL);

    // Kliznи prozor: pokriva apsolutni opseg [winStart, winStart + wsum.size()).
    // Pri overlap-u <= 0.5 svaki sempl pokriva najvise 2 segmenta, pa su semplovi
    // pre pozicije sledeceg segmenta konacni i mogu se odmah upisati. Tako
    // umesto celog izlaza (714 MB za pesmu) u RAM-u stoji ~16 MB.
    int winStart = 0;
    std::vector<float> wsum;
    std::vector<std::vector<std::vector<float>>> acc(
        S, std::vector<std::vector<float>>(C));

    auto ensureWindow = [&](int end) {
        const int need = (end - winStart) - static_cast<int>(wsum.size());
        if (need <= 0) return;
        wsum.insert(wsum.end(), need, 0.0f);
        for (int s = 0; s < S; ++s)
            for (int c = 0; c < C; ++c) acc[s][c].insert(acc[s][c].end(), need, 0.0f);
    };

    std::vector<float> outL, outR;
    auto flush = [&](int end) -> bool {
        const int count = end - winStart;
        if (count <= 0) return true;
        outL.resize(count);
        outR.resize(count);
        for (int s = 0; s < S; ++s) {
            for (int c = 0; c < C; ++c) {
                float* dst = (c == 0) ? outL.data() : outR.data();
                const std::vector<float>& src = acc[s][c];
                for (int i = 0; i < count; ++i) {
                    const float w = wsum[i];
                    float v = (w > 1e-6f) ? (src[i] / w) : 0.0f;
                    if (cfg_.clamp) v = std::max(-1.0f, std::min(1.0f, v));
                    dst[i] = v;
                }
            }
            if (!sink.write(s, outL.data(), outR.data(), count)) return false;
        }
        wsum.erase(wsum.begin(), wsum.begin() + count);
        for (int s = 0; s < S; ++s)
            for (int c = 0; c < C; ++c)
                acc[s][c].erase(acc[s][c].begin(), acc[s][c].begin() + count);
        winStart = end;
        return true;
    };

    const int nChunks = static_cast<int>(positions.size());
    for (int i = 0; i < nChunks; ++i) {
        const int pos = positions[i];
        const int len = std::min(TL, total - pos);

        // Segment se dopunjava nulama do TL — model ima fiksne dimenzije.
        std::fill(chunk.begin(), chunk.end(), 0.0f);
        for (int j = 0; j < len; ++j) {
            chunk[j] = left[pos + j];
            chunk[static_cast<size_t>(TL) + j] = right[pos + j];
        }

        dsp_.magnitude(chunk.data(), chunk.data() + TL, mag.data());
        if (!inference_.run(mag.data(), chunk.data(), specOut.data(), timeOut.data()))
            return false;

        ensureWindow(pos + len);
        const int base = pos - winStart;
        for (int s = 0; s < S; ++s) {
            for (int c = 0; c < C; ++c) {
                // cac raspored: [L_re, L_im, R_re, R_im] po stemu.
                const size_t reOff = (static_cast<size_t>(s) * 4 + 2 * c) * F * T;
                const size_t imOff = (static_cast<size_t>(s) * 4 + 2 * c + 1) * F * T;
                dsp_.istftChannel(specOut.data() + reOff, specOut.data() + imOff, wave.data());

                const float* t = timeOut.data() + (static_cast<size_t>(s) * C + c) * TL;
                float* a = acc[s][c].data() + base;
                for (int j = 0; j < len; ++j) a[j] += (wave[j] + t[j]) * win[j];
            }
        }
        for (int j = 0; j < len; ++j) wsum[base + j] += win[j];

        // Sve pre pozicije sledeceg segmenta je konacno.
        const int upTo = (i + 1 < nChunks) ? positions[i + 1] : total;
        if (!flush(upTo)) return false;

        if (onProgress) onProgress(static_cast<double>(i + 1) / nChunks);
    }
    return true;
}

}  // namespace mazut
