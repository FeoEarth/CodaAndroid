# MeloX playback and lyrics synchronization

Copyright MeloX contributors. GPL-3.0-only. [License](MeloX-LICENSE)

Android adapts `LyricPlaybackClock`, `LyricPlaybackTimeline`, `LyricsCursor`, `TimedLyricTextBuilder`, `LyricWordSegmenter`, `LyricHighlightRevealProgress`, `LyricLongToneEmphasis` and scroll tracking from Coda v0.1.4. Coda credits MeloX revision `a41ea0e1e1fa69fb543d827b853fe3aff5420951` for these algorithms. The cascade and timed-word springs follow Coda's iOS adaptation of MeloX revision `09713edb847a0f0a3515a34f779cc630d4fe5985`. [Coda attribution](https://github.com/Wow-CaiCai/Coda/blob/6bcc56c13a02091a90ef7bd1dc4d9104855700cd/ThirdPartyNotices/MeloX.md) · [MeloX source](https://github.com/youshen2/MeloX)

The 0.1.5 lyrics update adapts the vocalist labels, agent alignment, and overlapping focus rules in Coda’s `LyricDuetParser`, `LyricModels`, and `LyricPlaybackTimeline` from the same MeloX revision `a41ea0e1e1fa69fb543d827b853fe3aff5420951`.

The Android lyric layout, timing and scroll updates follow [Coda 0.1.6](https://github.com/Wow-CaiCai/Coda/tree/575e3643f752dd57f2a50dbded71237a168fd890/Sources/Coda) and [MeloX](https://github.com/youshen2/MeloX/tree/0b5ee73a9d0adfc4e35620059c90db033efa0460). Android uses its own paragraph shaping and ink bounds to keep joined glyphs together.

## Phone portrait player transition references

Coda's Android player uses MeloX Android's shared-element transition as a behavioral reference for interactive seeking, the receding page and the vertical landing motion. The window geometry and backdrop recording use Coda's layout and material. [XTH-LOVE v0.6.5](https://github.com/XTH-LOVE/MeloX-Android/tree/0.6.5) · [XTH-LOVE revision 7c3f62c](https://github.com/XTH-LOVE/MeloX-Android/tree/7c3f62c4ff3570aac11b039a0bd96d42cde72e74) · [MeloX-Third revision f95a4d5](https://github.com/MeloX-Third/MeloX-Android/tree/f95a4d5b96ac21948adde83e97a3c8861155ec29)

## AutoMix

Copyright youshen2 and MeloX contributors. [GPL-3.0-only](MeloX-LICENSE).

The direct sources are [MeloXDesktop/Core/Playback/AutoMix](https://github.com/youshen2/MeloX/tree/8dc1142308582a4e26e11598bd0d26e6418365a9/MeloXDesktop/Core/Playback/AutoMix) at `8dc1142308582a4e26e11598bd0d26e6418365a9` and the [Coda v0.1.6 adaptation by Wow-CaiCai and contributors](https://github.com/Wow-CaiCai/Coda/tree/575e3643f752dd57f2a50dbded71237a168fd890/Sources/Coda/Core/Player/AutoMix). See also [Coda's notice](https://github.com/Wow-CaiCai/Coda/blob/575e3643f752dd57f2a50dbded71237a168fd890/ThirdPartyNotices/MeloX.md).

- The Android C++ and Kotlin ports adapt BeatNetFeatureExtractor, AutoMixAudioAnalyzer and BeatNetTemporalDecoder. The [BeatNet model has its own license and conversion history](BeatNet.md).
- AutoMixPlanner, AutoMixScorer and AutoMixEnvelopes adapt AutoMixTransitionPlanner, AutoMixTransitionScorer, AutoMixTransitionSignalMetrics, AutoMixTransitionOverlapScorer and the fade, equalizer and tempo envelopes.
- AutoMixEngine, AutoMixPreparation and AutoMixTransition adapt the desktop coordinator and deck controller, including midpoint handoff and cancellation. Media3, ExoPlayer, Android PCM processing and the existing playback resolver, queue, cache and session replace the Apple playback infrastructure.
- AutoMixOptions, the settings section and now-playing progress badge follow Coda's AutoMixPreferences and UI.
