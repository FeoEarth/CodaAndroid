// SPDX-License-Identifier: AGPL-3.0-or-later
#include "beatnet.h"
#include <jni.h>
#include <algorithm>
#include <cmath>
#include <stdexcept>

// No GetPrimitiveArrayCritical across inference. No persistent native handles,
// background threads, or player references. Cancellation is checked between windows.
extern "C" JNIEXPORT void JNICALL
Java_org_feoearth_coda_BeatNetNative_window(JNIEnv* env, jobject, jbyteArray packed,
                                            jfloatArray pcm, jfloatArray result) {
    using namespace beatnet;
    try {
        if (env->GetArrayLength(packed) != 2 * weights || env->GetArrayLength(pcm) != samples ||
            env->GetArrayLength(result) != planes * frames + 5)
            throw std::invalid_argument("BeatNet shape mismatch");
        std::vector<float> featuresIn(frames * features), signals(frames * planes);
        {
            std::vector<float> mono(samples);
            env->GetFloatArrayRegion(pcm, 0, samples, mono.data());
            if (env->ExceptionCheck()) return;
            extract(mono.data(), featuresIn.data(), signals.data());
        }
        std::vector<uint16_t> model(weights);
        env->GetByteArrayRegion(packed, 0, 2 * weights, reinterpret_cast<jbyte*>(model.data()));
        if (env->ExceptionCheck()) return;
        predict(model.data(), featuresIn.data(), signals.data() + 6 * frames, signals.data() + 7 * frames);
        // MeloX BeatNetFeatureStatistics. Return five scalars instead of copying
        // 435,200 features into the managed heap just to compute these diagnostics.
        double sum = 0;
        int finite = 0, nonzero = 0;
        float maximum = 0;
        for (float value : featuresIn) {
            if (!std::isfinite(value)) continue;
            maximum = std::max(maximum, value);
            sum += value;
            ++finite;
            if (std::abs(value) > .000001f) ++nonzero;
        }
        const float stats[] = { maximum, finite ? float(sum / finite) : 0,
                                float(nonzero), float(finite), float(featuresIn.size()) };
        env->SetFloatArrayRegion(result, 0, frames * planes, signals.data());
        if (!env->ExceptionCheck()) env->SetFloatArrayRegion(result, frames * planes, 5, stats);
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
    }
}
