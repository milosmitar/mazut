#!/usr/bin/env python3
"""
mha_onnx.py — eksplicitni MultiheadAttention, da bi ONNX eksport prosao.

Za Core ML je bilo dovoljno `torch.backends.mha.set_fastpath_enabled(False)`
(razlozi fuzovani `_native_multi_head_attention` na matmul+softmax). ONNX
eksporter ide korak dalje i pada i na razlozenoj verziji:

    SymbolicValueError: Unsupported: ONNX export of transpose for tensor of
    unknown rank  ... _in_projection_packed / multi_head_attention_forward

`F.multi_head_attention_forward` radi packed projekciju preko chunk/unsqueeze
nad tenzorima kojima trace izgubi rank, pa simbolicka funkcija za `transpose`
nema sta da prevede. Resenje je da `nn.MultiheadAttention` zamenimo modulom koji
racuna ISTO, ali eksplicitno (linear → reshape → matmul → softmax → matmul),
sa svim dimenzijama poznatim u trace-u.

Tezine se preuzimaju iz originala, pa je rezultat numericki identican (provera u
export_onnx.py traci >100 dB SNR pre i posle zamene).
"""

import torch
import torch.nn as nn
import torch.nn.functional as F


class ExplicitMHA(nn.Module):
    """nn.MultiheadAttention sa istim parametrima, ali ONNX-friendly grafom.

    Pokriva samo ono sto htdemucs koristi: `_qkv_same_embed_dim` (packed
    in_proj), bez maski i bez need_weights. Sve ostalo pada na assert umesto da
    tiho da drugaciji rezultat.
    """

    def __init__(self, mha: nn.MultiheadAttention):
        super().__init__()
        assert mha._qkv_same_embed_dim, "razdvojeni q/k/v embed_dim nije pokriven"
        self.embed_dim = mha.embed_dim
        self.num_heads = mha.num_heads
        self.head_dim = self.embed_dim // self.num_heads
        assert self.head_dim * self.num_heads == self.embed_dim
        self.batch_first = bool(getattr(mha, "batch_first", False))
        self.scale = float(self.head_dim) ** -0.5

        self.in_proj_weight = nn.Parameter(mha.in_proj_weight.detach().clone())
        if mha.in_proj_bias is not None:
            self.in_proj_bias = nn.Parameter(mha.in_proj_bias.detach().clone())
        else:
            self.register_parameter("in_proj_bias", None)

        self.out_proj = nn.Linear(self.embed_dim, self.embed_dim,
                                  bias=mha.out_proj.bias is not None)
        self.out_proj.load_state_dict(mha.out_proj.state_dict())

    def forward(self, query, key, value, key_padding_mask=None,
                need_weights=True, attn_mask=None, average_attn_weights=True,
                is_causal=False):
        assert attn_mask is None and key_padding_mask is None, \
            "maske nisu pokrivene (htdemucs_6s ih ne koristi)"

        if self.batch_first:
            query, key, value = (t.transpose(1, 0) for t in (query, key, value))

        # (T, B, C) — isti raspored kao u F.multi_head_attention_forward.
        Tq, B, C = query.shape
        Tk = key.shape[0]
        H, D = self.num_heads, self.head_dim

        w_q, w_k, w_v = self.in_proj_weight.chunk(3, dim=0)
        if self.in_proj_bias is not None:
            b_q, b_k, b_v = self.in_proj_bias.chunk(3, dim=0)
        else:
            b_q = b_k = b_v = None

        q = F.linear(query, w_q, b_q).reshape(Tq, B * H, D).transpose(0, 1)
        k = F.linear(key, w_k, b_k).reshape(Tk, B * H, D).transpose(0, 1)
        v = F.linear(value, w_v, b_v).reshape(Tk, B * H, D).transpose(0, 1)

        attn = torch.matmul(q * self.scale, k.transpose(-2, -1))   # (B*H, Tq, Tk)
        attn = torch.softmax(attn, dim=-1)
        out = torch.matmul(attn, v)                                # (B*H, Tq, D)
        out = out.transpose(0, 1).reshape(Tq, B, C)
        out = self.out_proj(out)

        if self.batch_first:
            out = out.transpose(1, 0)
        return out, None


def replace_mha(root: nn.Module) -> int:
    """Zameni svaki nn.MultiheadAttention u modelu sa ExplicitMHA. Vraca broj zamena."""
    n = 0
    for parent in root.modules():
        for name, child in list(parent.named_children()):
            if isinstance(child, nn.MultiheadAttention):
                setattr(parent, name, ExplicitMHA(child).eval())
                n += 1
    return n


def count_sparse_mha(root: nn.Module) -> int:
    """Demucs ima i svoj sparse MultiheadAttention — njega NE diramo, samo prijavimo."""
    try:
        from demucs.transformer import MultiheadAttention as DemucsMHA
    except Exception:
        return 0
    return sum(1 for m in root.modules()
               if isinstance(m, DemucsMHA) and not isinstance(m, nn.MultiheadAttention))
