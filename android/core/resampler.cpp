#include "resampler.h"

#include <cmath>
#include <numeric>

namespace mazut {

namespace {

constexpr double kPi = 3.14159265358979323846;

double sinc(double x) {
    if (std::fabs(x) < 1e-12) return 1.0;
    const double a = kPi * x;
    return std::sin(a) / a;
}

// Modifikovana Beselova funkcija I0, za Kaiser prozor.
double besselI0(double x) {
    double sum = 1.0, term = 1.0;
    const double hx2 = x * 0.5;
    for (int k = 1; k < 64; ++k) {
        term *= (hx2 / k) * (hx2 / k);
        sum += term;
        if (term < 1e-18 * sum) break;
    }
    return sum;
}

}  // namespace

Resampler::Resampler(int inRate, int outRate) : inRate_(inRate), outRate_(outRate) {
    if (inRate <= 0 || outRate <= 0 || inRate == outRate) {
        passthrough_ = true;
        return;
    }
    const int g = std::gcd(inRate, outRate);
    L_ = outRate / g;
    M_ = inRate / g;

    // Pri smanjivanju frekvencije filtar mora da odseca na IZLAZNOM Nyquist-u,
    // inace se preklapanje vraca kao alias. 0.95 je prelazni pojas: gubi se
    // ~1 kHz na samom vrhu (20.9 kHz za 48→44.1), sto je za muziku bez znacaja.
    const double ratio = static_cast<double>(outRate_) / inRate_;
    const double fc = 0.5 * std::min(1.0, ratio) * 0.95;
    const double beta = 8.6;  // ~90 dB zaustavni pojas

    // Faza p znaci da je izlazni sempl izmedju ulaznih na razmaku p/L.
    // Zato je dovoljno L banaka: pos = i*M/L, pa frac uzima samo L vrednosti.
    const int taps = 2 * halfTaps_;
    bank_.assign(static_cast<size_t>(L_) * taps, 0.0f);
    const double i0beta = besselI0(beta);
    for (int p = 0; p < L_; ++p) {
        const double frac = static_cast<double>(p) / L_;
        for (int k = 0; k < taps; ++k) {
            const double x = static_cast<double>(k - halfTaps_ + 1) - frac;
            const double w = x / halfTaps_;  // Kaiser nosac: |w| <= 1
            double win = 0.0;
            if (std::fabs(w) <= 1.0) {
                win = besselI0(beta * std::sqrt(std::max(0.0, 1.0 - w * w))) / i0beta;
            }
            bank_[static_cast<size_t>(p) * taps + k] =
                static_cast<float>(2.0 * fc * sinc(2.0 * fc * x) * win);
        }
    }
}

size_t Resampler::outputLength(size_t inFrames) const {
    if (passthrough_) return inFrames;
    // Broj i za koje je i*M/L < inFrames, tj. ceil(inFrames*L/M) — ne floor,
    // koji je odsecao poslednji izlazni sempl svake presemplovane pesme.
    const size_t num = inFrames * static_cast<size_t>(L_);
    const size_t m = static_cast<size_t>(M_);
    return (num + m - 1) / m;
}

std::vector<float> Resampler::process(const float* in, size_t inFrames) const {
    if (passthrough_) return std::vector<float>(in, in + inFrames);

    const size_t outFrames = outputLength(inFrames);
    std::vector<float> out(outFrames, 0.0f);
    const int taps = 2 * halfTaps_;
    const long n = static_cast<long>(inFrames);

    for (size_t i = 0; i < outFrames; ++i) {
        // pos = i*M/L; celi deo je bazni ulazni indeks, ostatak je faza.
        const long num = static_cast<long>(i) * M_;
        const long base = num / L_;
        const int phase = static_cast<int>(num % L_);
        const float* h = &bank_[static_cast<size_t>(phase) * taps];

        double acc = 0.0;
        const long start = base - halfTaps_ + 1;
        // Van granica se cita kao nula — bez toga bi prvi i poslednji semplovi
        // nosili skok.
        const long kLo = std::max<long>(0, -start);
        const long kHi = std::min<long>(taps, n - start);
        for (long k = kLo; k < kHi; ++k) acc += static_cast<double>(in[start + k]) * h[k];
        out[i] = static_cast<float>(acc);
    }
    return out;
}

}  // namespace mazut
