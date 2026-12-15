// SPDX-License-Identifier: AGPL-3.0-or-later
// Pass the native feature and activation planes through the original Swift decoder,
// merge and planner. No AVFoundation or Core ML frameworks required on Linux.
enum BeatNetFeatureExtractor { static let windowDuration = 32.0 }

func recording(_ name: String) throws -> AutoMixTrackAnalysis {
    var windows: [AutoMixTrackAnalysis] = []
    for index in 0...1 {
        let path = URL(fileURLWithPath: "\(CommandLine.arguments[1])/\(name).\(index)")
        let data = try Data(contentsOf: path)
        let values = data.withUnsafeBytes { Array($0.bindMemory(to: Float.self)) }
        precondition(values.count == 1600 * 8)
        func plane(_ i: Int) -> [Float] { Array(values[i * 1600 ..< (i + 1) * 1600]) }
        let grid = BeatNetTemporalDecoder.decode(
            activations: Array(zip(plane(6), plane(7))), energy: plane(0), loudnessDecibels: plane(1),
            lowFrequencyRatios: plane(2), midFrequencyRatios: plane(3), highFrequencyRatios: plane(4),
            spectralNovelty: plane(5), featureStatistics: BeatNetFeatureStatistics(values: []),
            finalAllZeroSegmentCount: 0, analyzedSegmentCount: 1, regionStart: Double(index * 32))
        windows.append(grid)
    }
    return mergeFullTrackSegments(windows, duration: 48)
}

let firstTrack = try recording("1111")
let secondTrack = try recording("2222")
let tempoTrack = try recording("tempo")
for (mode, threshold, secondTrack) in [(AutoMixMode.fixed, 0.42, secondTrack),
                                       (.smart, 0.42, secondTrack), (.smart, 0.36, secondTrack),
                                       (.smart, 0.36, tempoTrack)] {
    let config = AutoMixConfiguration(mode: mode, transitionBars: threshold == 0.42 ? 8 : 4,
        tailCutBars: threshold == 0.42 ? 4 : 0, fixedDuration: 8, preloadLeadTime: 90,
        fadeCurve: .equalPower, tempoMatchingEnabled: true, maximumTempoAdjustmentPercent: 5,
        skipsQuietOpening: true, minimumAnalysisConfidence: threshold,
        analyzesStreamingTracks: true, fallbackBehavior: .crossfade)
    let plan = AutoMixTransitionPlanner.makePlan(configuration: config, outgoingDuration: 48,
        incomingDuration: 48, analysis: AutoMixPairAnalysis(outgoing: firstTrack, incoming: secondTrack))!
    print("recording", plan.kind.rawValue, plan.outgoingStartTime, plan.incomingStartTime, plan.duration,
          plan.outgoingEndPlaybackRate, plan.incomingStartPlaybackRate)
}
