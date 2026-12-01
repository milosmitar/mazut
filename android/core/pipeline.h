// pipeline.h — ekvivalent DemucsSeparator.separate(url:) u portabilnom C++.
//
// Razlika prema iOS-u koja je NAMERNA: ovde je sve SEKVENCIJALNO.
// Na iOS-u se CPU posao (STFT segmenta i+1, ISTFT segmenta i-1, AAC upis)
// krije za GPU inferencijom segmenta i — to je pipelining koji
// DemucsSeparator pazi da ne pokvari. Na Androidu inferencija radi na CPU-u
// (~6600 ms/segment, izmereno; GPU/NNAPI/XNNPACK su svi otpali), pa bi DSP
// prekrivanjem samo otimao jezgra inferenciji. Zato: jedan segment za drugim.
//
// Inferencija je iza interfejsa, da se pipeline moze testirati na host-u bez
// ONNX Runtime-a — ubacivanjem fixture izlaza (vidi pipeline_test.cpp).

#pragma once

#include <cstdint>
#include <functional>
#include <vector>

#include "demucs_dsp.h"

namespace mazut {

// Jedan segment kroz model. Oblici (flat, bez paddinga):
//   mag      [4 * 2048 * 336]
//   mix      [2 * 343980]      kanal-major
//   specOut  [6 * 4 * 2048 * 336]
//   timeOut  [6 * 2 * 343980]
//
// PAZI na stride: Core ML na iOS-u vraca time_out sa kanal-stride 343984 (ne
// 343980) zbog ×16 poravnanja, i `consume()` u Swiftu cita preko `.strides`.
// Implementacija ovog interfejsa je duzna da izlaz prepakuje u gusti raspored
// pre vracanja — pipeline ispod pretpostavlja guste bafere.
class Inference {
public:
    virtual ~Inference() = default;
    virtual bool run(const float* mag, const float* mix,
                     float* specOut, float* timeOut) = 0;
};

// Prima gotove semplove, sleva nadesno, bez preklapanja. U aplikaciji ovo pise
// u AAC (MediaCodec); u testu skuplja u memoriju.
class StemSink {
public:
    virtual ~StemSink() = default;
    virtual bool write(int stem, const float* left, const float* right, int count) = 0;
};

struct SeparatorConfig {
    // 0.25 = demucs podrazumevano, i stoji ovde zbog merenja a ne nasledjivanja.
    // Prema konvergiranoj referenci (overlap 0.75) greska pada monotono:
    // 0.1 → 0.25 → 0.5 donosi ~4 dB po koraku na svakom stemu koji ima stvarnog
    // sadrzaja, pa 0.1 nije samo drugaciji nego i manje tacan. Najgora
    // apsolutna greska: 0.1 ostavlja -34.7 dBFS na `guitar` (signal -16.5),
    // 0.25 ostavlja -38.8. Cena je ~19 % vise segmenata, placena jednom po
    // pesmi jer se rezultat kesira zauvek.
    double overlap = 0.25;
    // Clamp na [-1, 1] pri normalizaciji, kao u DemucsSeparator.flush.
    bool clamp = true;
};

class Separator {
public:
    explicit Separator(Inference& inference, SeparatorConfig cfg = {});

    // left/right: `total` semplova po kanalu, 44100 Hz.
    // onProgress (opciono) dobija 0..1 posle svakog segmenta.
    bool run(const float* left, const float* right, int total, StemSink& sink,
             const std::function<void(double)>& onProgress = nullptr);

    // Pozicije segmenata: 0, stride, 2*stride, ... dok je < total.
    static std::vector<int> segmentPositions(int total, int stride);

    // Prozor za overlap-add: hann + 1e-3. Taj 1e-3 nije kozmetika — drzi
    // wsum iznad nule na samim krajevima, gde hann pada na 0, pa deljenje
    // ostaje definisano i prvi/poslednji sempl se ne gubi.
    static std::vector<float> olaWindow(int length);

private:
    Inference& inference_;
    SeparatorConfig cfg_;
    DemucsDSP dsp_;
};

}  // namespace mazut
