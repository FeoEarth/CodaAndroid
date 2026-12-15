# BeatNet

AutoMix uses the generic model by [Mojtaba Heydari](https://github.com/mjhydri/BeatNet), distributed under [Creative Commons Attribution 4.0 International](BeatNet-LICENSE) ([CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)). See *BeatNet: CRNN and Particle Filtering for Online Joint Beat, Downbeat, Tempo and Meter Tracking* by Mojtaba Heydari, Frank Cwitkowitz and Zhiyao Duan (ISMIR 2021).

- [BeatNet checkpoint](https://github.com/mjhydri/BeatNet/blob/81cedd4beeb7235262db80969a0c9ce9a48a0ed4/src/BeatNet/models/model_1_weights.pt) — generic model 1.
- [MeloX exporter by youshen2 and contributors](https://github.com/youshen2/MeloX/blob/8dc1142308582a4e26e11598bd0d26e6418365a9/Tools/BeatNet/convert_beatnet.py) — fixed 32-second Core ML ML Program, FP16, beat and downbeat probabilities. The source package is in `MeloX/Resources/Models/BeatNet/BeatNetBDA.mlpackage`.
- [Coda v0.1.6](https://github.com/Wow-CaiCai/Coda/tree/575e3643f752dd57f2a50dbded71237a168fd890/Sources/Coda/Core/Player/AutoMix/BeatNet) compiled the package with Core ML. The two weight blobs are identical.
- Coda Android [repacks the tensors](../tools/automix/convert.py) including the inline biases into `app/src/main/assets/beatnet.fp16`. The FP16 parameter values are unchanged. The Android runtime uses FP32 accumulation in a dedicated C++ implementation. Feature extraction, temporal decoding and whole-track merging follow [MeloX and Coda](MeloX.md). The original Python particle filter is outside the exported network and is not part of their decoder.

The model remains under CC BY 4.0. This notice identifies changes and does not imply endorsement.
