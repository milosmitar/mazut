// ort_inference.h — Inference implementacija nad ONNX Runtime C++ API-jem.
//
// Zasto C++ API a ne Java: pipeline zivi u C++, pa je ovako JEDAN JNI prelaz po
// pesmi. Kroz Javu bi spec_out (66 MB) i time_out (16 MB) prelazili granicu po
// segmentu — 30× za pesmu od 3.5 min.
//
// Header-i i libonnxruntime.so dolaze iz Maven AAR-a; izvuci ih sa
// ./fetch_onnxruntime.sh (rezultat je gitignore-ovan).
//
// Compute: CPU EP sa svim jezgrima. To nije podrazumevani izbor nego IZMEREN —
// XNNPACK je 1.75× sporiji i trazi 3.3 GB, NNAPI 5.9× sporiji (Helio G99).
// Vidi conversion/README.md pre nego sto dodas bilo kakav drugi EP.

#pragma once

#include <memory>
#include <string>
#include <vector>

#include "pipeline.h"

namespace mazut {

class OrtInference : public Inference {
public:
    // threads = 0 → svi dostupni (najbolje izmereno: 8 niti na 8 jezgara,
    // mada 4→8 donosi samo 8 % jer su dodatna jezgra A55).
    OrtInference();
    ~OrtInference() override;

    // Vraca false ako model ne postoji, ne moze da se ucita, ili ako oblici
    // ulaza/izlaza ne odgovaraju ugovoru. Razlog je u lastError().
    // spin = da li niti ORT-ovog pool-a cekaju posao vrteci se (ORT default)
    // ili spavaju. Podrazumevano false, isto kao aplikacija (MazutSeparator.SPIN),
    // da e2e_test/test_device.sh mere ono sto se isporucuje.
    bool open(const std::string& modelPath, int threads = 0, bool spin = false);

    bool run(const float* mag, const float* mix, float* specOut, float* timeOut) override;

    const std::string& lastError() const { return error_; }

    // Trajanje poslednje inferencije u milisekundama (za profilisanje).
    double lastRunMs() const { return lastRunMs_; }

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
    std::string error_;
    double lastRunMs_ = 0.0;
};

}  // namespace mazut
