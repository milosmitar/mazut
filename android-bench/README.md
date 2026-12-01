# android-bench — kapija faze 0 za Android port

Ovo **nije** aplikacija. To je jedan ekran koji radi samo jedno: meri koliko
traje **jedan segment** htdemucs_6s jezgra na ovom telefonu, kroz ONNX Runtime.

Ceo Android port stoji ili pada na tom broju, pa se meri pre nego što se napiše
bilo šta drugo — bez UI-a, bez audija, bez DSP-a.

**Referenca sa iOS-a** (iPhone 13 mini, Release, Core ML `.cpuAndGPU`):

| | |
|---|---|
| jedan segment (7.8 s audija) | **~720 ms** |
| pesma od 3.5 min | **~22 s** (~9.5× realtime) |

Kako čitati rezultat:

| segment | pesma 3.5 min | ocena |
|---|---|---|
| < 1.5 s | < 45 s | odlično — ide se dalje bez rezerve |
| 1.5–3 s | 45–90 s | prihvatljivo uz jasan progres i rad u pozadini |
| > 3 s | > 2 min | kapija pada → manji model (4-stem), int8, ili drugi plan |

## Pokretanje

```bash
# 1. napravi model (jednom; traje par minuta, skida demucs težine)
cd ../conversion
python3 -m venv .venv
.venv/bin/python -m pip install torch==2.7.0 torchaudio==2.7.0 "numpy<2" demucs \
    coremltools soundfile certifi onnx onnxruntime onnxconverter-common
export SSL_CERT_FILE=$(.venv/bin/python -c "import certifi; print(certifi.where())")
.venv/bin/python export_onnx.py --dump-inputs .      # → HTDemucs6sCore.onnx + mag.bin/mix.bin

# 2. priključi FIZIČKI telefon (adb devices) i pokreni
cd ../android-bench
./bench.sh
```

`bench.sh` zgradi release APK, instalira ga, pushuje model i ispiše rezultat iz
logcat-a. Rezultat se vidi i na ekranu telefona.

### Zašto ne emulator

Emulator izvršava na Mac-ovom CPU-u — broj nema nikakve veze sa telefonom.
Benchmark to sam prepozna i ispiše upozorenje. Na emulatoru je koristan samo kao
provera da ceo put radi (model se učita, izlaz nije NaN).

### Zašto model nije u APK-u

109 MB. Pushuje se adb-om u `/sdcard/Android/data/com.tarmi.mazutbench/files/`
(`bench.sh` to radi sam). `.onnx` je u `.gitignore`.

U pravoj aplikaciji model ionako ne bi išao u APK — skidao bi se na prvom
pokretanju (Play Asset Delivery), da instalacija ostane mala.

## Šta benchmark meri

Za svaki `.onnx` u folderu, kroz nekoliko konfiguracija:

- **CPU EP** sa 1 / 4 / svim jezgrima — pokazuje da li se skalira (na big.LITTLE
  retko linearno)
- **XNNPACK** — realan baseline za CPU
- **NNAPI** — deprecated od API 35, ali ako radi, meri se

Po konfiguraciji ispisuje: vreme učitavanja modela, median i min po segmentu,
× realtime, ekstrapolaciju na pesmu od 3.5 min, zauzetu native memoriju, i sve
pojedinačne iteracije (da se vidi termalno obaranje).

### SNR kolona je važnija od milisekundi

Prva (CPU) konfiguracija je referenca; svaka sledeća dobija **SNR vs CPU** i
oznaku `✗ DJUBRE` ako padne ispod 30 dB, odnosno `✗ NaN/Inf`.

To nije ukras. Na iOS-u je Neural Engine bio ~isto brz a davao **đubre** za ovaj
model (spec −28 dB / time −1.6 dB; vidi "Known traps" u `CLAUDE.md`), i otkriveno
je tek merenjem SNR-a po compute unit-u. Isti rizik postoji za NNAPI i svaki
NPU/GPU EP. **Brz a netačan EP je bezvredan** — ne uzimaj ms bez SNR kolone.

Ako postoje `mag.bin` i `mix.bin` (`export_onnx.py --dump-inputs`), koriste se
kao ulaz, pa su brojevi poredivi između telefona i sa Python stranom. Inače se
generiše deterministični šum (seed 0).

## Poznate zamke u samom buildu

- **Android Studio nosi JBR 25**, a Gradle 8.14.3 ne ume da parsira tu verziju i
  pada sa `IllegalArgumentException: 25.0.2` još pri kompilaciji
  `settings.gradle.kts`. `bench.sh` sam nađe JDK 21 ili 17. U Studio-u:
  Settings → Build Tools → Gradle → **Gradle JDK = 21** (ili 17).
- **Xiaomi / HyperOS (MIUI) blokira `adb install`** sa
  `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user`. Treba uključiti
  Opcije za programere → **"Instaliraj preko USB-a"** (traži Xiaomi račun i
  internet). Alternativa bez toga: APK se pushuje u `/sdcard/Download/`, instalira
  se ručno tapom na telefonu, pa se dalje pokreće `BENCH_SKIP_INSTALL=1 ./bench.sh`.
  Isti telefon odbija i `adb install -g`
  (`INSTALL_GRANT_ALL_REQUESTED_PERMISSIONS`), pa se `-g` ne koristi — aplikacija
  ionako ne traži nijedno runtime dopuštenje.
- Kad su priključeni i telefon i emulator, `bench.sh` sam bira **fizički** uređaj
  (preglasi sa `ANDROID_SERIAL=...`).
- Build je samo `arm64-v8a` — ORT `.so` fajlovi su veliki, a nijedan telefon koji
  nas zanima nije 32-bitni.
- Meri se **release** build. Nije isto kao Swift `-Onone` (inferencija je ionako
  native kod), ali `debuggable=true` košta.

## Stanje (27.11.2026.) — izmereno, faza 0 zatvorena

Model: `conversion/export_onnx.py` → `HTDemucs6sCore.onnx`, 109 MB, fp32, prozor
**7.8 s**. Isti I/O ugovor kao Core ML model (`mag`+`mix` → `spec_out`+`time_out`),
pa Android strana može 1:1 da koristi konstante iz `DemucsDSP.swift`.

Kvalitet (`onnx_check.py --song`, referenca PyTorch @ 7.8 s, SNR po stemu):
59–88 dB — **bolji od Core ML modela** (15.7–59.6 dB; uz ogradu da je taj red
Mac GPU, ne iPhone).

### Izmereno: Redmi Note 14 4G, Helio G99 (MT6789)

| konfiguracija | ms/segment | pesma 3.5 min | native RAM | ishod |
|---|---|---|---|---|
| CPU EP ×1 nit | 13541 | 406 s | 26 MB | |
| CPU EP ×4 niti | 7233 | 217 s | 26 MB | |
| **CPU EP ×8 niti** | **6669** | **200 s** | 26 MB | **najbolje** |
| XNNPACK ×8 | 11688 | 351 s | **3347 MB** | ✗ sporiji + memorija |
| NNAPI | 39419 | 1183 s | 26 MB | ✗ 5.9× sporiji |

iOS referenca ~720 ms → 22 s, dakle **~9× sporije** na ovom telefonu. Niti nisu
rezerva: 4→8 daje samo 8 % (dodatna jezgra su A55).

Helio G99 je dno aktuelnog raspona; flagship bi bio ~2.5–4× brži (50–80 s/pesma).
Drugi telefon nije bio dostupan, pa je raspon procena, ne merenje.

### Sve poluge za brzinu su probane i otpale

| poluga | ishod |
|---|---|
| int8 dynamic / static | ✗ kvalitet uništen (14.6 / −27.9 dB), brzina samo +20 % |
| XNNPACK | ✗ 1.75× sporiji, 3347 MB |
| NNAPI | ✗ 5.9× sporiji, pada na int8 modelu |
| prozor 3.9 s | ✗ kvalitet uništen (piano −15.7 dB) |

Detalji i brojevi u `conversion/README.md`. Neistražena ostaje jedino **GPU osa**
(LiteRT/Vulkan ili ExecuTorch) — a iOS svoju brzinu dobija upravo od GPU-a.

### Pouka koja važi za svako buduće merenje

**Test pariteta na istom prozoru NE sme biti jedini kriterijum kvaliteta.**
Model sa prozorom 3.9 s je protiv PyTorch-a *na 3.9 s* davao 71.1 dB (bolje od
57.4 dB koliko daje model na 7.8 s), a protiv reference na **7.8 s** daje
−15.7 dB na klaviru. Samo poređenje sa referencom na 7.8 s nešto znači.

Isto važi i za SNR kolonu u ovom benchmark-u: ona hvata „ovaj EP daje drugačiji
rezultat od CPU-a", što je iOS-ov ANE nalaz, ali ne hvata „model je sam po sebi
lošiji". Za to je `onnx_check.py --song`.
