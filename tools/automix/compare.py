#!/usr/bin/env python3
"""Check the production kernels against NumPy and MeloX's PyTorch module on a recording."""
import argparse
from pathlib import Path
import subprocess
import tempfile
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional
from convert import checked, EXPORT, tensors, verify_pytorch

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "app/src/main/cpp/beatnet"


def reference_features(audio):
    samples = np.pad(audio, (705, 705))
    windows = np.lib.stride_tricks.sliding_window_view(samples, 1411)[::441][:1600]
    spectrum = abs(np.fft.rfft(windows * np.hanning(1412)[:-1], n=2048))[:, :1024]
    hz = 440 * 2.0 ** (np.arange(-100, 130) / 24)
    centers = np.unique(np.round(hz[(hz >= 30) & (hz <= 17000)] / (22050 / 1410)).clip(1, 704))
    bins = np.round(centers * 2048 / 1410).astype(int)
    filters = np.zeros((1024, 136))
    for i, (a, b, c) in enumerate(zip(bins, bins[1:], bins[2:])):
        filters[a:c, i] = np.interp(np.arange(a, c), [a, b, c], [0, 1, 0])
    bands = np.log10(1 + spectrum @ (filters / filters.sum(axis=0)))
    delta = np.maximum(0, np.diff(bands, axis=0, prepend=0))
    def normalize(values):
        ref = max(np.quantile(values, 0.9, method="lower"), values.max() / 4, np.finfo(float).tiny)
        return np.clip(values / ref, 0, 1)

    rms = np.sqrt(np.mean(windows.astype(np.float64)**2, axis=1))
    energy = normalize(rms)
    loudness = 20 * np.log10(np.maximum(rms, 1e-6))
    edges = np.searchsorted(centers[1:-1] * 22050 / 1410, [250, 4000])
    levels = np.stack([part.mean(axis=1) for part in np.split(bands, edges, axis=1)])
    levels /= np.maximum(levels.sum(axis=0), np.finfo(float).tiny)
    flux = delta.sum(axis=1)
    flux[0] = 0
    kernel = np.ones(21)
    average = np.convolve(energy, kernel, "same") / np.convolve(np.ones_like(energy), kernel, "same")
    previous = average[np.maximum(np.arange(len(energy)) - 25, 0)]
    novelty = normalize(.72 * normalize(flux) + .28 * abs(average - previous))
    return np.hstack((bands, delta)).astype(np.float32), np.vstack((energy, loudness, levels, novelty))


def compare(args, tmp):
    raw = tmp / "mono"
    subprocess.run(["ffmpeg", "-v", "error", "-i", args.audio, "-ac", "1", "-ar", "22050",
                    "-t", "32", "-f", "f32le", raw], check=True)
    model = ROOT / "app/src/main/assets/beatnet.fp16"
    params = list(tensors(args.coda, args.melox))
    verify_pytorch(args.checkpoint, params)
    assert model.read_bytes() == b"".join(params)
    for flag in ("-fno-tree-vectorize", "-ftree-vectorize"):
        subprocess.run(["c++", "-O3", "-fno-math-errno", flag, "-std=c++17", "-I", SRC,
                        SRC / "inference.cpp", SRC / "features.cpp", Path(__file__).with_name("benchmark.cpp"),
                        "-o", tmp / "bench"], check=True)
        print(flag, flush=True)
        subprocess.run([tmp / "bench", model, raw, tmp / "features", tmp / "output"], check=True)
    inputs = np.fromfile(tmp / "features", dtype="<f4").reshape(1, 1600, 272)
    expected, signals = reference_features(np.fromfile(raw, dtype="<f4"))
    error = abs(inputs[0] - expected)
    print("Features MAE/max", error.mean(), error.max())
    assert error.max() < 1e-4
    result = np.fromfile(tmp / "output", dtype="<f4").reshape(8, 1600)
    for name, ref, measured in zip(("energy", "loudness", "low", "mid", "high", "novelty"),
                                   signals, result[:6], strict=True):
        error = abs(ref - measured)
        print(name, "MAE/max", error.mean(), error.max())
        assert error.max() < 1e-4
    # Use only the verified MeloX class, without Core ML build dependencies.
    source = checked(args.melox / "Tools/BeatNet/convert_beatnet.py", EXPORT).decode()
    namespace = dict(torch=torch, nn=nn, functional=functional)
    exec(source[source.index("FRAME_COUNT ="):source.index("def convert(")], namespace)
    network = namespace["BeatDownbeatActivation"]().eval()
    torch.set_num_threads(1)
    state = torch.load(args.checkpoint, map_location="cpu", weights_only=True)
    actual = result[6:].T
    with torch.inference_mode():
        for variant in ["original", "packed"]:
            if variant == "packed":
                for layer in range(2):
                    state[f"lstm.bias_ih_l{layer}"] += state[f"lstm.bias_hh_l{layer}"]
                    state[f"lstm.bias_hh_l{layer}"].zero_()
                state = {k: v.half().float() for k, v in state.items()}
            network.load_state_dict(state)
            elapsed = []
            for _ in range(6):
                start = time.perf_counter()
                output = network(torch.from_numpy(inputs)).numpy()[0]
                elapsed.append((time.perf_counter() - start) * 1000)
            error = abs(output - actual)
            print(variant, "PyTorch median ms", np.median(elapsed[1:]), "probability MAE/max", error.mean(), error.max())
            if variant == "packed":
                assert error.max() < 1e-4


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ["coda", "melox", "checkpoint", "audio"]:
        parser.add_argument(name, type=Path)
    with tempfile.TemporaryDirectory() as folder:
        compare(parser.parse_args(), Path(folder))
