// resampler.h — presempliranje na 44100 Hz, jer model radi samo na toj frekvenciji.
//
// Na iOS-u ovo radi AVAudioConverter. Android u javnom API-ju nema offline
// resampler: MediaCodec dekodira u sopstvenu frekvenciju fajla i tu se
// zaustavlja. Zato svoj — polifazni windowed-sinc, bez zavisnosti (ista odluka
// kao za FFT u demucs_dsp.cpp).
//
// Alternativa je bila oboe::resampler::MultiChannelResampler, posto Oboe ionako
// treba za mikser u fazi 3. Nije uzeta da core ostane bez zavisnosti i da moze
// da se testira na host-u.
//
// 48000 → 44100 je najcesci slucaj (g = 300, L = 147, M = 160).

#pragma once

#include <cstddef>
#include <vector>

namespace mazut {

class Resampler {
public:
    Resampler(int inRate, int outRate);

    // true kad presempliranje nije potrebno (inRate == outRate).
    bool passthrough() const { return passthrough_; }

    size_t outputLength(size_t inFrames) const;

    // Jedan kanal. Ulaz se citra van granica kao nula (rep se ne odseca).
    std::vector<float> process(const float* in, size_t inFrames) const;

    int taps() const { return 2 * halfTaps_; }
    int phases() const { return L_; }

private:
    int inRate_, outRate_;
    int L_ = 1, M_ = 1;          // outRate/g, inRate/g
    int halfTaps_ = 32;
    bool passthrough_ = false;
    // bank_[p] su koeficijenti za fazu p; 2*halfTaps_ po fazi.
    std::vector<float> bank_;
};

}  // namespace mazut
