# android — Mazut na Androidu

**Prepis, ne port.** Prenosi se ugovor ulaza/izlaza modela, DSP konstante,
arhitektura pipeline-a i težine modela — ništa drugo. Swift kod se ne prevodi.

Stanje: razdvajanje radi i **provereno je na pravoj pesmi** (faze 0–2),
plejer sa šest fejdera radi (faza 3), a ekran sa listom pesama i ekran plejera
sada izgledaju kao na iOS-u. Nema plejlista, A–B petlje, brzine, metronoma ni
pozadinske reprodukcije — to je faza 4+.

```
pesma 219 s → 347 s na Redmi Note 14 4G (Helio G99), overlap 0.25, 38 segmenata
  inferencija ~7800 ms/segment (89 %) · DSP ~1000 ms (10 %) · upis ~80 ms (1 %)
kvalitet prema PyTorch-u (isti overlap 0.25):
  drums 53.8 | bass 65.8 | other 57.2 | vocals 56.2 | guitar 62.0 | piano 38.8 dB
```

Vreme po segmentu varira ±11 % između prolaza (7810–8722 ms na četiri prolaza
iste pesme, termalno), pa poređenje dva podešavanja po zidnom satu traži više od
jednog prolaza po podešavanju.

To je bolje od Core ML fp16 modela koji iOS danas šipuje (56.6/53.7 ukupno, a na
istoj pesmi 22.7 i 15.7 dB na dva stema).

```
android/
  core/       portabilan C++17 bez zavisnosti — DSP, pipeline, ORT, resampler
              verifikuje se na host-u (./core/test.sh) i na telefonu
              (./core/test_device.sh); vidi core/README.md
  app/        Android app: dekodiranje, AAC upis, keš, JNI, UI
  app/.../ui/ Compose ekrani: lista pesama i plejer, izgled preslikan sa iOS-a
  run.sh      build + install + push modela + pokreni + prati log
```

## Pokretanje

```bash
cd android
./run.sh            # sve: build, install, model, pokretanje, log
./run.sh --build-only
```

Traži JDK 21 ili 17 (Android Studio nosi JBR 25, koji Kotlin DSL u Gradle 8.14
ne ume da parsira), NDK i CMake iz SDK-a, i priključen telefon.

## Model se ne pakuje u APK

109 MB u APK-u bi svaki build činilo mučnim za prenos, pa app čita model iz
svog privatnog foldera. `run.sh` ga pušuje sam; ručno:

```bash
adb push conversion/HTDemucs6sCore.onnx \
  /sdcard/Android/data/com.tarmi.mazut/files/HTDemucs6sCore.onnx
```

Bez modela app to i kaže, sa gotovom komandom. Model se pravi sa
`conversion/export_onnx.py` (`*.onnx` je gitignore-ovan).

## Izgled: preslikan sa iOS-a, ne izmišljen

Dva ekrana — lista prethodno razdvojenih pesama i plejer — crtaju isto što i
iOS `ContentView.swift`: ista crvena (`mazut_red`, sRGB 0.627/0.020/0.000 =
`#A00500`), isti tapet (ista slika iz `Assets.xcassets`, zamućena i potamnjena
gradijentom), isti red i iste boje stemova, isti raspored reda u listi
(sličica 44 dp, „IZVOĐAČ - Naslov" podebljano, crveni ugaonik) i ista linija
vremena u plejeru (lenjir sa vremenima + talasna forma + glava za čitanje).

```
ui/Theme.kt         paleta i tapet            ≙ TabBackgroundView + Assets
ui/StemKind.kt      ime, boja, ikona stema    ≙ Stem.swift
ui/LibraryScreen.kt lista + „Dodaj novu"      ≙ libraryTab / SongRow
ui/PlayerScreen.kt  transport, linija vremena, fejderi ≙ playerView / StemRow
SongLibrary.kt      meta.json → lista pesama  ≙ StemCache.library()
Waveform.kt         waveform-v1.bin           ≙ Waveform.swift
```

Vidljiv tekst je **engleski**, kao na iOS-u — i na ekranima i u notifikacijama
i u svakoj poruci greške koja može da stigne do korisnika, uključujući one koje
dolaze iz native sloja (`ort_inference.cpp`, `jni_separator.cpp`). Komentari,
dokumentacija, log linije i adb skripte ostaju na srpskom. `strings.xml` ne
postoji: aplikacija, kao i iOS, nosi jedan jezik, pa tekst stoji u Compose kodu.

Tri stvari koje se lako pokvare pri menjanju:

- **Red prikaza nije red modela.** `StemKind` nabraja stemove iz iOS prikaza
  (vokal, bubnjevi, bas, gitara, klavir, ostalo), a `model` polje nosi indeks u
  izlazu mreže (drums, bass, other, vocals, guitar, piano). Sortiranje
  nabrajanja „da bude uredno" pomerilo bi kanale, a zvuk bi i dalje radio — samo
  bi vokal bio na fejderu bubnjeva.
- **Ikone su ručno pisani `vector drawable`-i, bez `material-icons-extended`.**
  Ceo set ikona je najveći pojedinačni dodatak dex-u u ovom projektu, a trebalo
  je dvadesetak gliva. Nove ikone se dodaju u `res/drawable/ic_*.xml`.
- **Ime pesme ne stoji u `Uri`-ju.** SAF `lastPathSegment` za pesmu iz
  medijateke daje „msf:1000000918"; pravo ime je u
  `OpenableColumns.DISPLAY_NAME` i vadi se upitom (`AudioSource.displayName`).
  `label` ostaje za log i notifikaciju, `displayName` ide u `meta.json`.
- **`meta.json` se piše i na keš-pogodak** (`SongLibrary.saveMeta(...,
  onlyIfMissing = true)`). Ključ keša je heš sadržaja, pa ime pesme ne postoji
  nigde osim u tom fajlu; keš-pogodak je jedini trenutak kad se ime izvornog
  fajla ponovo vidi, i pesme razdvojene pre ove verzije tek tu dobiju ime
  umesto kratkog heša.

Talasna forma se računa pri razdvajanju iz već dekodiranog izvora (jedan
prolaz, zanemarljivo). Za pesme razdvojene ranije pravi se iz samih stemova, u
pozadini pri prvom otvaranju: šest dekodiranja **jedno po jedno**, uz sabiranje
energije po korpi — ceo miks nikad ne stoji u memoriji.

## Kako je podeljeno i zašto

| sloj | gde | zašto tu |
|---|---|---|
| STFT/ISTFT, segmentacija, overlap-add, presempliranje | C++ (`core/`) | verifikuje se na host-u protiv PyTorch fixtures; isti izvor ide i u app |
| ONNX Runtime | C++ (`core/ort_inference.cpp`) | **jedan JNI prelaz po pesmi** umesto 83 MB po segmentu kroz Java API |
| dekodiranje audija | Kotlin (`AudioDecoder`) | `MediaExtractor`/`MediaCodec` su samo u Java API-ju |
| AAC upis | Kotlin (`AacStemWriter`) | `MediaCodec`/`MediaMuxer` su samo u Java API-ju |
| keš, orkestracija, UI | Kotlin | |

Audio prelazi granicu kao **direktan `ByteBuffer`**, pa se ne kopira ni na
ulazu ni na izlazu: native strana Kotlinu daje `NewDirectByteBuffer` koji
pokazuje u bafere pipeline-a.

## Šta treba znati pre menjanja

- **Pipeline je sekvencijalan namerno.** Ne prepisivati iOS preklapanje GPU
  inferencije sa CPU DSP-om: ovde inferencija radi na CPU-u, pa bi preklapanje
  otimalo ista jezgra. Detalji u `core/pipeline.h`.
- **`AacStemWriter.finish()` se MORA pozvati.** `MediaMuxer` bez `stop()` ne
  upiše `moov` atom i `.m4a` ostaje neodsvirljiv. Zato `StemCache.prepare()`
  briše nepotpun keš — polovičan fajl je gori od nikakvog.
- **Keš je po SHA256 sadržaja fajla**, ne po imenu ni po `Uri`-ju: SAF `Uri`
  nije stabilan između pokretanja.
- **Merodavan je izlazni format dekodera**, ne ulazni: `MediaCodec` sme da
  promeni i frekvenciju i broj kanala, pa se oba čitaju iz
  `INFO_OUTPUT_FORMAT_CHANGED`.
- **Baferi koje native daje Kotlinu vaze samo za trajanje poziva.** Sledeći
  segment piše preko istog mesta; čuvanje reference daje tiho pokvaren zvuk.
- **Nikad ne proveravati stemove protiv reference sa drugim `overlap`-om.**
  `conversion/onnx_check.py` koristi `OVERLAP = 0.25` (demucs podrazumevano), a
  obe aplikacije `0.1`. Poređenje preko te razlike je prijavilo `drums` 15.7 dB,
  `other` 4.4 dB i `piano` −0.4 dB za cev koja je stvarno na 53.9/54.9/36.5 dB.
  Model za isti trenutak daje drugi rezultat zavisno od toga gde taj trenutak
  pada u prozoru od 7.8 s, pa drugi stride nije lošiji odgovor nego **drugi**.
  Pre nego što je instrument doveden u pitanje, okrivljena su tri nevina mesta:
  Kotlin konverzija, AAC enkoder i MediaCodec dekoder.
- **AAC dodaje ~2048 semplova (46 ms) kašnjenja.** Svih šest stemova dobije isto,
  pa su međusobno poravnati i mešanje je ispravno — ali su pomereni prema
  originalu. Faza 3 to mora kompenzovati u talasnoj formi i A–B petlji.
  `WavStemWriter` (`--ez wav true`) nema kašnjenje; upravo je on razdvojio
  „enkoder" od „svega ostalog".
- **Preklapanje je 0.25, i to iz merenja.** Prema konvergiranoj referenci
  (overlap 0.75) greška pada monotono: 0.1 → 0.25 → 0.5 donosi ~4 dB po koraku
  na svakom stemu sa stvarnim sadržajem, pa 0.1 nije samo drugačiji nego i
  manje tačan. Apsolutna greška na 0.1 ide do −34.7 dBFS na `guitar` (signal
  −16.5), što nije bezbedno nečujno pod solovanim stemom. Cena je ~19 % više
  segmenata, plaćena jednom po pesmi jer se keširá zauvek.
  `piano` je izuzetak i **nije** stvar preklapanja: na test pesmi sadržaj mu je
  na −55.3 dBFS a greška na −55.4, nepromenjeno kroz sva podešavanja. Pesma
  nema klavir, model emituje šum zavisan od pozicije na nivou „signala" — zato
  mu SNR izgleda katastrofalno a nečujan je.
- **Wake lock je obavezan, ne dodatna mera.** Foreground servis izuzima
  aplikaciju od Doze-a, ali **ne** drži CPU budnim kad se ekran ugasi — bez
  `PARTIAL_WAKE_LOCK` razdvajanje stane na gašenje ekrana.
- **Kako se testira preživljavanje u pozadini na HyperOS-u.** Ekran se ne može
  ugasiti iz adb-a: `input keyevent` traži `INJECT_EVENTS`, a
  `settings put screen_off_timeout` traži `WRITE_SETTINGS` — oba odbijena.
  Forsirati Doze, što je i **stroži** test, jer je deep Doze stanje zbog kojeg
  foreground servis postoji:
  ```bash
  adb shell dumpsys battery unplug && adb shell dumpsys deviceidle force-idle
  adb shell dumpsys deviceidle get deep   # mora biti IDLE dok razdvajanje ide
  adb shell dumpsys deviceidle unforce && adb shell dumpsys battery reset
  ```
  Provereno: 58/58 provera na `deep=IDLE`, razdvajanje gotovo za 339 s.
  Četiri adb operacije su ovde zabranjene: `install -g`, `pm clear`,
  `input keyevent` i `settings put`. Svaka je pojela jedan ciklus otklanjanja
  grešaka — zaobići ih, ne boriti se sa njima.
- **Posle `MediaCodec.flush()` se NE sme zvati `start()`** u sinhronom režimu
  (pravilo važi samo za asinhroni): `flush()` ostavlja kodek u Running stanju i
  `start()` baca `IllegalStateException`, pa nit plejera pukne na prvom
  traženju.
- **Miks se mora odseći na ±1.0.** Nije predostrožnost: AAC dekodiranje prelazi
  1.0 (izmereno: vocals 1.033, guitar 1.025), a suma šest stemova pogotovo.
- **Razdvajanje drži ~2.4 GB native / 4.4 GB PSS** na telefonu sa 4 GB, uz ~700 MB
  u swap-u (popne se do 3.7 GB pa se smiri). Ograničeno je, nije leak, ali je
  blizu ivice i verovatno je izvor ±11 % razlike u vremenu po segmentu.
  Neisproban potez: `threads()` daje 8, a 4→8 donosi samo 8 % brzine, dok ORT
  arena raste po niti.
- **Harness ne može da dodirne ekran** (`INJECT_EVENTS` zabranjen), pa svaka
  funkcija iz UI-a traži prekidač: `--ez play true` pušta odmah,
  `--ez selftest true` prođe kroz solo, mute, glasnoću i traženje. Bez toga se
  ne može proveriti odavde.
- **`worker` i `currentStartId` u servisu su jedno stanje sa dve niti.**
  `onStartCommand` i kraj posla (`finishJob`) moraju biti `@Synchronized`:
  inače radnik postavi `worker = null`, novi zahtev prođe i pokrene sledeći
  posao, a stari radnik ga odmah obori sa `stopForeground` + `stopSelf`. I
  **odbijen** zahtev mora da upiše svoj `startId`, jer `stopSelf(id)` radi samo
  sa poslednjim isporučenim id-om — bez toga servis posle posla ostane
  pokrenut, bez posla i bez notifikacije.
- **Kratak upis u `AudioTrack` nije greška nego pauza.** `pause()` prekida
  blokirani `WRITE_BLOCKING`, pa `write` vrati manje od traženog; ostatak se
  dopisuje na vrhu petlje (ne u istoj iteraciji, da pauza i traženje ostanu
  odzivni). Odbaciti ga znači čujan prekid pri nastavku i polako razilaženje
  `positionSeconds` od sadržaja, jer su ti semplovi već pročitani iz dekodera.
- **Plejer živi u procesu, ne u Activity-ju** (`PlayerHolder`). Android sme da
  uništi i ponovo napravi Activity u svakom trenutku; plejer u njenom polju
  znači dva miksa iste pesme razmaknuta nekoliko ms i šest iscurelih kodeka po
  rotaciji. Zato posle rotacije ekran traži otvorenu pesmu kroz
  `PlayerHolder.openedKey()` i vraća se na nju.
- **Stanje `Done` iz `SeparationBus` živi do kraja procesa**, pa se pamti koju
  je pesmu UI već sam otvorio (`autoOpenedDone`). Bez toga bi svaka nova
  Activity ponovo uskakala u plejer i iz njega se ne bi moglo nazad na listu.
- Ostale zamke (CPU EP, warmup, znak twiddle faktora) su u `core/README.md` i u
  `CLAUDE.md`.

## Memorija

Za pesmu od 3.5 min u 48 kHz: ulaz ~81 MB, presemplovano ~74 MB, izlazi modela
83 MB, model ~109 MB mapiran. Oko 350 MB u vrhu. Prolazi na telefonu sa 8 GB;
na uređaju sa 3 GB treba meriti pre nego što se obeća.
