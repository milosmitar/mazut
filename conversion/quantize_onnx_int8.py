#!/usr/bin/env python3
"""
quantize_onnx_int8.py — int8 varijante ONNX modela za Android.

Zasto int8 a ne fp16: na ORT CPU EP-u fp16 nije brzi (CPU kernel ionako racuna u
fp32) i trenutno daje NaN — vidi NALAZ u header-u export_onnx.py. int8 je drugo:
MLAS ima NEON dot-product kernele (Cortex-A76 ima +dotprod), pa je realno 2-3×
na ARM-u, a model pada sa 109 MB na ~30 MB.

Mereno na Helio G99 (Redmi Note 14 4G), fp32: 6669 ms/segment (CPU x8) →
pesma 3.5 min ≈ 200 s. iOS referenca je 720 ms. int8 je glavna rezerva.

Dva nacina:

  dynamic  Tezine u int8, aktivacije se kvantizuju u letu. Hvata samo MatMul-ove
           sa konstantnim B (Linear slojevi transformera). Attention MatMul-ovi
           (Q·Kᵀ, attn·V) imaju oba ulaza dinamicka i ostaju fp32. Brzo za
           napraviti, bez kalibracije.

  static   QDQ format sa kalibracijom — hvata i 88 Conv-ova, gde je vecina
           racuna. Potencijalno mnogo brze, ali zahteva kalibracione ulaze i
           moze da obori kvalitet. Traje duze i trosi vise RAM-a.

Posle svake varijante meri se SNR po stemu vs PyTorch, istom funkcijom kao u
export_onnx.py. int8 koji zvuci lose je bezvredan bez obzira na brzinu — isto
pravilo kao za ANE na iOS-u.

Pokretanje:
    .venv/bin/python quantize_onnx_int8.py                    # dynamic
    .venv/bin/python quantize_onnx_int8.py --mode static      # + Conv-ovi
    .venv/bin/python quantize_onnx_int8.py --mode both
    .venv/bin/python quantize_onnx_int8.py --mode static --song ~/Music/x.mp3
"""

import argparse
import os
import time
import traceback

import numpy as np
import torch

from convert_core import CoreWrapper, load_inner
from export_onnx import snr_db, validate

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_SRC = os.path.join(HERE, "HTDemucs6sCore.onnx")


def seg_inputs(inner, seconds, seed):
    """Jedan (mag, mix) par iz suma, sa datim seed-om."""
    n = int(seconds * inner.samplerate)
    g = torch.Generator().manual_seed(seed)
    mix = torch.randn(1, 2, n, generator=g) * 0.1
    with torch.no_grad():
        mag = inner._magnitude(inner._spec(mix))
    return mag, mix


def song_segments(inner, path, seconds, count):
    """Kalibracija na pravoj muzici je bolja od suma — statistika aktivacija
    tamo odgovara onome sto model zaista vidi."""
    import soundfile as sf
    import torchaudio

    sr = inner.samplerate
    data, file_sr = sf.read(path, dtype="float32", always_2d=True)
    wav = torch.tensor(data.T)
    if wav.shape[0] == 1:
        wav = wav.repeat(2, 1)
    wav = wav[:2]
    if file_sr != sr:
        wav = torchaudio.functional.resample(wav, file_sr, sr)

    n = int(seconds * sr)
    total = wav.shape[-1]
    # Ravnomerno rasporedjeni segmenti, da se ne kalibrira samo na uvodu.
    starts = [int(i * max(total - n, 0) / max(count - 1, 1)) for i in range(count)]
    for s in starts:
        chunk = wav[:, s:s + n]
        if chunk.shape[-1] < n:
            chunk = torch.nn.functional.pad(chunk, (0, n - chunk.shape[-1]))
        mix = chunk[None].contiguous()
        with torch.no_grad():
            mag = inner._magnitude(inner._spec(mix))
        yield mag, mix


def make_reader(samples):
    from onnxruntime.quantization import CalibrationDataReader

    class Reader(CalibrationDataReader):
        def __init__(self, items):
            self.items = iter(items)

        def get_next(self):
            nxt = next(self.items, None)
            if nxt is None:
                return None
            mag, mix = nxt
            return {"mag": mag.numpy(), "mix": mix.numpy()}

    return Reader(samples)


def do_dynamic(src, dst, ops):
    from onnxruntime.quantization import QuantType, quantize_dynamic

    print(f"→ dynamic int8 (op-ovi: {', '.join(ops)}) ...")
    t0 = time.time()
    quantize_dynamic(
        src, dst,
        weight_type=QuantType.QInt8,
        op_types_to_quantize=list(ops),
        # Bez ovoga ORT pokusava i MatMul-ove sa dinamickim B (attention), gde
        # dynamic kvantizacija ne moze nista i samo doda Cast-ove.
        extra_options={"MatMulConstBOnly": True},
    )
    print(f"✓ {dst}  ({os.path.getsize(dst)/1e6:.0f} MB, {time.time()-t0:.0f}s)")


def do_static(src, dst, samples, per_channel):
    from onnxruntime.quantization import (CalibrationMethod, QuantFormat,
                                          QuantType, quantize_static)
    from onnxruntime.quantization.shape_inference import quant_pre_process

    pre = dst.replace(".onnx", "_pre.onnx")
    print("→ quant_pre_process (shape inference) ...")
    t0 = time.time()
    quant_pre_process(src, pre, skip_symbolic_shape=True)
    print(f"   {time.time()-t0:.0f}s")

    print(f"→ static int8 QDQ, kalibracija na {len(samples)} segmenta ...")
    t0 = time.time()
    try:
        quantize_static(
            pre, dst,
            calibration_data_reader=make_reader(samples),
            quant_format=QuantFormat.QDQ,
            # Na ARM-u je uint8 za aktivacije + int8 za tezine standardna kombinacija.
            activation_type=QuantType.QUInt8,
            weight_type=QuantType.QInt8,
            per_channel=per_channel,
            calibrate_method=CalibrationMethod.MinMax,
        )
    finally:
        if os.path.exists(pre):
            os.remove(pre)
    print(f"✓ {dst}  ({os.path.getsize(dst)/1e6:.0f} MB, {time.time()-t0:.0f}s)")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", default=DEFAULT_SRC, help="fp32 ONNX (export_onnx.py)")
    ap.add_argument("--mode", choices=["dynamic", "static", "both"], default="dynamic")
    ap.add_argument("--window", type=float, default=7.8)
    ap.add_argument("--calib", type=int, default=2, help="broj kalibracionih segmenata (static)")
    ap.add_argument("--song", help="kalibriraj na pravoj pesmi umesto na sumu (static)")
    ap.add_argument("--ops", nargs="+", default=["MatMul"],
                    help="dynamic: koje op-ove kvantizovati (npr. MatMul Conv)")
    ap.add_argument("--no-per-channel", action="store_true",
                    help="static: per-tensor skale umesto per-channel (brze, losije)")
    args = ap.parse_args()

    if not os.path.exists(args.src):
        raise SystemExit(f"nema {args.src} — pokreni prvo export_onnx.py")

    torch.backends.mha.set_fastpath_enabled(False)
    inner = load_inner()

    mag, mix = seg_inputs(inner, args.window, seed=0)
    print(f"→ mag {tuple(mag.shape)} | mix {tuple(mix.shape)}")

    core = CoreWrapper(inner).eval()
    print("→ PyTorch referenca ...")
    with torch.no_grad():
        ref_spec, ref_time = core(mag, mix)

    # Baseline, da brojevi u istom ispisu budu poredivi.
    results = [("fp32 (baseline)",) + validate(args.src, inner, mag, mix, ref_spec, ref_time, "fp32")]

    if args.mode in ("dynamic", "both"):
        dst = args.src.replace(".onnx", "_int8_dyn.onnx")
        do_dynamic(args.src, dst, args.ops)
        label = f"int8 dynamic ({'+'.join(args.ops)})"
        results.append((label,) + validate(dst, inner, mag, mix, ref_spec, ref_time, label))

    if args.mode in ("static", "both"):
        if args.song:
            samples = list(song_segments(inner, args.song, args.window, args.calib))
            print(f"→ kalibracija: {args.calib} segmenta iz {os.path.basename(args.song)}")
        else:
            samples = [seg_inputs(inner, args.window, seed=100 + i) for i in range(args.calib)]
            print(f"→ kalibracija: {args.calib} segmenta iz suma "
                  f"(--song daje bolju statistiku aktivacija)")
        dst = args.src.replace(".onnx", "_int8_static.onnx")
        do_static(args.src, dst, samples, not args.no_per_channel)
        results.append(("int8 static QDQ",) + validate(dst, inner, mag, mix, ref_spec, ref_time,
                                                       "int8 static QDQ"))

    print("\n" + "=" * 70)
    print(f"{'varijanta':24s} {'najgori stem':>13s} {'ms/seg (Mac)':>13s}")
    for label, worst, dt in results:
        w = "NaN" if not np.isfinite(worst) else f"{worst:.1f} dB"
        print(f"{label:24s} {w:>13s} {dt*1000:12.0f}")
    print("")
    print("Mac ms/seg NE govori nista o telefonu (druga arhitektura, drugi kerneli).")
    print("Brzinu meri na telefonu:  cd ../android-bench && BENCH_SKIP_INSTALL=1 ./bench.sh")
    print("Kvalitet: pad od par dB je u redu, pad na 20-30 dB nije — slusaj pre odluke")
    print("(listen_test.py), isto pravilo kao za ANE na iOS-u.")
    print("=" * 70)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        print("\n" + "=" * 70)
        traceback.print_exc()
        print("=" * 70)
        raise
