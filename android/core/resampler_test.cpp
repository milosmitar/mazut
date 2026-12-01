// resampler_test.cpp — provera presempliranja na host-u.
//
// Nema fixtures iz PyTorch-a; referenca je analiticka. Izlazni sempl i
// odgovara trenutku i/outRate, pa se sinusoide mogu izracunati direktno.
// Filtar je centriran (x = 0 za k = halfTaps-1), tako da nema dodatnog
// kasnjenja koje bi trebalo kompenzovati.

#include "resampler.h"

#include <cmath>
#include <cstdio>
#include <vector>

using namespace mazut;

namespace {

constexpr double kPi = 3.14159265358979323846;

double snrDB(const std::vector<float>& ref, const std::vector<float>& est, size_t skip) {
    double sig = 0.0, noise = 0.0;
    for (size_t i = skip; i + skip < ref.size(); ++i) {
        const double r = ref[i], d = r - est[i];
        sig += r * r;
        noise += d * d;
    }
    return noise == 0.0 ? 1e9 : 10.0 * std::log10(sig / noise);
}

std::vector<float> tones(size_t n, int rate, const std::vector<double>& freqs) {
    std::vector<float> v(n);
    for (size_t i = 0; i < n; ++i) {
        double acc = 0.0;
        for (size_t f = 0; f < freqs.size(); ++f) {
            acc += 0.3 * std::sin(2.0 * kPi * freqs[f] * i / rate + 0.4 * f);
        }
        v[i] = static_cast<float>(acc);
    }
    return v;
}

}  // namespace

int main() {
    int failures = 0;

    // ---- [1] 48000 → 44100, najcesci slucaj ----
    {
        const int in = 48000, out = 44100;
        Resampler rs(in, out);
        const std::vector<double> f = {100.0, 1000.0, 5000.0, 15000.0};
        const size_t nIn = in * 4;
        const std::vector<float> src = tones(nIn, in, f);
        const std::vector<float> got = rs.process(src.data(), nIn);
        const std::vector<float> ref = tones(got.size(), out, f);

        const double s = snrDB(ref, got, 200);
        const bool ok = s >= 60.0;
        std::printf("[1] 48000 → 44100   L=%d faza, %d koeficijenata\n", rs.phases(), rs.taps());
        std::printf("    izlaz %zu semplova (ocekivano %zu)\n", got.size(), rs.outputLength(nIn));
        std::printf("    SNR %7.1f dB   %s\n", s, ok ? "OK" : "✗ PAD");
        if (!ok) ++failures;
    }

    // ---- [2] bez presempliranja ----
    {
        Resampler rs(44100, 44100);
        const std::vector<float> src = tones(1000, 44100, {440.0});
        const std::vector<float> got = rs.process(src.data(), src.size());
        bool same = rs.passthrough() && got.size() == src.size();
        for (size_t i = 0; same && i < src.size(); ++i) same = (got[i] == src[i]);
        std::printf("\n[2] 44100 → 44100   %s\n", same ? "identicno, OK" : "✗ PAD");
        if (!same) ++failures;
    }

    // ---- [3] pojacanje: konstanta mora da ostane konstanta ----
    {
        Resampler rs(48000, 44100);
        const std::vector<float> src(48000, 0.5f);
        const std::vector<float> got = rs.process(src.data(), src.size());
        double worst = 0.0;
        for (size_t i = 500; i + 500 < got.size(); ++i)
            worst = std::max(worst, std::fabs(got[i] - 0.5));
        const bool ok = worst < 1e-3;
        std::printf("\n[3] pojacanje na konstanti   najveca greska %.2e   %s\n", worst,
                    ok ? "OK" : "✗ PAD");
        if (!ok) ++failures;
    }

    // ---- [4] ostale frekvencije koje se srecu ----
    {
        std::printf("\n[4] ostale frekvencije:\n");
        const std::vector<double> f = {100.0, 1000.0, 5000.0};
        for (int in : {22050, 32000, 88200, 96000}) {
            Resampler rs(in, 44100);
            const size_t nIn = static_cast<size_t>(in) * 2;
            const std::vector<float> src = tones(nIn, in, f);
            const std::vector<float> got = rs.process(src.data(), nIn);
            const std::vector<float> ref = tones(got.size(), 44100, f);
            const double s = snrDB(ref, got, 300);
            const bool ok = s >= 60.0;
            std::printf("    %6d → 44100  L=%-5d SNR %7.1f dB  %s\n", in, rs.phases(), s,
                        ok ? "OK" : "✗ PAD");
            if (!ok) ++failures;
        }
    }

    std::printf("\n%s\n", failures == 0 ? "✓ resampler je veran" : "✗ resampler NIJE veran");
    return failures == 0 ? 0 : 1;
}
