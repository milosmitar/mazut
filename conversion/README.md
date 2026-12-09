# Mazut — Demucs → Core ML konverzija

Konverzija modela **htdemucs_6s** (Demucs v4, 6 stemova) u Core ML, za on-device
separaciju u Mazut aplikaciji.

## Model

- `htdemucs_6s` izlaz: **`drums, bass, other, vocals, guitar, piano`** (potvrđeno)
- samplerate: **44100 Hz**, kanali: **2 (stereo)**
- segment: **7.8 s** (transformer zahteva fiksnu dužinu ulaza → 343980 sample-ova)

Redosled stemova se poklapa sa `StemKind` enum-om u aplikaciji.

## Setup

```bash
cd conversion
python3.12 -m venv .venv
.venv/bin/python -m pip install --upgrade pip
.venv/bin/python -m pip install torch demucs coremltools soundfile numpy
```

Napomena: instalirani torch 2.12 noviji je nego što coremltools 9.0 zvanično
podržava (do 2.7). Ako konverzija puca na nepoznatim op-ovima, spustiti torch
na 2.7.x.

## Pokretanje

```bash
.venv/bin/python convert_demucs.py
```

## Status / nalazi (korak 1 — feasibility)

### Okruženje koje radi za konverziju
- Python **3.12** (ne 3.13)
- **torch==2.7.0** + **torchaudio==2.7.0** (coremltools 9.0 testiran samo do torch 2.7)
- **numpy<2** (1.26.4) — numpy 2.x ruši coremltools na `int(x.val)` cast-u
- demucs 4.0.1, coremltools 9.0

### Performanse (ohrabrujuće)
- PyTorch forward na **CPU: ~2 s za 7.8 s** zvuka. Model je lak → na Neural Engine-u
  realno znatno brže. On-device separacija je izvodljiva.

### Prepreka: STFT / kompleksni tensori
Puna konverzija puca na op-u 103:

```
ValueError: slice_by_index ... got tensor[1,2,2049,340,complex64]
```

htdemucs interno radi `torch.stft` → **complex64** spektrogram. Core ML (MIL) ne
podržava kompleksne tensore. Sve PRE STFT-a se konvertuje čisto (prošlo 103 op-a).

### Zaključak → Strategija B
STFT/ISTFT izbaciti iz modela i raditi ih u Swiftu (Accelerate/vDSP), a u Core ML
konvertovati samo realno neuronsko jezgro:

1. Patch-ovati htdemucs `_spec`/`_ispec` da model PRIMA već izračunat realni
   spektrogram (cac: realni+imag kao 2 kanala) i waveform, umesto da sam radi stft.
2. Model izbacuje maskiran spektar (realan) → ISTFT u Swiftu → + time-branch izlaz.
3. Konvertovati taj „core" model (bez stft/istft) u Core ML.

Ovo je netrivijalan posao (zahteva razumevanje htdemucs internih funkcija), ali je
standardan put za on-device Demucs.

### ✓ Strategija B implementirana i validirana (Python strana)

- `convert_core.py` — konvertuje realno jezgro u `HTDemucs6sCore.mlpackage`.
  - `torch.backends.mha.set_fastpath_enabled(False)` (inače pukne na
    `_native_multi_head_attention`).
  - **`compute_precision=FLOAT32`** je OBAVEZNO. Default fp16 ruši kvalitet
    (time grana → 2.4 dB SNR = šum). fp32 → ne radi na Neural Engine-u (ANE je
    fp16-only), pa `compute_units=CPU_AND_GPU`. Za offline obradu ok.
- `verify_core.py` — numerička provera:
  - Core ML core vs PyTorch core: **spec 119 dB, time 114 dB**
  - Cela rekonstrukcija vs originalni `demucs.forward`: **121 dB** (≈ identično)
- Model: **142 MB** (fp32). fp16 bi bio 72 MB ali neupotrebljiv za ovaj model.

### I/O ugovor modela (za Swift)

```
ulazi:   mag [1,4,2048,336] (realni cac spektrogram),  mix [1,2,343980]
izlazi:  spec_out [1,6,4,2048,336] (realni cac),        time_out [1,6,2,343980]
stem[i] = ISTFT(view_as_complex(spec_out[:,i])) + time_out[:,i]
redosled: drums, bass, other, vocals, guitar, piano
```

### STFT parametri koje Swift (vDSP) mora verno replicirati

- `spectro`: `torch.stft(x, n_fft=4096, hop=1024, window=hann(4096), win_length=4096,
  normalized=True, center=True, return_complex=True, pad_mode='reflect')`
  → uzeti `[..., :-1, :]` (2049→2048 freq bina).
- `_spec` dodatni padding: `pad = 1536`; ulaz se reflect-paduje na
  `(pad, pad + le*hop - N)` gde `le = ceil(N/hop)`; pa frame trim `z[..., 2:2+le]`.
- `_magnitude` (cac): kompleks → realno, `view_as_real` + permute → 2*C kanala
  (stereo → 4 kanala: re_L, re_R, im_L, im_R po permute redosledu).
- `normalized=True` znači skaliranje sa `1/sqrt(n_fft)` — pažljivo uskladiti.
- `_ispec`: inverzno (F.pad freq +1 i time ±2, pa istft, pa trim na length).

### Optimizacija veličine (`optimize_model.py`)

Kvantizacija SAMO težina, račun ostaje fp32 (suprotno od fp16 računa koji je ubio kvalitet):

| Varijanta | Veličina | spec SNR | time SNR |
|-----------|----------|----------|----------|
| fp32 baseline | 142 MB | 119 dB | 114 dB |
| int8 linear (sym/asym) | ~37 MB | ~27-29 dB | ~24-29 dB |
| palette 8-bit | 37 MB | 29 dB | 24 dB |
| palette 6-bit | 28 MB | 16 dB | 16 dB |
| palette 4-bit | 19 MB | -0.5 dB | 5 dB |

Zaključak: prosta post-training kvantizacija staje na ~37 MB / ~28 dB. Za bolji
kompromis trebalo bi mixed-precision (osetljivi slojevi fp32) ili QAT (retrening).
SNR je meren na random šumu (pesimistično) — na pravoj muzici treba slušni test.
Alternativa: fp32 model hostovati i skinuti pri prvom pokretanju (bez app bloat-a).

### Slušni test na pravoj muzici (`listen_test.py`)

fp32 vs int8, ista pesma, isti chunker → izoluje efekat kvantizacije. Na pravoj
muzici int8 je znatno bolji nego što ~28 dB na šumu sugeriše:

- Prisutni instrumenti: drums ~32 dB, bass ~41 dB, guitar ~25 dB SNR — čisto.
- int8 dodaje konstantan šumni prag ~−55..−68 dBFS (apsolutno tiho).
- Prazni stemovi (nema vokala/klavira u pesmi) pokazuju „negativan SNR" jer je
  referenca tišina — ali leakage je na ~−68 dBFS, praktično nečujno.

→ Odluka: **int8 (37 MB) je dovoljno dobar za bundlovanje u app.**
Fajlovi za A/B: `conversion/listen_test/{fp32,int8}_<stem>.wav`.

### ✓ Swift DSP verifikovan (van Xcode-a, protiv fixtures)

`stft_dev.swift` i `istft_dev.swift` — razvijeni kao macOS CLI, provereni protiv
`fixtures/` (gen `gen_fixture.py`):

- **STFT** (mix → mag): **132 dB** SNR vs PyTorch `_spec`+`_magnitude`.
- **ISTFT** (spec_out → waveform): **132.7 dB** SNR vs PyTorch `_ispec`.

Ključne konstante (potvrđene):
- forward bins: `vDSP_fft_zrip` FORWARD, skala `1/(2·√nFFT) = 1/128`, imagSign **+1**.
- inverzni: `vDSP_fft_zrip` INVERSE, skala **`1/√nFFT = 1/64 = 0.015625`**, imagSign **+1**.
- reflect pad bez ivice; hann periodic; cac kanali [L_re, L_im, R_re, R_im].
- frame trim `[2:2+le]`; ISTFT crop offset `nFFT/2 + 1536 = 3584`, dužina N.

### ✓ App integracija — GOTOVO i verifikovano

1. ✓ `vDSP` STFT/ISTFT → `Mazut/Separation/DemucsDSP.swift`.
2. ✓ Chunking 7.8 s + overlap-add (hann, 0.25) → `DemucsSeparator.swift`.
3. ✓ Core ML wrapper: mag+mix → spec_out+time_out.
4. ✓ Dugme „Razdvoj pesmu" → 6 .wav → `StemMixerEngine`.
5. ✓ `HTDemucs6sCore.mlpackage` u app folderu (synchronized group, auto-bundle).

**End-to-end provera** (`pipeline_dev.swift`, STFT→CoreML→ISTFT+time vs `stems.bin`):
svi stemovi **81–124 dB**, greška na −140..−159 dBFS (ispod fp32 praga). Korektno.

### ⚠ Stride/padding zamka (Core ML izlazi)

Core ML MLMultiArray izlazi NISU nužno kontinualni. `time_out [1,6,2,343980]` ima
kanal-stride **343984** (padding na poravnanje ×16), ne 343980. `spec_out` jeste
kontinualan (336, 2048 deljivi sa 16). MORA se čitati preko `.strides`, inače je
time grana polomljena (~2 dB) dok spektralna izgleda ok — podmukao bug.

### ✓ fp16 model + ANE istraga + nalaz o brzini (2026-06)

Cilj je bila brzina. Redosled saznanja (sve mereno na iPhone 13 mini):

**1. Model precision (`convert_mixed.py`, `snr_check.py`).** SNR mixed/fp16 modela
vs PyTorch core, **po compute unit-u**:

| Compute unit | spec SNR | time SNR |
|--------------|----------|----------|
| CPU_ONLY     |  26.6 dB |  23.9 dB |
| **CPU_AND_GPU** | **57.4 dB** | **54.1 dB** |
| ALL (ANE)    | **−28 dB** | **−1.6 dB** |

- **fp16 na CPU_AND_GPU je odličan (54 dB)** — stari nalaz „fp16 ubija time granu
  (2.4 dB)" više NE važi (coremltools 9 + iOS18 drži fp16 akumulaciju u fp32 na GPU).
- **ANE (`.all`) daje smeće** — i sa punim fp16 i sa mixed-precision (fp32 ostrva).
  Pošto i čist fp16 puca na ANE, ni podela na dva modela ne bi pomogla. **ANE put je
  zatvoren za ovaj model.** Ostaje `computeUnits = .cpuAndGPU`.
- **fp16 model MORA imati fp32 izlaze** (`ct.TensorType(dtype=np.float32)`), inače Swift
  `consume()` čita Float16 kao Float32 → `EXC_BAD_ACCESS`. Interni račun ostaje fp16.
- Izabran **fp16** (72 MB) umesto int8 (37 MB): brži GPU (~720 vs ~1000 ms/seg) i bolji
  kvalitet (54 vs ~28 dB). int8 ostaje opcija ako je veličina app-a kritična.

**2. Profil i pravo usko grlo (`bench_istft.swift`).** U **Release**-u je obrada
**GPU-bound**: ~720 ms/seg, ~22 s za 3.5-min pesmu (~9.5× realtime). Po segmentu:
GPU ~720 ms | STFT ~14 ms | ISTFT ~96 ms | AAC upis ~77 ms.

> ⚠ **PROFILIŠI ISKLJUČIVO U RELEASE.** Swift `-Onone` (Debug) naduvava vDSP DSP petlje
> (STFT/ISTFT) **~50–60×** (ISTFT 96 ms → ~5600 ms), pa separacija lažno izgleda
> CPU/ISTFT-bound. `bench_istft.swift` (`-O`) pokazuje ISTFT ~12 ms na RAM-u → algoritam
> nije problem. Cela jedna istraga je potrošena jureći taj Debug artefakt.

**3. App-side popravke** (`DemucsSeparator`): kopija `spec_out` u kontinualni RAM pre
ISTFT-a (izbegava strided pristup GPU-backed izlazu), paralelni AAC upis 6 stemova,
razdvojeni profiling tajmeri.

### ✓ fp16 regresija na macOS 27: `reduce_mean` mora u fp32 (2026-11)

Isti (bit-identičan) fp16 model koji je u junu merio spec 57 / time 54 dB, na macOS
27.0.1 meri **spec 10.2 dB** / time 53.9 dB (`snr_check.py`, CPU_AND_GPU). Na pravoj
pesmi „other" stem je bio na −35 dB, a vocals/guitar na 3–5 dB. Uzrok nije model:
sveža konverzija daje isto, a fp32 graf je i dalje ispravan (spec 120 / time 114 dB).
Novi Core ML runtime više ne drži fp16 redukcije dovoljno tačne, pa normalizacije
(mean/std nad `mag`-om sa 2.75M elemenata i GroupNorm-ovi) ruše spektralnu granu.

`fp16_bisect.py` konvertuje varijante sa pojedinim tipovima op-ova u fp32:

| Varijanta (fp32 op-ovi) | spec | time | GPU ms (Mac) |
|---|---|---|---|
| sve fp16 | 10.2 | 53.9 | 51 |
| **`reduce_mean` (152 op-a)** | **56.6** | **53.7** | 50 |
| reduce + sqrt/real_div/layer_norm | 53–57 | 37–54 | 50 |

**Ispravka:** `convert_mixed.py --full-fp16` sada ostavlja `reduce_mean` u fp32, bez
gubitka brzine na Mac GPU-u. Brzinu na iPhone-u treba potvrditi
(`[Mazut] profil/segment` log, Release). CPU_ONLY i dalje daje loš rezultat (10/13 dB),
ali aplikacija ga ne koristi.

`onnx_check.py` poredi ovaj model sa ONNX eksportima trećih strana (kandidati za
Android). Promenljiva `MAZUT_COREML=<putanja>` bira Core ML model za poređenje.

### ✓ Faza 0 za Android: ONNX eksport istog jezgra (2026-11-27)

Android nema Core ML, pa `export_onnx.py` eksportuje **isto** jezgro (`CoreWrapper`
iz `convert_core.py`) u ONNX, sa **identičnim I/O ugovorom** — `mag` + `mix` →
`spec_out` + `time_out`, prozor 7.8 s, T=336, N=343980. Zato Android strana može
1:1 da preuzme sve konstante iz `DemucsDSP.swift` (`invScale` 1/64, pad/crop
offseti, cac redosled kanala).

**Sa jednim izuzetkom: `fwdScale`.** Ovde je 1/128 = 1/(2·√nFFT), gde ta dvojka
dolazi od `vDSP_fft_zrip`, koji vraća pakovani realni FFT sa dvostrukim
amplitudama. Port koji koristi običan kompleksni FFT (kao
`android/core/demucs_dsp.cpp`) mora uzeti **1/64**. Prepisan 1/128 daje
ravnomernu grešku od 6 dB na celoj spektralnoj grani.

Sopstveni eksport, a ne third-party sa HuggingFace-a (`onnx_check.py`), upravo
zbog toga: kontrolišemo dužinu prozora. `aw39` radi na 3.9 s → drugi T → sve
DSP konstante bi se morale preračunati.

**Prepreka: `MultiheadAttention`.** Za Core ML je bilo dovoljno
`torch.backends.mha.set_fastpath_enabled(False)`. ONNX eksporter pada i na
razloženoj verziji:

```
SymbolicValueError: Unsupported: ONNX export of transpose for tensor of unknown rank
  ... _in_projection_packed / multi_head_attention_forward
```

`F.multi_head_attention_forward` radi packed q/k/v projekciju preko
chunk/unsqueeze nad tenzorima kojima trace izgubi rank. Rešenje je `mha_onnx.py`:
`ExplicitMHA` nosi iste težine, ali računa eksplicitno (linear → reshape →
matmul → softmax → matmul), sa poznatim dimenzijama. 10 instanci u htdemucs_6s.
Ekvivalencija se proverava pri svakom eksportu: **spec 125 dB / time 116 dB**
(assert pada ako je < 100).

**Rezultat (fp32, 109 MB):**

| | spec | time | najgori stem |
|---|---|---|---|
| ONNX fp32 (ORT CPU) | **82.2** | **75.5** | 57.4 dB |
| Core ML fp16 (isporučen, iOS) | 56.6 | 53.7 | — |

Dakle ONNX jezgro je **kvalitetnije od onoga što iOS trenutno isporučuje**.
Veličina je problem (109 MB fp32 vs 72 MB fp16 Core ML), ali u pravoj aplikaciji
model ionako ne bi išao u APK — skidao bi se na prvom pokretanju.

Isto potvrđuje i `onnx_check.py` (koji meri **SNR po stemu na finalnom audiju**,
dakle drugu metriku od tabele gore — isti harness, isti segment, isti Mac):

```
  model       window   min SNR  mean SNR   ms/seg    ×RT
  ours          7.8s     57.4      67.4      1523    5.1
  coreml        7.8s     20.3      34.1       277   28.2
```

Uz dve ograde: `coreml` red je Mac GPU (`CPU_AND_GPU`), ne iPhone, a mlpackage u
radnom stablu ima necommitovane izmene — nije nužno isporučeni model. `ms/seg`
ovde ne znači ništa za telefon.

**fp16 ne radi, i ne treba (još).** Obe varijante (sa i bez `ReduceMean` zaštite)
daju **NaN na svim izlazima**. Ne pomaže blokiranje normalizacija
(`ReduceMean`/`Sqrt`/`Div`/`Sub`/`InstanceNormalization`), trigonometrije
pozicionog embeddinga (`Sin`/`Cos`/`Exp`/`Pow`) ni `Erf`/`Mul`/`Add` — NaN
ostaje. Nije lokalizovano; treba per-node dump izlaza.

Nije prioritet jer na **ORT CPU EP-u fp16 nije brži**: 1329 ms vs 1326 ms za
fp32 (Mac, isti segment) — CPU kernel ionako računa u fp32. fp16 ima smisla tek
kad u igru uđe EP koji ga zaista računa (QNN / NNAPI / GPU), i tada ga rešavati
sa tim EP-om pri ruci. Za manji model realna opcija je ORT int8, ne fp16.

Sporedni nalaz: `onnxconverter_common.float16` na ovom grafu pravi model koji se
**ne može učitati** — graf ima `Cast(int64→float)` čvorove iz `x.std()`
(`ReduceProd` broji elemente), a konverter prebaci potrošače u fp16 bez da
ispravi `to` atribut Cast-a. `onnxruntime.transformers.float16` to obrađuje
ispravno; `export_onnx.py` koristi njega.

**Brzina na telefonu — još nije izmerena.** Mac brojevi ne govore ništa o
Androidu. Za to je `android-bench/` (vidi njegov README): release APK bez UI-a
koji meri ms/segment po compute konfiguraciji (CPU 1/4/sve niti, XNNPACK, NNAPI)
i **uz SNR kolonu vs CPU**. SNR tu nije ukras — na iOS-u je ANE bio ~isto brz a
davao đubre (spec −28 dB), pa isti rizik važi za NNAPI i svaki NPU/GPU EP.

Kapija: < 1.5 s/segment odlično, 1.5–3 s prihvatljivo, > 3 s pada
(pesma 3.5 min = 30 segmenata; iOS referenca ~720 ms → ~22 s).

### ✗ Faza 0, merenja na telefonu: sve poluge za brzinu otpale (2026-11-27)

Telefon: **Xiaomi Redmi Note 14 4G** (`24116RACCG`), MediaTek **MT6789 / Helio G99**
(2× A76 + 6× A55, 6 nm, bez upotrebljivog NPU-a), Android 16, 7.8 GB RAM.
Release APK, fiksni ulaz `mag.bin`/`mix.bin`, median od 3 iteracije.

| konfiguracija | ms/segment | pesma 3.5 min | native RAM | ishod |
|---|---|---|---|---|
| CPU EP ×1 nit | 13541 | 406 s | 26 MB | |
| CPU EP ×4 niti | 7233 | 217 s | 26 MB | |
| **CPU EP ×8 niti** | **6669** | **200 s** | 26 MB | **najbolje** |
| XNNPACK ×8 | 11688 | 351 s | **3347 MB** | ✗ sporiji + memorija |
| NNAPI | 39419 | 1183 s | 26 MB | ✗ 5.9× sporiji |

iOS referenca: ~720 ms → 22 s. Dakle **~9× sporije** na ovom telefonu.

Niti nisu rezerva: 4→8 daje samo 8 % jer su dodatna jezgra A55.

**XNNPACK** traži 3347 MB native memorije (CPU EP: 26 MB). Zato je, kad se pušta
kao četvrta konfiguracija u istom procesu, tiho ubijao proces — bez zapisa u
crash baferu i bez `am_kill`, pa je prva dijagnoza („nije memorija") bila
pogrešna; pravi dokaz je sama cifra, vidljiva samo kad XNNPACK prođe sam. Zbog
toga `android-bench/bench.sh` sada pušta **svaku konfiguraciju u svom procesu**.

**int8 (`quantize_onnx_int8.py`) — kvalitet uništen:**

| varijanta | najgori stem | veličina | ms/seg (Mac) |
|---|---|---|---|
| fp32 baseline | 57.4 dB | 109 MB | 1312 |
| int8 dynamic (MatMul) | 14.6 dB | 59 MB | 1098 |
| int8 static QDQ | **−27.9 dB** | 37 MB | 1043 |

Brzinski dobitak je i na Macu bio samo 16–20 %, ne 2–3×. Važna razlika koja se
lako previdi: `quantize_int8.py` (Core ML, isporučivan pre fp16) je radio
**weight-only** kvantizaciju — težine int8, račun fp16/fp32. To daje veličinu,
ne brzinu. Za brzinu treba kvantizovati i **aktivacije**, a to ovaj model ne
podnosi (verovatno ista normalizacija sa ogromnim dinamičkim opsegom koja ruši i
fp16).

**Prozor 3.9 s — kvalitet uništen, i to je bila zamka:**

`export_onnx.py --window 3.9` daje 485 ms/seg na Macu protiv 1312 ms za 7.8 s —
po segmentu 2.7×, ali segmenata je 2× više → neto 1.35×. SNR tog eksporta je
93.1 / 85.3 dB, **bolje** od 7.8 s modela (82.2 / 75.5). To zavarava: taj SNR
meri vernost ONNX grafa PyTorch-u **na istom prozoru** i ne naplaćuje kontekst
koji kraći prozor gubi.

`onnx_check.py --song` referencu uzima od PyTorch-a na 7.8 s i tu se vidi istina
(Judas Priest — Electric Eye, 60 s, SNR po stemu):

| stem | ours (7.8 s) | ours39 (3.9 s) | coreml |
|---|---|---|---|
| drums | 84.0 | 15.3 | 57.3 |
| bass | 84.4 | 18.0 | 58.5 |
| other | 59.9 | **−9.4** | 22.7 |
| vocals | 87.9 | 22.4 | 59.6 |
| guitar | 84.1 | 17.9 | 57.2 |
| piano | 58.9 | **−15.7** | 15.7 |

Negativan SNR = greška glasnija od signala. htdemucs je treniran sa
`segment = 7.8 s` i kraći prozor ne oprašta. **Prozor se ne skraćuje.**

Pouka za svako buduće merenje: test pariteta na istom prozoru NE sme biti jedini
kriterijum. Jedino poređenje sa referencom na 7.8 s nešto znači.

Sporedno, iz iste tabele: naš fp32 ONNX na 7.8 s je **znatno bolji od Core ML
modela** (piano 58.9 vs 15.7 dB, other 59.9 vs 22.7). Uz ograde — `coreml` red je
Mac GPU, ne iPhone, a mlpackage u radnom stablu ima necommitovane izmene.

### Šta je ostalo neistraženo: GPU

Sve izmereno na Androidu je **CPU**. A iOS svoju brzinu dobija od **GPU-a**
(`.cpuAndGPU`), i `README` već kaže da je tamo GPU-bound. Taj put na Androidu
nije ni dotaknut, jer ORT Android AAR nema upotrebljiv GPU EP (NNAPI je mrtav,
QNN je samo Qualcomm — ovo je MediaTek).

Prava opcija je **drugi runtime**: LiteRT (ex TFLite) sa OpenCL/Vulkan GPU
delegatom, ili ExecuTorch sa Vulkan backend-om. To je nova konverziona putanja
(torch → ai-edge-torch / onnx2tf → .tflite), dakle ozbiljan posao, i na ovom
telefonu (Mali-G57 MC2) verovatno ne bi bio dobitak. Ali to je jedina osa koja
objašnjava razliku iOS/Android, pa je i jedina koja zaslužuje ulaganje ako 200 s
po pesmi nije prihvatljivo.

### Preostalo / ideje za brzinu

- Već GPU-bound na `.cpuAndGPU`; dalja brzina znači sam model (ANE je mrtav).
- Eventualno: int8 težine + fp16 račun (37 MB + brz GPU) ako treba manji app.

### Prototip: prepoznavanje akorda iz stemova (`chords_dev.swift`, 2026-12-03)

Samostalni macOS CLI, klasična metoda bez modela („faza 1"). Ovo je **referenca**:
u aplikaciji je prevod `Mazut/Audio/ChordDetector.swift`, koji mora davati identičan
izlaz (v. „U aplikaciji" niže). Svaka promena se prvo meri ovde. Kotlin dolazi posle, na
isti način kao `TempoDetector`: prevod, pa poređenje izlaza dve verzije.

> Odeljci ispod idu hronološki. **Trenutno stanje:** vokal je uključen sa težinom 0.3
> (`Params.vocalsWeight`, isto u aplikaciji), a merni skup ima 6 pesama, prosek 78.1 %
> (tabela „Šest anotiranih pesama" na kraju). Ranije vrednosti su istorija.

```bash
swiftc -O chords_dev.swift -o /tmp/chords_dev        # -O obavezno
/tmp/chords_dev --synth                               # sintetika sa poznatim akordima
/tmp/chords_dev "<App Support>/MazutStems/<hash>"     # keš aplikacije (bass.m4a …)
/tmp/chords_dev listen_test/onnx --prefix pytorch_ --lab ref.lab --lab-out est.lab
```

Ulaz: harmonski deo = guitar + piano + other + vocals × 0.3 (`--vocals w`; do
merenja na 6 pesama podrazumevano je bilo 0). Koren daje bas stem, a udarce drums stem. Postupak:

1. Tempo, kopiran iz `TempoDetector.swift`.
2. Udarci dinamičkim programiranjem (Ellis 2007).
3. Štimovanje iz spektralnih vrhova.
4. Hroma: polutonski spektar, log kompresija, beljenje ±6 polutonova, usrednjeno po udarcu.
5. Ocena: korelacija sa šablonom koji uključuje alikvote, bonus kad bas svira ton
   akorda (koren 1, terca ili kvinta 0.4, za obrtaje) i mali bonus za akorde iz tonaliteta.
6. Viterbi sa kaznom za promenu akorda.

Rečnik je 12 dur + 12 mol + N. Za 60 s zvuka analiza traje oko 0.05 s.

Šta je izmereno:
- **Sintetika** (96 BPM, štimovanje namerno pomereno +30 centi, obrtaj C/E, promene
  na pola takta, tišina na kraju): **99.6 %** majmin. Tempo 96.0, štimovanje +29 centi,
  tonalitet G dur. Prve dve greške su ispravljene:
  - C/E je čitan kao Em, dok je bonus za bas važio samo za koren.
  - Rep prethodnog akorda je „punio" prvi tihi udarac.
- **Prava pesma** (`listen_test/onnx`, 60 s, nepoznata pesma, bez anotacije): blues u
  E (E 15 udaraca, A 17, E 16), zatim C A D B Em. Nezavisna provera, dominantna klasa
  tona u bas stemu po odsečku (numpy), se slaže: E/B, A, E/B, C, A, D, B. To je
  provera korena, **ne i tačnosti dur/mol**.

**Parametri u `Params` nisu podešeni na pravoj muzici.** Sintetika ne može da ih
podesi, jer joj šablon sa alikvotima 1/h odgovara po konstrukciji. Sledeći korak je
nekoliko pesama sa javnim anotacijama (Isophonics: Beatles, Queen; McGill Billboard).
Te pesme treba razdvojiti, pustiti `--lab`, pa tek onda menjati parametre. Na
MIREX-u klasične metode daju oko 65–75 % majmin, a neuronske oko 80–85 %.

**Prvo merenje na anotiranoj pesmi** (2026-12-03): Queen, „I Want It All". Referenca je
Isophonics, Greatest Hits II, pesma 04
(`https://isophonics.net/files/annotations/chordlab/Queen/Greatest%20Hits%20II/04%20I%20Want%20It%20All.lab`,
241.9 s; mp3 korisnika je 241.4 s). Stemovi su dobijeni sa
`demucs -n htdemucs_6s --overlap 0.25` (isti model i overlap kao u aplikaciji).

| podešavanje | majmin | koren |
|---|---|---|
| podrazumevano, `--offset 0` | 63.8 % | 66.2 % |
| `--offset 0.3` (mp3 kasni ~0.3 s za CD-om) | **72.6 %** | 75.9 % |
| `--offset 0.3 --vocals 0.3` | 75.1 % | 81.5 % |

- **Offset je osobina snimka, ne metode.** Krivulja ima jasan vrh na 0.3 s (±1 s pada na
  31–61 %). Pre poređenja uvek proveriti offset na nekoliko vrednosti.
- **Vokal pomaže** jer je uvod pesme a cappella: anotacija tu ima Bm G A, a gitare i
  bas su na −80 dBFS. Težina 0.3 je **izabrana na istoj pesmi**, pa nije dokazana. Treba je
  proveriti na drugim pesmama pre nego što postane podrazumevana.
- **Preostale greške:**
  - dur/mol na istom korenu (Bm → B 7.8 s, A → Am 6 s), što bi pomogla bolja hroma;
  - susedni akordi pomereni za udarac;
  - akordi kraći od jednog udarca: 28.7 s od 241.9 s anotacije. Analiza po udarcu ih ne
    može uhvatiti; trebala bi analiza po pola udarca.

**Druga pesma, „Friends Will Be Friends"** (Isophonics GH II, pesma 15; mp3 248.9 s =
anotacija 248.9 s, offset 0 sa oštrim vrhom). Od ostale četiri pesme sa GH II koje
korisnik ima nijedna nije ista verzija kao anotirana (razlike od 20 do 80 s: singl,
album, produžena), pa nisu merljive pomakom.

| podešavanje | IWIA (offset 0.3) | FWBF |
|---|---|---|
| podrazumevano | 72.6 % | **79.4 %** |
| `--vocals 0.3` | 75.1 % | 80.7 % |
| `--vocals 0.5` | 74.7 % | 81.4 % |

- **Vokal 0.3 pomaže na obe pesme** (+2.5 i +1.3). Tada je podrazumevana vrednost
  ostala 0, jer su dve pesme bile premalo. *(Kasnije: na 6 pesama potvrđeno, sada 0.3.)*
- **Bas mreža** (`--bass-weight` 0…1 × `--bass-inv` 0.4…1) pomera rezultat za ±2–3
  poena, i to u suprotnim smerovima na dve pesme. Ni potpuno isključen bas ne košta više od
  ~1 poena. Podrazumevane vrednosti (0.6 / 0.4) su na platou, pa nisu menjane.
- **Glavna greška na FWBF su obrtaji:** A/3 → C#m (11 s), A/3 → C# (8 s), B/3 → Ebm/Eb
  (9 s), G/5 → D (10 s). Ne dolaze od bas bonusa (bez basa su iste), nego od hrome:
  u tim delovima harmonski stemovi zaista ističu tercu. Kod klasične metode tu je kraj,
  a sledeća poluga bi bila bolja hroma (NNLS, Mauch 2010) ili neuronski model.

**U aplikaciji (2026-12-03):** `Mazut/Audio/ChordDetector.swift` je prevod ovog prototipa,
sa istim parametrima, a tempo i onset kriva dolaze iz `TempoDetector`-a. Provereno: fajl iz
aplikacije preveden u CLI daje **identične** akorde kao `chords_dev` na obe Queen pesme
(100 % međusobno, isti 72.6 / 79.4 % prema anotaciji), za 0.16 s po pesmi na Mac-u. Svaka
promena ide prvo ovde, meri se, pa se prenosi u aplikaciju uz `ChordDetector.version += 1`.

**Šest anotiranih pesama i vokal kao podrazumevan (2026-12-03).** Merni skup čine
pesme čiji se snimak poklapa sa anotiranim (trajanje ±1 s, oštar vrh krive pomaka):
Queen „I Want It All" (+0.3 s), „Friends Will Be Friends" (0), „Bohemian Rhapsody" (+0.1),
„Fat Bottomed Girls" (−2.0), „You're My Best Friend" (0) i Beatles „Ob-La-Di, Ob-La-Da"
(+2.2; fajl je bio pogrešno nazvan „Ray Conniff", ali vrh od 84 % kaže da je original).
Isključene su obrade, kod kojih kriva pomaka nema vrh: „Bicycle Race" (orkestar,
transponovano, 5 %), „Another One Bites the Dust" (Queen Nation, ravno 28–35 %) i
„Let It Be" (obrada iz filma, 15 s kraća). Skript: `chords_bench.sh`.

| podešavanje | prosek | IWIA | FWBF | Ob-La-Di | Bohemian | Fat Bottomed | Best Friend |
|---|---|---|---|---|---|---|---|
| bez vokala (stari podrazumevani) | 74.9 | 72.6 | 79.4 | 84.0 | 66.0 | 78.8 | 68.8 |
| **`--vocals 0.3` (novi podrazumevani)** | **78.1** | 75.1 | 80.7 | 83.9 | 73.7 | 83.0 | 72.3 |
| `--vocals 0.5` | 78.3 | 74.7 | 81.4 | 84.2 | 73.9 | 82.7 | 72.8 |
| `--switch 0.15` / `0.35` | 74.6 / 74.3 | | | | | | |
| `--bass-weight 0` | 73.8 | | | | | | |
| `--bass-weight 1 --bass-inv 0.7` | 74.7 | | | | | | |

Vokal 0.3 je izabran na IWIA **pre** ostalih pesama, a na četiri nove je potvrđen
(+7.7, +4.2, +3.5, ±0). 0.5 je u granicama šuma, pa je ostala unapred izabrana vrednost.
Kazna za promenu i bas su na platou. Aplikacija: `ChordDetector.version = 2`, a izlaz je
identičan prototipu na svih šest pesama.

### ✗ NNLS hroma ne pomaže (2026-12-03)

`--nnls` (Mauch & Dixon 2010, kao Chordino): okvir polutonskog spektra se rastavlja na
note sa alikvotima (`decay^(h−1)`, Lawson–Hanson NNLS), a hroma je zbir jačina nota.
Ideja je bila da se uklone alikvoti, pa da A prestane da liči na C♯m (peti alikvot A je
C♯) i Bm na B. Na 6 pesama (`chords_bench.sh`):

| varijanta | prosek |
|---|---|
| stara hroma (podrazumevano) | **78.1** |
| `--nnls` (šablon sa alikvotima) | 75.0 |
| `--nnls --harmonics 1` (binarni šablon, alikvote je već skinuo NNLS) | 77.3 |
| `--nnls --no-whiten --harmonics 1` (najbolja NNLS varijanta) | 77.6 |
| `--nnls --nnls-decay 0.6 / 0.8 / 0.9 --harmonics 1` | 77.3 / 76.5 / 72.6 |

Ni ciljane greške se ne smanjuju. FWBF A → C♯m: 15.8 → 17.4 s. IWIA Bm → B: 7.8 → 8.5 s,
A → Am: 6.0 → 7.8 s. Te greške dakle **ne prave alikvoti**: harmonski stemovi u tim
delovima zaista ističu tercu (isti zaključak kao test bez basa). NNLS ostaje u prototipu
kao isključena opcija (`Params.nnls`), a u aplikaciju ne ide.
(Kasnije je u solver dodato blokiranje promenljive koja odmah ispadne, standardno za
Lawson–Hanson, da ne bi vrteo isti indeks do kraja budžeta iteracija. Brojevi su posle
toga **identični**, znači da se to na ovim pesmama nije dešavalo i tabela važi.)

**Zaključak za klasičnu metodu:** podešeni su vokal (+3.2), bas, kazna za promenu i
bonus za tonalitet. Bonus 0.1 daje +0.6, ali u suprotnim smerovima po pesmama, a 0.15 već
obara „You're My Best Friend" za 6 poena. NNLS je isproban i odbačen. Prelazi po krugu
kvinti nisu probani: literatura očekuje 1–3 poena, a ne gađaju dur/mol grešku. Dalji
pomak traži neuronski model. U aplikaciji je za preostale greške ručna ispravka.

Napomena za merenje iz zsh-a: `chords_bench.sh $SONGS $a` sa `a="--nnls --harmonics 1"`
šalje **jedan** argument (zsh ne deli reči), prototip ga ignoriše i daje osnovni rezultat.
Koristiti `${=a}` ili navesti opcije direktno.
