#!/usr/bin/env python3
"""Pack Coda 0.1.6 BeatNetBDA for Android. Python 3.10+, no model compiler needed.

The release MIL file includes two inline biases missing from weight.bin.
All half floats (including MIL's I,F,O,G order and fused biases) are retained.
"""
import argparse
import hashlib
from pathlib import Path
import re
import struct

MIL = "7410282225a081a3f1f1d17fbfacae6eef9b40ab86a6dc0418c76e73f7bcab32"
WEIGHTS = "46b5bbc5d3a327384859d550b4d50a42606a68f11d12916e03564ccc9555c35a"
EXPORT = "f50d843fa94b269a15221c13d9f81002b628596265471aef9959012211653f7e"
MODEL = "619091bc317ca3e83b45591d46f6de3d5a41588bcb39fe9fe7be30cffa6aca84"
LAYOUT = [
    ("conv1_weight", 20), ("conv1_bias", 2), ("linear0_weight", 39300), ("linear0_bias", 150),
    ("concat_1", 90000), ("concat_2", 90000), ("concat_0", 600),
    ("concat_4", 90000), ("concat_5", 90000), ("concat_3", 600),
    ("linear_weight", 450), ("linear_bias", 3),
]


def checked(path, sha):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != sha:
        raise ValueError(f"Unexpected revision of {path}")
    return data


def tensors(coda, melox):
    model = coda / "Sources/Coda/Core/Player/AutoMix/BeatNet/BeatNetBDA.mlmodelc"
    mil = checked(model / "model.mil", MIL).decode()
    blob = checked(model / "weights/weight.bin", WEIGHTS)
    checked(melox / "Tools/BeatNet/convert_beatnet.py", EXPORT)
    checked(melox / "MeloX/Resources/Models/BeatNet/BeatNetBDA.mlpackage/Data/com.apple.CoreML/weights/weight.bin", WEIGHTS)
    for name, count in LAYOUT:
        line = next(x for x in mil.splitlines() if f" {name}_to_fp16 = const(" in x)
        offset = re.search(r"offset = uint64\((\d+)\)", line)
        if offset:
            magic, kind, size, start = struct.unpack_from("<IIQQ", blob, int(offset[1]))
            if (magic, kind, size) != (0xDEADBEEF, 1, count * 2):
                raise ValueError(name)
            data = blob[start:start + size]
        else:
            values = [float.fromhex(v) for v in re.findall(r"-?0x[0-9a-f.]+p[+-]?\d+", line)]
            data = struct.pack(f"<{count}e", *values)
        if len(data) != count * 2:
            raise ValueError(name)
        yield data


def verify_pytorch(path, packed):
    import torch
    checked(path, MODEL)
    state = torch.load(path, map_location="cpu", weights_only=True)

    def lstm(t):
        i, f, g, o = t.chunk(4)
        return torch.cat((i, f, o, g))

    params = [state[k] for k in ("conv1.weight", "conv1.bias", "linear0.weight", "linear0.bias")]
    for layer in range(2):
        params.extend(lstm(state[f"lstm.weight_{key}_l{layer}"]) for key in ("ih", "hh"))
        params.append(lstm(state[f"lstm.bias_ih_l{layer}"] + state[f"lstm.bias_hh_l{layer}"]))
    params.extend([state["linear.weight"], state["linear.bias"]])
    for (name, _), tensor, raw in zip(LAYOUT, params, packed, strict=True):
        if tensor.numpy().astype("<f2").tobytes() != raw:
            raise ValueError(f"Mismatch in {name}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("coda", type=Path)
    parser.add_argument("melox", type=Path)
    parser.add_argument("--verify-pytorch", type=Path)
    parser.add_argument("--out", type=Path, default=Path("app/src/main/assets/beatnet.fp16"))
    args = parser.parse_args()
    packed = list(tensors(args.coda, args.melox))
    if args.verify_pytorch:
        verify_pytorch(args.verify_pytorch, packed)
    data = b"".join(packed)
    args.out.write_bytes(data)
    print(len(data), hashlib.sha256(data).hexdigest())
