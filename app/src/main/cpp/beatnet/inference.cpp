// SPDX-License-Identifier: GPL-3.0-only
// BeatNet generic CRNN, Mojtaba Heydari. Architecture and gate mapping from
// MeloX Tools/BeatNet/convert_beatnet.py and Coda v0.1.6 BeatNetBDA/model.mil.
#include "beatnet.h"
#include <algorithm>
#include <cmath>

namespace beatnet {
namespace {
// All Android ABIs, including ARMv7 without FP16 instructions. The packaged
// weights are finite. Expand once per window and accumulate in FP32.
float expand(uint16_t bits) {
    const int exponent = (bits >> 10) & 31;
    const int fraction = bits & 1023;
    const float value = std::ldexp(float(fraction + (exponent ? 1024 : 0)), std::max(1, exponent) - 25);
    return bits & 0x8000 ? -value : value;
}

// Transpose on unpack. Contiguous, independent output elements allow SIMD
// without changing the reduction order or requiring a CPU-specific library.
template<int rows, int columns>
struct Matrix {
    std::vector<float> w;
    explicit Matrix(const uint16_t*& src) : w(rows * columns) {
        for (int i = 0; i < rows; ++i)
            for (int j = 0; j < columns; ++j) w[j * rows + i] = expand(*src++);
    }

    void add(const float* x, float* __restrict y) const {
        for (int j = 0; j < columns; ++j) {
            const float* column = w.data() + j * rows;
            const float value = x[j];
            for (int i = 0; i < rows; ++i) y[i] += column[i] * value;
        }
    }
};

template<int size>
struct Vector {
    float v[size];
    explicit Vector(const uint16_t*& src) {
        for (auto& x : v) x = expand(*src++);
    }
};

float sigmoid(float x) { return 1.f / (1.f + std::exp(-x)); }

struct Lstm {
    Matrix<gates, hidden> input, recurrent;
    Vector<gates> bias;
    float state[hidden] = {}, cell[hidden] = {};

    explicit Lstm(const uint16_t*& src) : input(src), recurrent(src), bias(src) {}

    void step(const float* x) {
        float z[gates];
        std::copy_n(bias.v, gates, z);
        input.add(x, z);
        recurrent.add(state, z);
        // Core ML uses I,F,O,G and a single fused bias. No state crosses a window.
        for (int i = 0; i < hidden; ++i) {
            cell[i] = sigmoid(z[i + hidden]) * cell[i] +
                      sigmoid(z[i]) * std::tanh(z[i + 3 * hidden]);
            state[i] = sigmoid(z[i + 2 * hidden]) * std::tanh(cell[i]);
        }
    }
};
} // namespace

void predict(const uint16_t* half, const float* input, float* beat, float* downbeat) {
    const Vector<20> kernels(half);
    const Vector<2> biases(half);
    const Matrix<hidden, 262> projection(half);
    const Vector<hidden> offset(half);
    Lstm first(half), second(half);
    const Matrix<3, hidden> classifier(half);
    const Vector<3> bias(half);
    for (int t = 0; t < frames; ++t, input += features) {
        float pooled[262];
        // Conv1d(1,2,10) -> ReLU -> MaxPool1d(2). The last unpaired bin is discarded.
        for (int c = 0; c < 2; ++c) {
            for (int j = 0; j < 131; ++j) {
                float a = biases.v[c], b = a;
                for (int k = 0; k < 10; ++k) {
                    const float w = kernels.v[c * 10 + k];
                    a += input[2 * j + k] * w;
                    b += input[2 * j + k + 1] * w;
                }
                pooled[c * 131 + j] = std::max({a, b, 0.f});
            }
        }
        float projected[hidden], logits[3];
        std::copy_n(offset.v, hidden, projected);
        projection.add(pooled, projected);
        first.step(projected);
        second.step(first.state);
        std::copy_n(bias.v, 3, logits);
        classifier.add(second.state, logits);
        const float peak = std::max({logits[0], logits[1], logits[2]});
        for (auto& value : logits) value = std::exp(value - peak);
        const float total = logits[0] + logits[1] + logits[2];
        beat[t] = logits[0] / total;
        downbeat[t] = logits[1] / total;
    }
}
} // namespace beatnet
