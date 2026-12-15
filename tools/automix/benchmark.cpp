// SPDX-License-Identifier: AGPL-3.0-or-later
#include "beatnet.h"
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <fstream>

using namespace beatnet;
using Clock = std::chrono::steady_clock;

int main(int argc, char** argv) {
    if (argc != 5) return 1;
    std::vector<uint16_t> model(weights);
    std::vector<float> audio(samples), signal(frames * planes), matrix(frames * features);
    if (!std::ifstream(argv[1], std::ios::binary).read(reinterpret_cast<char*>(model.data()), weights * 2) ||
        !std::ifstream(argv[2], std::ios::binary).read(reinterpret_cast<char*>(audio.data()), samples * 4)) return 2;
    double fft[5], crnn[5];
    for (int pass = -1; pass < 5; ++pass) {
        const auto start = Clock::now();
        extract(audio.data(), matrix.data(), signal.data());
        const auto mid = Clock::now();
        predict(model.data(), matrix.data(), signal.data() + 6 * frames, signal.data() + 7 * frames);
        const auto end = Clock::now();
        if (pass >= 0) {
            fft[pass] = std::chrono::duration<double, std::milli>(mid - start).count();
            crnn[pass] = std::chrono::duration<double, std::milli>(end - mid).count();
        }
    }
    std::sort(fft, fft + 5);
    std::sort(crnn, crnn + 5);
    std::printf("Median extraction %.2f ms, CRNN %.2f ms\n", fft[2], crnn[2]);
    std::ofstream(argv[3], std::ios::binary).write(reinterpret_cast<char*>(matrix.data()), matrix.size() * 4);
    std::ofstream(argv[4], std::ios::binary).write(reinterpret_cast<char*>(signal.data()), signal.size() * 4);
}
