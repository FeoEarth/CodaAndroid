// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** No audio request was made. Do not attribute a missing route to the catalog's network. */
internal enum class PlaybackRouteIssue(val event: String, val explanation: String) {
    MissingIdentity("match.incomplete", "歌曲信息不足，无法核对同一录音"),
    ManualOnly("match.manual", "其他平台未授权自动选源，可手动匹配"),
    CrossPlatformOff("match.disabled", "当前播放未启用跨平台匹配，可手动选源"),
    NoProvider("match.unavailable", "当前平台仅提供曲目，请启用其他播放平台或自定义音源"),
    NoSearch("match.no_search", "没有可用的同曲版本，请检查其他平台的搜索权限"),
    NoRecording("match.not_found", "没有找到可核验的同一录音"),
    PrefetchRestricted("match.no_prefetch", "可播放的平台未允许预加载"),
}

internal fun catalogRouteIssue(
    track: Track, alternates: Boolean, providers: List<MusicProvider>, background: Boolean,
    permits: (MusicProvider, String) -> Boolean,
): PlaybackRouteIssue = when {
    !track.canMatchPlaybackSource() -> PlaybackRouteIssue.MissingIdentity
    providers.isEmpty() -> PlaybackRouteIssue.NoProvider
    !alternates -> PlaybackRouteIssue.CrossPlatformOff
    providers.none { permits(it, "automatic") } -> PlaybackRouteIssue.ManualOnly
    background && providers.none { permits(it, "automatic") && permits(it, "prefetch") } ->
        PlaybackRouteIssue.PrefetchRestricted
    else -> PlaybackRouteIssue.NoProvider
}
