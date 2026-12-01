// demucs_dsp.h — STFT/ISTFT za htdemucs_6s, port DemucsDSP.swift na C++.
//
// Isti ugovor kao Swift verzija (Mazut/Separation/DemucsDSP.swift):
// kompleksni STFT se radi ovde, van modela, jer ga ni Core ML ni ONNX graf ne
// nose. Sve konstante su load-bearing — izvedene su u
// conversion/export_onnx.py (dsp_constants) i proverene protiv demucs `_spec`.
//
// Bez eksternih zavisnosti: FFT je ugradjen (radix-2, kompleks-u-kompleks).
// Namerno NE replicira vDSP-ov packed real-FFT raspored (even/odd u re/im,
// Nyquist u imagp[0]) — tu je lako pogresiti u znaku i faktoru 2. Kompleksni
// FFT je 2× posla, sto je ovde nevazno: na Androidu je inferencija ~6600 ms po
// segmentu, a DSP reda 100 ms, pa i 5× sporiji DSP ostaje ~10 % ukupnog.
//
// Verifikacija: dsp_test.cpp protiv conversion/fixtures/ (SNR ~132 dB,
// isto kao Swift strana).

#pragma once

#include <cstddef>
#include <vector>

namespace mazut {

// Parametri za prozor od 7.8 s @ 44100 Hz. Prozor se NE skracuje: 3.9 s je
// izmeren i rusi kvalitet (klavir -15.7 dB) bez ikakvog dobitka u brzini na
// ARM-u — vidi conversion/README.md.
struct DemucsParams {
    static constexpr int kNFFT = 4096;
    static constexpr int kHop = 1024;
    static constexpr int kFreqBins = 2048;      // posle [..., :-1, :]
    static constexpr int kSampleRate = 44100;
    static constexpr int kSegmentSamples = 343980;
    static constexpr int kFrames = 336;         // le = ceil(N/hop)
    static constexpr int kStems = 6;
    static constexpr int kChannels = 2;

    static constexpr int kSpecPadL = 1536;      // hop/2*3
    static constexpr int kSpecPadR = 1620;      // kSpecPadL + kFrames*kHop - kSegmentSamples
    static constexpr int kCenterPad = 2048;     // kNFFT/2
    static constexpr int kTotalFrames = 340;    // 1 + (N + padL + padR)/hop
    static constexpr int kCropOffset = 3584;    // kCenterPad + kSpecPadL
    static constexpr int kFramesIn = 340;       // kFrames + 4

    // torch.stft(normalized=True): X[k] = (1/sqrt(N)) * sum w[n] x[n] e^{-2πikn/N}
    // Swift koristi 1/128 jer vDSP_fft_zrip vraca 2× pravi DFT; kod obicnog
    // kompleksnog FFT-a faktora 2 nema, pa je skala 1/sqrt(4096) = 1/64.
    static constexpr float kFwdScale = 1.0f / 64.0f;
    static constexpr float kInvScale = 1.0f / 64.0f;
};

class DemucsDSP {
public:
    DemucsDSP();

    // STFT: mix[2][kSegmentSamples] -> mag, flat [4][2048][336],
    // kanali [L_re, L_im, R_re, R_im] — spremno za ONNX ulaz [1,4,2048,336].
    // `out` mora imati 4*2048*336 elemenata.
    void magnitude(const float* left, const float* right, float* out) const;

    // ISTFT jednog kanala. `re`/`im` su flat baferi duzine kFreqBins*kFrames,
    // indeksirani `k * kFrames + t` (isti raspored kao spec_out po kanalu, bez kopiranja).
    // `out` mora imati kSegmentSamples elemenata.
    void istftChannel(const float* re, const float* im, float* out) const;

private:
    // Reflect pad bez ivicnog elementa (kao torch pad_mode="reflect").
    static void reflectPad(const float* x, int n, int left, int right, std::vector<float>& out);

    // Kompleksni radix-2 FFT in-place. sign = -1 forward, +1 inverse (bez 1/N).
    void fft(std::vector<float>& re, std::vector<float>& im, int sign) const;

    std::vector<float> hann_;        // periodic hann, kNFFT
    std::vector<int> bitrev_;        // bit-reverse permutacija, kNFFT
    std::vector<float> cosTab_;      // twiddle cos, kNFFT/2
    std::vector<float> sinTab_;      // twiddle sin, kNFFT/2
};

}  // namespace mazut
