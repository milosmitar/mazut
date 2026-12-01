#!/usr/bin/env python3
"""
export_onnx.py — Faza 0 za Android port: isti "Strategija B" model, ali ONNX.

Eksportuje ISTO realno jezgro kao convert_core.py (CoreWrapper: STFT/ISTFT su van
modela), samo u ONNX umesto Core ML-a. Ugovor ulaza/izlaza je identican Core ML
modelu, pa Android strana moze 1:1 da koristi iste DSP konstante iz DemucsDSP.swift:

  ulazi:
    mag : [1, 4, 2048, T]  realni cac spektrogram,  T = 336 (za 7.8 s)
    mix : [1, 2, N]        waveform,                N = 343980
  izlazi:
    spec_out : [1, 6, 4, 2048, T]
    time_out : [1, 6, 2, N]

Zasto sopstveni eksport a ne third-party sa HuggingFace-a (vidi onnx_check.py):
kontrolisemo duzinu prozora (7.8 s → 336 frejmova), pa sve konstante u
DemucsDSP.swift ostaju tacne, i znamo sta je unutra.

Posle eksporta skript ODMAH meri SNR onnxruntime izlaza vs PyTorch jezgra
(po izlazu i po stemu). To je kapija #1 faze 0 — ako ovde SNR padne, nema smisla
ici dalje.

NALAZ (27.11.2026.) — fp16 NE RADI, i ne treba za CPU kapiju:
  * fp32 eksport: spec 82.2 dB / time 75.5 dB vs PyTorch, najgori stem 57.4 dB
    (bolje od isporucenog Core ML fp16 modela: 56.6 / 53.7).
  * fp16 tezine (oba varijanta, sa i bez ReduceMean zastite) daju NaN na svim
    izlazima. Blokiranje normalizacija (ReduceMean/Sqrt/Div/Sub/InstanceNorm),
    trigonometrije pozicionog embeddinga (Sin/Cos/Exp/Pow) i Erf/Mul/Add NE
    pomaze — NaN ostaje. Nije lokalizovano; treba per-node dump izlaza.
  * Nije ni vazno za sada: na ORT CPU EP-u fp16 NIJE brzi (1329 ms vs 1326 ms
    za fp32 na ovom Mac-u) jer CPU kernel ionako racuna u fp32. fp16 ima smisla
    tek kad u igru udje EP koji ga zaista racuna (QNN / NNAPI / GPU) — tada ovo
    resavati, sa tim EP-om pri ruci.
  * Za manji model realna opcija je ORT int8/int4 kvantizacija, ne fp16.

Pokretanje:
    .venv/bin/python export_onnx.py                  # fp32 tezine (korisno)
    .venv/bin/python export_onnx.py --fp16           # fp16 varijante (trenutno NaN)
    .venv/bin/python export_onnx.py --window 3.9     # kraci prozor (drugi T!)
"""

import argparse
import math
import os
import time
import traceback

import numpy as np
import torch

from convert_core import CoreWrapper, SEGMENT_SECONDS, load_inner
from mha_onnx import count_sparse_mha, replace_mha

HERE = os.path.dirname(os.path.abspath(__file__))

# Op-ovi koji u fp16 varijanti OSTAJU fp32. ReduceMean je tu zbog nalaza iz
# conversion/README.md: na Core ML-u su fp16 redukcije (mean/std nad 2.75M
# elemenata + GroupNorm) srusile spektralnu granu na 10 dB umesto 57, bez ikakve
# brzinske koristi od fp16. Isti rizik vazi za svaki runtime, pa krecemo odavde;
# --fp16-all svesno skida ovu zastitu da se izmeri razlika.
FP16_KEEP_FP32 = ["ReduceMean"]


def snr_db(ref, est):
    ref = np.asarray(ref, np.float64).ravel()
    est = np.asarray(est, np.float64).ravel()
    noise = np.sum((ref - est) ** 2)
    sig = np.sum(ref ** 2)
    return float("inf") if noise == 0 else 10 * np.log10(sig / noise)


def dsp_constants(seconds, sr):
    """Izvedene DemucsParams konstante za dati prozor.

    Sve sto Swift/C++ STFT i ISTFT trebaju zavisi od duzine prozora. Za 7.8 s
    su te vrednosti zakucane u DemucsDSP.swift; za svaki drugi prozor moraju se
    preracunati, a ovo je jedino mesto gde se izvode iz istih formula koje
    demucs koristi (_spec/_ispec), pa se mogu prepisati u port bez pogadjanja.
    """
    n_fft, hop = 4096, 1024
    N = int(seconds * sr)
    frames = math.ceil(N / hop)                 # le
    spec_pad_l = hop // 2 * 3                   # 1536
    spec_pad_r = spec_pad_l + frames * hop - N
    center_pad = n_fft // 2                     # 2048
    padded = N + spec_pad_l + spec_pad_r
    total_frames = 1 + padded // hop            # koliko frejmova STFT zaista racuna
    return {
        "segmentSamples": N,
        "frames (T)": frames,
        "specPadL": spec_pad_l,
        "specPadR": spec_pad_r,
        "centerPad": center_pad,
        "totalFrames (STFT)": total_frames,
        "cropOffset (ISTFT)": center_pad + spec_pad_l,
        "framesIn (ISTFT)": frames + 4,
    }


def build_inputs(inner, seconds):
    """Napravi (mag, mix) ulaze preko pravih _spec/_magnitude, van modela."""
    n_samples = int(seconds * inner.samplerate)
    torch.manual_seed(0)
    mix = torch.randn(1, 2, n_samples) * 0.1
    with torch.no_grad():
        mag = inner._magnitude(inner._spec(mix))
    return mag, mix


def export(core, mag, mix, path, opset):
    print(f"→ torch.jit.trace ...")
    with torch.no_grad():
        traced = torch.jit.trace(core, (mag, mix), check_trace=False)

    print(f"→ torch.onnx.export (opset {opset}, fiksne dimenzije) ...")
    t0 = time.time()
    with torch.no_grad():
        torch.onnx.export(
            traced,
            (mag, mix),
            path,
            input_names=["mag", "mix"],
            output_names=["spec_out", "time_out"],
            opset_version=opset,
            do_constant_folding=True,
            dynamic_axes=None,          # fiksne dimenzije → bolja ORT optimizacija
            dynamo=False,               # stari (TorchScript) eksporter: pouzdaniji ovde
        )
    size_mb = os.path.getsize(path) / 1e6
    print(f"✓ {path}  ({size_mb:.0f} MB, {time.time()-t0:.0f}s)")
    return path


def to_fp16(src, dst, keep_fp32):
    """fp16 tezine, uz op-ove sa liste ostavljene u fp32.

    Koristimo ORT-ov konverter (`onnxruntime.transformers.float16`), NE
    `onnxconverter_common.float16`: ovaj drugi na ovom grafu pravi model koji se
    ne moze ucitati. Graf ima Cast(int64→float) cvorove iz `x.std()` (ReduceProd
    broji elemente), a onnxconverter_common prebaci potrosace u fp16 bez da
    ispravi `to` atribut Cast-a:
        Type (tensor(float16)) of output arg (/Cast_1_output_0) ... expected tensor(float)
    ORT-ova verzija to obradjuje ispravno.
    """
    import onnx
    from onnxruntime.transformers import float16

    print(f"→ fp16 konverzija (fp32 ostaju: {', '.join(keep_fp32) or 'nista'}) ...")
    model16 = float16.convert_float_to_float16(
        onnx.load(src),
        op_block_list=list(keep_fp32) or None,
        keep_io_types=True,             # I/O ostaje fp32, kao i u Core ML modelu
    )
    onnx.save(model16, dst)
    print(f"✓ {dst}  ({os.path.getsize(dst)/1e6:.0f} MB)")
    return dst


def validate(path, inner, mag, mix, ref_spec, ref_time, label):
    """SNR onnxruntime izlaza vs PyTorch jezgro, po izlazu i po stemu."""
    import onnxruntime as ort

    opts = ort.SessionOptions()
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    sess = ort.InferenceSession(path, opts, providers=["CPUExecutionProvider"])
    feed = {"mag": mag.numpy(), "mix": mix.numpy()}

    sess.run(None, feed)                                   # warm-up
    t0 = time.perf_counter()
    spec, tim = sess.run(["spec_out", "time_out"], feed)
    dt = time.perf_counter() - t0

    L = mix.shape[-1]
    rt = (L / inner.samplerate) / dt
    print(f"\n  [{label}]  ORT CPU: {dt*1000:.0f} ms/segment  ({rt:.1f}× realtime na ovom Mac-u)")
    if not (np.isfinite(spec).all() and np.isfinite(tim).all()):
        bad = ("spec_out" if not np.isfinite(spec).all() else "") + \
              (" time_out" if not np.isfinite(tim).all() else "")
        print(f"    ✗ NaN/Inf u:{bad} → MODEL NEUPOTREBLJIV (vidi NALAZ u header-u)")
        return float("nan"), dt
    print(f"    spec_out SNR: {snr_db(ref_spec, spec):6.1f} dB")
    print(f"    time_out SNR: {snr_db(ref_time, tim):6.1f} dB")

    # Po stemu, na finalnom audiju (ISTFT + time grana) — ono sto se zapravo slusa.
    print(f"    {'stem':8s} {'SNR (dB)':>9s}")
    ref_stems = stems_from(inner, ref_spec, ref_time, L)
    est_stems = stems_from(inner, torch.from_numpy(spec), torch.from_numpy(tim), L)
    worst = float("inf")
    for i, name in enumerate(inner.sources):
        s = snr_db(ref_stems[i], est_stems[i])
        worst = min(worst, s)
        print(f"    {name:8s} {s:9.1f}")
    return worst, dt


def stems_from(inner, spec, tim, L):
    """spec_out + time_out → 6 stemova, istom putanjom kao app (ISTFT + sabiranje)."""
    if not torch.is_tensor(spec):
        spec = torch.from_numpy(np.asarray(spec))
    if not torch.is_tensor(tim):
        tim = torch.from_numpy(np.asarray(tim))
    with torch.no_grad():
        x = inner._ispec(inner._mask(None, spec.float()), L)
        return (x + tim.float())[0]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--window", type=float, default=SEGMENT_SECONDS,
                    help="duzina segmenta u sekundama (default 7.8 = kao iOS)")
    ap.add_argument("--opset", type=int, default=17)
    ap.add_argument("--out", default=os.path.join(HERE, "HTDemucs6sCore.onnx"))
    ap.add_argument("--fp16", action="store_true",
                    help="napravi i fp16 varijante: _fp16 (ReduceMean fp32) i _fp16_all")
    ap.add_argument("--dump-inputs", metavar="DIR",
                    help="upisi mag.bin i mix.bin (raw float32 LE) za Android benchmark, "
                         "da SNR bude poredjiv sa ovom stranom")
    ap.add_argument("--keep-mha", action="store_true",
                    help="ne zamenjuj nn.MultiheadAttention (eksport tada pada — za dijagnostiku)")
    args = ap.parse_args()

    # Isti patch kao u convert_core.py: fuzovani MHA fast-path se ne moze eksportovati.
    torch.backends.mha.set_fastpath_enabled(False)

    inner = load_inner()
    assert list(inner.sources) == ["drums", "bass", "other", "vocals", "guitar", "piano"], \
        f"neocekivan redosled stemova: {list(inner.sources)}"

    mag, mix = build_inputs(inner, args.window)
    T = mag.shape[-1]
    N = mix.shape[-1]
    print(f"→ prozor {args.window} s @ {inner.samplerate} Hz")
    print(f"   mag {tuple(mag.shape)} | mix {tuple(mix.shape)}")

    # Izvedene konstante + provera da se poklapaju sa onim sto je _spec zaista dao.
    # Ako ovo ne prodje, formula je razisla sa demucs-om i port bi bio tih promasaj.
    const = dsp_constants(args.window, inner.samplerate)
    assert const["frames (T)"] == T, f"T: formula {const['frames (T)']} != _spec {T}"
    assert const["segmentSamples"] == N, f"N: formula {const['segmentSamples']} != mix {N}"
    is_ios = abs(args.window - SEGMENT_SECONDS) <= 1e-9
    print(f"   DSP konstante ({'iste kao DemucsDSP.swift' if is_ios else 'RAZLIKUJU se od iOS-a'}):")
    for k, v in const.items():
        print(f"      {k:22s} {v}")
    if not is_ios:
        ios = dsp_constants(SEGMENT_SECONDS, inner.samplerate)
        diff = [k for k in const if const[k] != ios[k]]
        print(f"   → u portu se menjaju: {', '.join(diff)}")
        print(f"      (nepromenjeni ostaju nFFT=4096, hop=1024, freqBins=2048,")
        print(f"       invScale=1/64, cac redosled [L_re,L_im,R_re,R_im])")
        print(f"      PAZNJA: fwdScale NIJE prenosiv. Swift koristi 1/128 jer")
        print(f"      vDSP_fft_zrip vraca 2x DFT; port sa obicnim kompleksnim")
        print(f"      FFT-om (android/core/demucs_dsp.cpp) mora uzeti 1/64.")
        print(f"      Prepisan 1/128 daje ravnomernu gresku od 6 dB.")

    if args.dump_inputs:
        os.makedirs(args.dump_inputs, exist_ok=True)
        for name, t in (("mag", mag), ("mix", mix)):
            path = os.path.join(args.dump_inputs, f"{name}.bin")
            t.detach().numpy().astype(np.float32).tofile(path)
            print(f"✓ {path}  ({os.path.getsize(path)/1e6:.1f} MB, {tuple(t.shape)})")

    core = CoreWrapper(inner).eval()
    print("→ PyTorch referentni forward (originalni MHA) ...")
    t0 = time.time()
    with torch.no_grad():
        ref_spec, ref_time = core(mag, mix)
    print(f"   {time.time()-t0:.1f}s | spec_out {tuple(ref_spec.shape)} | time_out {tuple(ref_time.shape)}")

    # ONNX eksporter pada na F.multi_head_attention_forward (vidi mha_onnx.py),
    # pa pre trace-a menjamo MHA eksplicitnom, numericki istom verzijom. Provera
    # ispod je obavezna: ako SNR nije ogroman, zamena nije ekvivalentna i sve
    # posle toga je besmisleno.
    if not args.keep_mha:
        n = replace_mha(inner)
        n_sparse = count_sparse_mha(inner)
        print(f"→ MHA zamena: {n} × nn.MultiheadAttention → ExplicitMHA"
              + (f"  (+{n_sparse} sparse demucs MHA NETAKNUTO)" if n_sparse else ""))
        assert n > 0, "nijedan nn.MultiheadAttention nije nadjen — proveri demucs verziju"
        with torch.no_grad():
            chk_spec, chk_time = core(mag, mix)
        s_snr, t_snr = snr_db(ref_spec, chk_spec), snr_db(ref_time, chk_time)
        print(f"   ekvivalencija: spec {s_snr:.0f} dB | time {t_snr:.0f} dB")
        assert min(s_snr, t_snr) > 100, \
            f"ExplicitMHA NIJE ekvivalentan (spec {s_snr:.1f} / time {t_snr:.1f} dB)"

    export(core, mag, mix, args.out, args.opset)
    results = [validate(args.out, inner, mag, mix, ref_spec, ref_time, "fp32")]

    if args.fp16:
        # Obe varijante, da se vidi da li ReduceMean zastita i na ORT-u nosi
        # razliku kao na Core ML-u (gde je bila 10 dB vs 57 dB na spec grani).
        for suffix, keep, label in (
            ("_fp16", FP16_KEEP_FP32, "fp16 (ReduceMean fp32)"),
            ("_fp16_all", [], "fp16 (sve)"),
        ):
            dst = args.out.replace(".onnx", suffix + ".onnx")
            to_fp16(args.out, dst, keep)
            results.append(validate(dst, inner, mag, mix, ref_spec, ref_time, label))

    print("\n" + "=" * 70)
    usable = [r[0] for r in results if np.isfinite(r[0])]
    broken = len(results) - len(usable)
    worst = min(usable) if usable else float("nan")
    print(f"najgori stem SNR (upotrebljive varijante): {worst:.1f} dB"
          + (f"   | {broken} varijanta NaN → neupotrebljiva" if broken else ""))
    print("Core ML referenca (iOS, isporuceni model): spec 56.6 / time 53.7 dB")
    print("Sledeci korak: onnx_check.py (poredjenje sa third-party eksportima + pesma),")
    print("pa benchmark na PRAVOM telefonu — Mac brojevi gore ne znace nista za Android.")
    print("=" * 70)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        print("\n" + "=" * 70)
        traceback.print_exc()
        print("=" * 70)
        raise
