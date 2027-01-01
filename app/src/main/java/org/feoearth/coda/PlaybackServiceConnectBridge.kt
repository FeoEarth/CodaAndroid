// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Shared non-interruptive track playability & stream pre-resolution bridge used by:
 * - TV-side [TvConnectPlaybackHost] during `/api/connect/handoff/prepare` and remote `set_queue`.
 * - Phone-side [CodaConnectController] during TV -> Phone prepare-before-switch.
 *
 * Strictly resolves audio via this device's own plugins & accounts; never reads or transfers
 * credentials from another device and never touches the active [ExoPlayer].
 */
@UnstableApi
internal suspend fun verifyConnectTrackCompatibility(
    slot: ConnectSlotWire,
    deviceLabel: String,
    preferences: SharedPreferences,
    preference: PlaybackPreference,
    lx: LxSource,
    scheduler: PlaybackResolutionScheduler,
    resources: PlaybackResourceResolver,
): TvTrackVerification {
    val track = slot.track
    if (slot.localOnly || track.localUri != null) {
        return TvTrackVerification.Failed(
            TvTrackVerificationFailure(
                ConnectErrorReason.LOCAL_FILE,
                "本地文件暂不支持跨设备播放，已保持当前播放",
            ),
        )
    }
    if (slot.privateCloudOnly || track.privateCloud) {
        return TvTrackVerification.Failed(
            TvTrackVerificationFailure(
                ConnectErrorReason.PRIVATE_CLOUD,
                "私密云盘曲目暂不支持跨设备接续，已保持当前播放",
            ),
        )
    }
    val provider = track.playbackProvider
    if (provider == null || track.remoteKey.isBlank()) {
        val reason = if (slot.offlineCacheSource) {
            ConnectErrorReason.OFFLINE_CACHE_UNSUPPORTED
        } else {
            ConnectErrorReason.SOURCE_UNRESOLVABLE
        }
        val msg = if (slot.offlineCacheSource) {
            "此离线缓存曲目无法在${deviceLabel}解析在线音源，已保持当前播放"
        } else {
            "该曲目缺少有效的在线平台标识，无法在${deviceLabel}播放"
        }
        return TvTrackVerification.Failed(TvTrackVerificationFailure(reason, msg))
    }

    val disabled = readPlatformDirectory(preferences).disabled
    val installedCatalogs = PluginHub.providers().toSet()
    val installedMatching = PluginHub.providers(matching = true).toSet()
    val hasCustomEnabled = RuntimeSafety.mode.extensions && lx.sources.value.any(CustomAudioSource::enabled)
    val alternatesEnabled = preferences.getBoolean("alternate-streams", true)
    val providerInstalled = provider in installedCatalogs || provider in installedMatching
    val providerDisabled = provider in disabled
    val accountExpired = PlaybackAccounts.version(provider).expired

    if (accountExpired && !hasCustomEnabled && !alternatesEnabled) {
        return TvTrackVerification.Failed(
            TvTrackVerificationFailure(
                ConnectErrorReason.ACCOUNT_EXPIRED,
                "${deviceLabel}「${provider.label}」账号已过期，请在${deviceLabel}重新登录，已保持当前播放",
            ),
        )
    }
    if ((!providerInstalled || providerDisabled) && !hasCustomEnabled && !alternatesEnabled) {
        return TvTrackVerification.Failed(
            TvTrackVerificationFailure(
                ConnectErrorReason.MISSING_PLUGIN,
                "${deviceLabel}未安装或未启用「${provider.label}」插件，已保持当前播放",
            ),
        )
    }

    return try {
        val resolved = withContext(Dispatchers.IO) {
            scheduler.resolve(
                track = track,
                preference = preference,
                alternates = alternatesEnabled,
                aggregate = false,
                priority = ResolutionPriority.Playback,
            )
        }
        TvTrackVerification.Ready { resourceId ->
            resources.prepare(resourceId, resolved)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        TvTrackVerification.Failed(
            classifyConnectVerificationError(
                error = error,
                slot = slot,
                provider = provider,
                providerInstalled = providerInstalled,
                providerDisabled = providerDisabled,
                accountExpired = accountExpired,
                deviceLabel = deviceLabel,
            ),
        )
    }
}

internal fun classifyConnectVerificationError(
    error: Throwable,
    slot: ConnectSlotWire,
    provider: MusicProvider,
    providerInstalled: Boolean,
    providerDisabled: Boolean,
    accountExpired: Boolean,
    deviceLabel: String,
): TvTrackVerificationFailure {
    val routeIssue = (error as? PlaybackResolutionFailure)?.routeIssue
    val kind = classifyPlaybackFailure(error)
    return when {
        accountExpired -> TvTrackVerificationFailure(
            ConnectErrorReason.ACCOUNT_EXPIRED,
            "${deviceLabel}「${provider.label}」账号已过期，请在${deviceLabel}重新登录，已保持当前播放",
        )
        !providerInstalled || providerDisabled || routeIssue == PlaybackRouteIssue.NoProvider -> TvTrackVerificationFailure(
            ConnectErrorReason.MISSING_PLUGIN,
            "${deviceLabel}未安装或未启用「${provider.label}」插件，已保持当前播放",
        )
        kind == PlaybackFailureKind.Authorization -> TvTrackVerificationFailure(
            ConnectErrorReason.ACCOUNT_REQUIRED,
            "${deviceLabel}「${provider.label}」需要登录账号或相应权限才能播放「${slot.track.title}」，已保持当前播放",
        )
        slot.offlineCacheSource -> TvTrackVerificationFailure(
            ConnectErrorReason.OFFLINE_CACHE_UNSUPPORTED,
            "此离线缓存曲目无法在${deviceLabel}解析在线音源，已保持当前播放",
        )
        routeIssue == PlaybackRouteIssue.ManualOnly || routeIssue == PlaybackRouteIssue.CrossPlatformOff -> TvTrackVerificationFailure(
            ConnectErrorReason.MISSING_AUDIO_SOURCE,
            "${deviceLabel}暂无「${provider.label}」可用音源，请检查插件与音源设置，已保持当前播放",
        )
        else -> TvTrackVerificationFailure(
            ConnectErrorReason.SOURCE_UNRESOLVABLE,
            "${deviceLabel}无法解析「${slot.track.title}」的音频源，已保持当前播放",
        )
    }
}

/**
 * Waits on the main looper until [player] reaches [Player.STATE_READY] (while kept paused
 * with `playWhenReady = false`) or fails/times out, guaranteeing silent target readiness
 * before pausing the source device.
 */
@UnstableApi
internal suspend fun awaitExoPlayerReadyOnMain(player: ExoPlayer, timeoutMs: Long = 6_000L): Boolean =
    withContext(Dispatchers.Main.immediate) {
        if (player.playerError != null) return@withContext false
        if (player.playbackState == Player.STATE_READY) return@withContext true
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY && continuation.isActive) {
                            player.removeListener(this)
                            continuation.resume(true)
                        } else if (playbackState == Player.STATE_IDLE && player.playerError != null && continuation.isActive) {
                            player.removeListener(this)
                            continuation.resume(false)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (continuation.isActive) {
                            player.removeListener(this)
                            continuation.resume(false)
                        }
                    }
                }
                player.addListener(listener)
                continuation.invokeOnCancellation {
                    player.removeListener(listener)
                }
                if (player.playerError != null && continuation.isActive) {
                    player.removeListener(listener)
                    continuation.resume(false)
                } else if (player.playbackState == Player.STATE_READY && continuation.isActive) {
                    player.removeListener(listener)
                    continuation.resume(true)
                }
            }
        } ?: false
    }
