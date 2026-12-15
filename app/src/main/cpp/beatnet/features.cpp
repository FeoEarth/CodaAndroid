// SPDX-License-Identifier: GPL-3.0-only
// BeatNetFeatureExtractor.swift, MeloX 8dc11423 and Coda v0.1.6.
#include "beatnet.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <limits>
#include <stdexcept>

namespace beatnet {
namespace {
constexpr int window = 1411, hop = 441, fft = 2048;
constexpr double pi = 3.141592653589793;
constexpr float tiny = std::numeric_limits<float>::denorm_min();
using Signal = std::array<float, frames>;

struct Filter {
    int first, group;
    std::vector<float> weights;
};

// vDSP's forward real FFT followed by a 0.5 scale is the ordinary unscaled DFT.
// DC is real. The packed Nyquist component is not a feature bin.
struct Bank {
    int reverse[fft] = {};
    float hann[window], cosine[fft / 2], sine[fft / 2];
    std::vector<Filter> filters;
    int groups[3] = {};

    Bank() {
        for (int i = 0; i < window; ++i)
            hann[i] = float(.5 - .5 * std::cos(2 * pi * i / window));
        for (int i = 0; i < fft / 2; ++i) {
            cosine[i] = float(std::cos(2 * pi * i / fft));
            sine[i] = float(-std::sin(2 * pi * i / fft));
        }
        for (int i = 1; i < fft; ++i)
            reverse[i] = (reverse[i / 2] >> 1) | ((i & 1) << 10);

        constexpr double spacing = 22050.0 / 1410;
        const int left = int(std::floor(std::log2(30. / 440) * 24));
        const int right = int(std::ceil(std::log2(17000. / 440) * 24));
        std::vector<int> bins;
        for (int i = left; i < right; ++i) {
            const double hz = 440 * std::pow(2., i / 24.);
            if (hz < 30 || hz > 17000) continue;
            int bin = std::clamp(int(std::round(hz / spacing)), 1, 704);
            if (bins.empty() || bin != bins.back()) bins.push_back(bin);
        }
        if (bins.size() != bands + 2) throw std::runtime_error("BeatNet filter bank");
        auto map = [](int bin) { return int(std::round(bin * spacing / (22050.0 / fft))); };
        for (int i = 0; i < bands; ++i) {
            const double hz = bins[i + 1] * spacing;
            const int start = map(bins[i]), center = map(bins[i + 1]), stop = map(bins[i + 2]);
            Filter filter{start + 1, hz < 250 ? 0 : hz < 4000 ? 1 : 2, {}};
            float sum = 0;
            for (int j = start + 1; j < std::min(stop, fft / 2); ++j) {
                const float value = j < center ? float(j - start) / (center - start)
                                               : float(stop - j) / (stop - center);
                sum += value;
                filter.weights.push_back(value);
            }
            for (auto& value : filter.weights) value /= std::max(sum, tiny);
            ++groups[filter.group];
            filters.push_back(std::move(filter));
        }
    }

    float transform(const float* pcm, int offset, float* magnitude) const {
        float real[fft] = {}, imag[fft] = {}, energy = 0;
        for (int i = std::max(0, -offset); i < std::min(window, samples - offset); ++i) {
            const float x = pcm[offset + i];
            real[reverse[i]] = x * hann[i];
            energy += x * x;
        }
        for (int half = 1; half < fft; half *= 2) {
            const int step = fft / (2 * half);
            for (int base = 0; base < fft; base += half * 2) {
                for (int j = 0; j < half; ++j) {
                    const int a = base + j, b = a + half;
                    const float c = cosine[j * step], s = sine[j * step];
                    const float r = c * real[b] - s * imag[b];
                    const float im = c * imag[b] + s * real[b];
                    real[b] = real[a] - r;
                    imag[b] = imag[a] - im;
                    real[a] += r;
                    imag[a] += im;
                }
            }
        }
        for (int i = 0; i < fft / 2; ++i)
            magnitude[i] = std::sqrt(real[i] * real[i] + imag[i] * imag[i]);
        return std::sqrt(energy / window);
    }
};

void normalize(float* values) {
    Signal sorted;
    std::copy_n(values, frames, sorted.begin());
    std::sort(sorted.begin(), sorted.end());
    if (sorted.back() <= 0) return;
    const float reference = std::max({sorted[int((frames - 1) * .9)], sorted.back() * .25f, tiny});
    for (int i = 0; i < frames; ++i) values[i] = std::clamp(values[i] / reference, 0.f, 1.f);
}
} // namespace

void extract(const float* mono, float* input, float* signals) {
    static const Bank bank;
    float previous[bands] = {}, magnitude[fft / 2];
    float* energy = signals;
    float* novelty = signals + 5 * frames;
    for (int frame = 0; frame < frames; ++frame, input += features) {
        energy[frame] = bank.transform(mono, frame * hop - window / 2, magnitude);
        signals[frames + frame] = std::max(20.f * std::log10(std::max(energy[frame], 1e-6f)), -120.f);
        float flux = 0, sums[3] = {};
        for (int i = 0; i < bands; ++i) {
            const auto& filter = bank.filters[i];
            float filtered = 0;
            for (size_t j = 0; j < filter.weights.size(); ++j)
                filtered += magnitude[filter.first + j] * filter.weights[j];
            const float log = std::log10(filtered + 1);
            input[i] = log;
            input[bands + i] = std::max(log - previous[i], 0.f);
            flux += input[bands + i];
            previous[i] = log;
            sums[filter.group] += log;
        }
        for (int i = 0; i < 3; ++i) sums[i] /= std::max(bank.groups[i], 1);
        const float total = std::max(sums[0] + sums[1] + sums[2], tiny);
        for (int i = 0; i < 3; ++i) signals[(2 + i) * frames + frame] = sums[i] / total;
        novelty[frame] = frame == 0 ? 0 : flux;
    }
    normalize(energy);
    normalize(novelty);
    float prefix[frames + 1] = {};
    for (int i = 0; i < frames; ++i) prefix[i + 1] = prefix[i] + energy[i];
    Signal average;
    for (int i = 0; i < frames; ++i) {
        const int a = std::max(i - 10, 0), b = std::min(i + 11, frames);
        average[i] = (prefix[b] - prefix[a]) / (b - a);
        novelty[i] = novelty[i] * .72f + std::abs(average[i] - average[std::max(i - 25, 0)]) * .28f;
    }
    normalize(novelty);
}
} // namespace beatnet
