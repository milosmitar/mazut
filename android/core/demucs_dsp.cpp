#include "demucs_dsp.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <utility>

namespace mazut {

namespace {
constexpr double kPi = 3.14159265358979323846;
}

DemucsDSP::DemucsDSP() {
    const int n = DemucsParams::kNFFT;

    // Periodic hann — ISTI prozor kao torch.hann_window(periodic=True):
    // 0.5 - 0.5*cos(2πn/N), deljenje sa N a ne sa (N-1). Simetricna varijanta
    // bi tiho pomerila rezultat.
    hann_.resize(n);
    for (int i = 0; i < n; ++i) {
        hann_[i] = static_cast<float>(0.5 - 0.5 * std::cos(2.0 * kPi * i / n));
    }

    // Bit-reverse permutacija.
    int bits = 0;
    while ((1 << bits) < n) ++bits;
    bitrev_.resize(n);
    for (int i = 0; i < n; ++i) {
        int r = 0;
        for (int b = 0; b < bits; ++b) {
            if (i & (1 << b)) r |= 1 << (bits - 1 - b);
        }
        bitrev_[i] = r;
    }

    // Twiddle faktori za e^{-2πik/N}, k < N/2. Znak se bira u fft().
    cosTab_.resize(n / 2);
    sinTab_.resize(n / 2);
    for (int k = 0; k < n / 2; ++k) {
        cosTab_[k] = static_cast<float>(std::cos(2.0 * kPi * k / n));
        sinTab_[k] = static_cast<float>(std::sin(2.0 * kPi * k / n));
    }
}

void DemucsDSP::fft(std::vector<float>& re, std::vector<float>& im, int sign) const {
    const int n = DemucsParams::kNFFT;

    for (int i = 0; i < n; ++i) {
        const int j = bitrev_[i];
        if (j > i) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }

    for (int len = 2; len <= n; len <<= 1) {
        const int half = len >> 1;
        const int step = n / len;
        for (int i = 0; i < n; i += len) {
            for (int k = 0; k < half; ++k) {
                const int t = k * step;
                const float wr = cosTab_[t];
                // Twiddle je cos + i*wi. Za forward DFT (e^{-2πikn/N}) treba
                // wi = -sin, za inverzni +sin. sinTab_ drzi +sin(2πk/N), pa je
                // wi = sign * sin sa sign = -1 forward / +1 inverse.
                // (Prva verzija je imala -sinTab_ ovde: realni delovi su bili
                // tacni na 134 dB jer je cos paran, a imaginarni tacno -6.0 dB,
                // sto je potpis obrnutog znaka: greska = 2x signal.)
                const float wi = static_cast<float>(sign) * sinTab_[t];
                const int a = i + k;
                const int b = a + half;
                const float xr = re[b] * wr - im[b] * wi;
                const float xi = re[b] * wi + im[b] * wr;
                re[b] = re[a] - xr;
                im[b] = im[a] - xi;
                re[a] += xr;
                im[a] += xi;
            }
        }
    }
}

void DemucsDSP::reflectPad(const float* x, int n, int left, int right,
                           std::vector<float>& out) {
    out.clear();
    out.reserve(static_cast<size_t>(n) + left + right);
    // x[left], x[left-1], ..., x[1] — bez ponavljanja ivicnog elementa.
    for (int j = 0; j < left; ++j) out.push_back(x[left - j]);
    out.insert(out.end(), x, x + n);
    // x[n-2], x[n-3], ...
    for (int k = 0; k < right; ++k) out.push_back(x[n - 2 - k]);
}

void DemucsDSP::magnitude(const float* left, const float* right, float* out) const {
    const int F = DemucsParams::kFreqBins;
    const int T = DemucsParams::kFrames;
    const int n = DemucsParams::kNFFT;
    const int hop = DemucsParams::kHop;

    std::memset(out, 0, sizeof(float) * 4 * F * T);

    std::vector<float> specPadded, centered;
    std::vector<float> re(n), im(n);
    const float* chans[2] = {left, right};

    for (int c = 0; c < DemucsParams::kChannels; ++c) {
        reflectPad(chans[c], DemucsParams::kSegmentSamples,
                   DemucsParams::kSpecPadL, DemucsParams::kSpecPadR, specPadded);
        const int padded = static_cast<int>(specPadded.size());
        reflectPad(specPadded.data(), padded,
                   DemucsParams::kCenterPad, DemucsParams::kCenterPad, centered);

        const int totalFrames = 1 + padded / hop;    // 340
        const int chRe = c * 2;
        const int chIm = c * 2 + 1;

        for (int f = 0; f < totalFrames; ++f) {
            // trim [2:2+le] — prva dva frejma iz center paddinga se odbacuju.
            const int dataT = f - 2;
            if (dataT < 0 || dataT >= T) continue;

            const int start = f * hop;
            for (int i = 0; i < n; ++i) {
                re[i] = centered[start + i] * hann_[i];
                im[i] = 0.0f;
            }
            fft(re, im, -1);

            // Bin 0 je realan; Nyquist (bin 2048) demucs odbacuje sa [..., :-1, :].
            out[(static_cast<size_t>(chRe) * F + 0) * T + dataT] = re[0] * DemucsParams::kFwdScale;
            out[(static_cast<size_t>(chIm) * F + 0) * T + dataT] = 0.0f;
            for (int k = 1; k < F; ++k) {
                out[(static_cast<size_t>(chRe) * F + k) * T + dataT] = re[k] * DemucsParams::kFwdScale;
                out[(static_cast<size_t>(chIm) * F + k) * T + dataT] = im[k] * DemucsParams::kFwdScale;
            }
        }
    }
}

void DemucsDSP::istftChannel(const float* re_in, const float* im_in, float* out) const {
    const int F = DemucsParams::kFreqBins;
    const int T = DemucsParams::kFrames;
    const int n = DemucsParams::kNFFT;
    const int hop = DemucsParams::kHop;
    const int framesIn = DemucsParams::kFramesIn;      // 340
    const int olaLen = (framesIn - 1) * hop + n;
    const int N = DemucsParams::kSegmentSamples;

    std::vector<float> ola(olaLen, 0.0f);
    std::vector<float> wsum(olaLen, 0.0f);
    std::vector<float> re(n), im(n);

    for (int f = 0; f < framesIn; ++f) {
        const int dataT = f - 2;
        std::fill(re.begin(), re.end(), 0.0f);
        std::fill(im.begin(), im.end(), 0.0f);

        if (dataT >= 0 && dataT < T) {
            re[0] = re_in[0 * T + dataT];              // DC realan
            for (int k = 1; k < F; ++k) {
                re[k] = re_in[static_cast<size_t>(k) * T + dataT];
                im[k] = im_in[static_cast<size_t>(k) * T + dataT];
            }
            // Nyquist (k = 2048) ostaje 0 — demucs ga je odbacio u forward smeru.
            // Hermitska simetrija za bins 2049..4095, da inverzni FFT da realan signal.
            for (int k = 1; k < F; ++k) {
                re[n - k] = re[k];
                im[n - k] = -im[k];
            }
        }
        fft(re, im, +1);

        const int start = f * hop;
        for (int i = 0; i < n; ++i) {
            const float w = hann_[i];
            ola[start + i] += w * re[i] * DemucsParams::kInvScale;
            wsum[start + i] += w * w;
        }
    }

    for (int i = 0; i < N; ++i) {
        const int idx = DemucsParams::kCropOffset + i;
        const float w = wsum[idx];
        out[i] = (w > 1e-8f) ? (ola[idx] / w) : 0.0f;
    }
}

}  // namespace mazut
