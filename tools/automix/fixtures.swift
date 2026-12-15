// SPDX-License-Identifier: AGPL-3.0-or-later
// Linux stand-ins for the UI-only enums in AutoMixPreferences.
enum AutoMixMode { case smart, fixed }
enum AutoMixFadeCurve { case equalPower, smooth, linear }
enum AutoMixFallbackBehavior { case crossfade, shortCrossfade, normal }

func track(_ bpm: Double, _ shift: Int) -> AutoMixTrackAnalysis {
    func signal(_ m: Int) -> [Float] {
        (0..<4800).map { Float(($0 * m + shift) % 101) / 100 }
    }
    let beats = (0..<188).map { Double($0) * 0.5 + 0.16 }
    let down = stride(from: 0, to: 180, by: 4).map { beats[$0] + 0.04 }
    return AutoMixTrackAnalysis(bpm: bpm, confidence: 0.73, beats: beats, downbeats: down, regionStart: 0,
        normalizedEnergy: signal(5), loudnessDecibels: signal(13).map { $0 * 24 - 32 },
        lowFrequencyRatios: signal(7), midFrequencyRatios: signal(17), highFrequencyRatios: signal(19),
        spectralNovelty: signal(3), modelBeatActivations: [], modelDownbeatActivations: [],
        featureStatistics: BeatNetFeatureStatistics(values: []), finalAllZeroSegmentCount: 0, analyzedSegmentCount: 3)
}

let a = track(120, 2)
for (bpm, bars, early, speed, skip) in [(62.0, 8, 4, true, true), (113, 4, 8, true, false),
                                        (242, 16, 0, false, true), (121, 8, 2, true, false)] {
    let b = track(bpm, 23)
    let config = AutoMixConfiguration(mode: .smart, transitionBars: bars, tailCutBars: early, fixedDuration: 8,
        preloadLeadTime: 90, fadeCurve: .equalPower, tempoMatchingEnabled: speed, maximumTempoAdjustmentPercent: 5,
        skipsQuietOpening: skip, minimumAnalysisConfidence: 0.42, analyzesStreamingTracks: true, fallbackBehavior: .crossfade)
    let plan = AutoMixTransitionPlanner.makePlan(configuration: config, outgoingDuration: 96, incomingDuration: 96,
                                                analysis: AutoMixPairAnalysis(outgoing: a, incoming: b))!
    let candidate = AutoMixTransitionScorer.bestCandidate(outgoing: a, incoming: b, outgoingDuration: 96, incomingDuration: 96,
        desiredOutgoingEnd: 96 - Double(early) * 2, transitionDuration: plan.duration, outgoingEndRate: plan.outgoingEndPlaybackRate,
        incomingStartRate: plan.incomingStartPlaybackRate, skipsQuietOpening: skip)!
    print("plan", bpm, plan.outgoingStartTime, plan.incomingStartTime, plan.duration,
          plan.outgoingEndPlaybackRate, plan.incomingStartPlaybackRate, candidate.score)
}
for p in [0.0, 0.13, 0.375, 0.5, 0.79, 1.0] {
    let gains = AutoMixFadeEnvelope.gains(at: p, curve: .equalPower)
    let eq = AutoMixEqualizerEnvelope.adjustments(at: p)
    let time = AutoMixTempoEnvelope.contentDuration(wallClockDuration: 8, startRate: 0.96, endRate: 1, through: p)
    print("envelope", p, gains, eq, time, AutoMixTempoEnvelope.progress(forContentDuration: time,
        wallClockDuration: 8, startRate: 0.96, endRate: 1))
}
for period in [15, 24, 50] {
    var activations: [(beat: Float, downbeat: Float)] = []
    for i in 0..<1600 {
        let base = Float(i % 7) * 0.001
        let beat: Float = (i % period == 3) ? 0.8 : base
        let downbeat: Float = (i % (4 * period) == 3) ? 0.91 : base
        activations.append((beat, downbeat))
    }
    let grid = BeatNetTemporalDecoder.decode(activations: activations, energy: [], loudnessDecibels: [],
        lowFrequencyRatios: [], midFrequencyRatios: [], highFrequencyRatios: [], spectralNovelty: [],
        featureStatistics: BeatNetFeatureStatistics(values: []), finalAllZeroSegmentCount: 0,
        analyzedSegmentCount: 1, regionStart: 32)
    print("grid", period, grid.bpm, grid.confidence, grid.beats.count, grid.downbeats.count,
          grid.beats.first!, grid.beats.last!, grid.downbeats.first!)
}
