# android/core — native core za Android (faze 1 i 2)

Portabilan C++17, bez zavisnosti:

| fajl | šta je | ekvivalent na iOS-u |
|---|---|---|
| `demucs_dsp.h/.cpp` | STFT/ISTFT (faza 1) | `DemucsDSP.swift` |
| `pipeline.h/.cpp` | segmentacija, overlap-add, klizni prozor (faza 2) | `DemucsSeparator.separate(url:)` |
| `ort_inference.h/.cpp` | `Inference` nad ONNX Runtime C++ API-jem | Core ML `MLModel` poziv u `DemucsSeparator` |
| `dsp_test.cpp` | STFT/ISTFT protiv fixtures | `stft_dev.swift`, `istft_dev.swift` |
| `pipeline_test.cpp` | spajanje grana + overlap-add | `pipeline_dev.swift` |
| `e2e_test.cpp` | sve to na pravom modelu, na telefonu | `pipeline_dev.swift` |

Kompleksni STFT se radi **van modela**, jer ga ni Core ML ni ONNX graf ne nose.

Ovde je samo DSP. Android aplikacija će doći u `android/app`; `../../android-bench`
je odvojena stvar — harness kojim je izmerena faza 0.

## Namerna razlika prema iOS-u: sve je sekvencijalno

iOS krije CPU posao (STFT segmenta i+1, ISTFT segmenta i−1, AAC upis) **za GPU
inferencijom** segmenta i — to je pipelining koji `DemucsSeparator` pazi da ne
pokvari. Na Androidu inferencija radi **na CPU-u** (~6600 ms/segment; GPU, NNAPI
i XNNPACK su svi izmereni i otpali), pa bi prekrivanje samo otimalo jezgra
inferenciji. Zato: jedan segment za drugim.

Inferencija je iza `Inference` interfejsa, pa se pipeline testira na host-u bez
ONNX Runtime-a i bez telefona.

## Zašto ORT **C++** API a ne Java

Pipeline živi u C++, pa je ovako **jedan JNI prelaz po pesmi**. Kroz Java API bi
`spec_out` (66 MB) i `time_out` (16 MB) prelazili granicu po segmentu — 30× za
pesmu od 3.5 min. AAR `onnxruntime-android` nosi i `onnxruntime_cxx_api.h` i
`jni/arm64-v8a/libonnxruntime.so`, pa to ne traži ništa dodatno:

```bash
./fetch_onnxruntime.sh     # izvuče header-e i .so iz AAR-a u third_party/ (gitignore-ovano)
```

Tenzori **obmotavaju** bafere pipeline-a, bez kopiranja — zato `Session::Run` sa
unaprijed alociranim izlazima, a ne varijanta koja vraća nove `Ort::Value`.

`open()` **proverava** imena, oblike i tipove ulaza i izlaza i pada glasno ako se
ne poklapaju. To nije paranoja: na iOS-u je Core ML vraćao `time_out` sa
kanal-stride 343984 umesto 343980 (×16 poravnanje) i tiho razvaljivao time granu
onome koji to ignoriše, a fp16 izlaz je rušio čitanje kao `Float`
(`EXC_BAD_ACCESS`).

Compute je **CPU EP sa svim jezgrima**, i to nije podrazumevani izbor nego
izmeren: XNNPACK je 1.75× sporiji i traži 3.3 GB, NNAPI 5.9× sporiji. Pročitaj
`conversion/README.md` pre nego što dodaš bilo kakav drugi EP.

## Verifikacija (ovo je cela poenta)

```bash
# jednom: napravi fixtures iz PyTorch-a
cd ../../conversion
.venv/bin/python gen_fixture.py

# pa testiraj port
cd ../android/core
./test.sh           # host:    dsp_test + pipeline_test
./test_device.sh    # telefon: ista dva + e2e_test na pravom modelu preko ORT-a
```

`test.sh` prevodi direktno sa `clang++` — bez CMake-a, jer za tri `.cpp` fajla
nije potreban, a CMake iz Android Studia (`$ANDROID_HOME/cmake/`) nije na PATH-u.
`CMakeLists.txt` postoji zbog Android/NDK builda, gde ga Gradle donosi sam.

`test_device.sh` prevodi NDK-om za arm64, pušta na `/data/local/tmp/mazut` i
pokreće preko `adb shell`. Fixtures (~125 MB) i model (109 MB) se pušuju samo ako
su se promenili. Host test je već arm64 sa istim clang-om, pa device test nije
provera tačnosti nego: (a) da se core prevodi za Android, (b) koliko DSP stvarno
traje na telefonu — broj koji treba za planiranje, jer se na Androidu DSP **ne
krije** za inferencijom.

`e2e_test` meri SNR prema `stems.bin`, koji dolazi iz PyTorch-a, pa u rezultat
ulazi i greška ONNX-a prema PyTorch-u. Zato je prag 40 dB, a ne 100 — očekivano
je ~57–82 dB (izmereno na Mac-u), ne 120+ kao u `pipeline_test`.

Izmereno (Apple Silicon host, Release):

```
=== dsp_test ===
STFT  mag        SNR   134.8 dB   (18 ms)   OK
        L_re / L_im / R_re / R_im   134.8 / 134.7 / 134.9 / 134.8 dB
ISTFT najgori    SNR   127.3 dB   (105 ms za 12 kanala)   OK

=== pipeline_test ===
[1] spajanje grana protiv fixtures   najgori  120.9 dB   OK
[2] overlap-add, 4 segmenta          najgori  151.2 dB   OK
```

`pipeline_test` ima dva testa jer fixtures pokrivaju **samo jedan segment**:

- **[1]** ubacuje fixture izlaze modela (`spec_out.bin`, `time_out.bin`) i poredi
  sa `stems.bin`. Hvata cac indeksiranje i sabiranje spektralne i time grane —
  tačno ono mesto gde je na iOS-u živela stride zamka.
- **[2]** lažna inferencija vraća ulaz kao time granu i nule kao spektralnu, pa
  izlaz **mora** biti identičan ulazu (`Σw·x / Σw = x`). Tako se proveravaju
  pozicije segmenata, prozor, klizni prozor i flush preko više segmenata.

Swift/vDSP strana postiže ~132 dB, dakle port je veran. Prag u testu je 100 dB:
ovaj račun je deterministički, pa sve ispod toga znači **promašenu konstantu ili
konvenciju**, a ne „malo numeričke greške".

## Izmereno na telefonu (Redmi Note 14 4G, Helio G99, arm64, Release)

```
dsp_test       STFT 134.8 dB (85 ms) · ISTFT najgori 127.3 dB (529 ms / 12 kanala)
pipeline_test  [1] 120.9 dB · [2] 151.2 dB
e2e_test       drums 66.5 | bass 56.1 | other 72.7 | vocals 61.2 | guitar 51.3 | piano 85.5 dB

vreme za jedan segment (7.8 s audija), medijana bez warmup-a:
  inferencija  6701 ms
  DSP + ostalo  721 ms   (11 % uz inferenciju)
  ukupno       7423 ms
→ pesma 3.5 min (30 segmenata, sekvencijalno): 223 s
```

Kvalitet je potvrđen na pravom hardveru: najgori kanal 51.2 dB, a Core ML fp16
koji ide u iOS build ima 56.6/53.7 ukupno i pada na 22.7 i 15.7 dB na dva stema
prave pesme. ORT put je **kvalitetniji** od onoga što iPhone danas vrti.

DSP je 6× sporiji nego vDSP na iPhone-u (85 vs 14 ms STFT, 529 vs 96 ms ISTFT) —
ručni radix-2 FFT na slabijem CPU-u. Ali u ukupnoj slici je to 11 % uz
inferenciju, pa optimizacija FFT-a (NEON, pffft) **nije** mesto za trošenje
vremena. Model je i dalje jedini uzak grlić, kao i na iOS-u.

### Hladan start se plaća jednom, ne po segmentu

Prvo merenje je dalo inferenciju **8741 ms**, pa **8590 ms**, a steady state je
**6701 ms** — isto što je bench app merio kroz Java API (6669 ms). Razlika je
straničenje 109 MB težina sa diska pri prvoj inferenciji: ~1.9 s, jednom po
pokretanju procesa.

Bez warmup prolaza bi planski broj bio 285 s umesto 223 s. Proverio sam i da
`adb shell` nije zatvoren u `background` cpuset (jeste root cpuset — `background`
je 0-3, `foreground` 0-7), pa to nije bio uzrok.

## Brzina nije bila problem

19 ms STFT i 127 ms za 12 ISTFT kanala, protiv vDSP-ovih ~14 ms i ~96 ms na
iPhone-u. Ugrađeni FFT je radix-2 kompleks-u-kompleks, bez ikakve zavisnosti —
dvostruko više posla od pravog real-FFT-a, i to je svesna odluka:

- Na Androidu je inferencija **~6600 ms/segment**, a DSP reda 100 ms. I pet puta
  sporiji DSP bio bi ~10 % ukupnog vremena.
- Replicirati vDSP-ov packed real-FFT raspored (even/odd u re/im, Nyquist u
  `imagp[0]`, izlaz 2× veći od pravog DFT-a) znači tri mesta na kojima se gubi
  faktor 2 ili znak. Ne vredi.

Zato nema ni `pffft`/`KissFFT` zavisnosti.

## Zamke na koje sam već naleteo

Prva verzija je imala **obrnut znak twiddle faktora**. Rezultat: realni delovi
tačni na 134.8 dB, imaginarni **tačno −6.0 dB**. To je potpis obrnutog znaka —
ako je `est = -ref`, greška je `2·ref`, pa SNR = 10·log10(1/4) = −6.02 dB.

Zapamti taj broj: **−6.0 dB na pola kanala znači znak, ne numeriku.** `cos` je
paran pa realni delovi prežive, i greška izgleda kao da je „pola koda dobro".

Isti problem je imala i Swift strana (`conversion/stft_dev.swift` ima parametar
`imagSign` sa komentarom „konvencija vDSP vs torch — biramo testom").

### Jedan segment podataka nije jedan segment pipeline-a

Pri `overlap = 0.1` je `stride = 309582`, pa ulaz dužine **tačno jednog**
segmenta (343980) daje **dva** segmenta — drugi je kratak rep od 34398 semplova.
Fixture inferencija vraća isti izlaz bez obzira na poziciju, pa je taj drugi
segment ubacivao pogrešne podatke u rep: prvih 1000 semplova 136 dB, zadnjih
1000 **−4 dB**.

Izgledalo je kao greška u pipeline-u, a bila je u testu. Zato test [1] radi sa
`overlap = 0` i proverava da je stvarno pokrenut jedan segment. Dijagnostika koja
je to pokazala: SNR po opsegu (početak vs rep) — ne ukupan SNR, koji je samo
pokazivao „8 dB" i ništa nije govorio o tome gde.

## Konstante

Sve su u `demucs_dsp.h` i važe za prozor **7.8 s**. Izvedene su u
`conversion/export_onnx.py` (`dsp_constants`), koji ih proverava protiv onoga što
demucs `_spec` zaista vrati.

Prozor se **ne menja**: 3.9 s je izmeren i ruši kvalitet (klavir −15.7 dB), a na
ARM-u ne donosi ni brzinu (skaliranje je tačno linearno sa T). Detalji u
`conversion/README.md`.

Jedina razlika u skali prema Swift verziji: `kFwdScale = 1/64`, ne `1/128`.
Swift-ovih `1/128` kompenzuje to što `vDSP_fft_zrip` vraća 2× pravi DFT; običan
kompleksni FFT tog faktora nema.

## Za Android

`CMakeLists.txt` gradi `mazut_dsp` statičku biblioteku i za NDK (test se tada ne
gradi — na telefonu se poziva preko JNI-ja). NDK još **nije instaliran** na ovoj
mašini (`~/Library/Android/sdk/ndk` je prazan).

Verifikacija na uređaju je niskog prioriteta: host je takođe arm64 i isti clang,
pa su float rezultati praktično identični. Pravi razlog da se ovo prevede za
Android je integracija, ne provera tačnosti.
