// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID

internal const val LIBRARY_ROOT = "coda.library"
// Shared wire names with Android Auto. Notification and widget actions use the same handlers.
internal const val FAVORITE_ACTION = "coda.car.favorite"
internal const val SHUFFLE_ACTION = "coda.car.shuffle"
internal const val REPEAT_ACTION = "coda.car.repeat"
internal const val DESKTOP_ACTION = "coda.media.desktop"

internal fun <T> CoroutineScope.mediaFuture(work: suspend () -> T): ListenableFuture<T> {
    val future = SettableFuture.create<T>()
    val job = launch(CodaLogger.context()) {
        try {
            future.set(work())
        } catch (cancelled: CancellationException) {
            future.cancel(false)
            throw cancelled
        } catch (error: Exception) {
            future.setException(error)
        }
    }
    job.invokeOnCompletion { if (!future.isDone) future.cancel(false) }
    future.addListener({ if (future.isCancelled) job.cancel() }, Runnable::run)
    return future
}

// An imported track's internal id includes a SAF URI. Never use that as a public media id.
internal fun Track.systemId(): String =
    if (localUri != null && id.startsWith("local:") && HandoffCodec.uuid(id.removePrefix("local:"))) id
    else if (localUri != null || privateCloud || id.startsWith("local:")) {
        "coda.item." + UUID.nameUUIDFromBytes(id.toByteArray())
    } else id

internal fun Track.systemMetadata(): MediaMetadata.Builder = MediaMetadata.Builder()
    .setTitle(title.take(512)).setArtist(artist.take(512)).setAlbumTitle(album.take(512))
    .apply {
        localInfo?.let { local ->
            setAlbumArtist(local.albumArtist)
            setGenre(local.genre)
            setDiscNumber(local.disc)
            setTrackNumber(local.number)
            setReleaseYear(local.year)
        }
    }
    .setDurationMs(duration.takeIf { it > 0L })
    .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
    .setArtworkUri(artwork?.takeIf { it.length <= 2048 && (it.startsWith("https://") || it.localCoverUri()) }?.toUri())
    .setUserRating(HeartRating())

internal fun Track.libraryItem() = MediaItem.Builder().setMediaId(systemId())
    .setMediaMetadata(systemMetadata().build()).build()

internal enum class MediaAccess { Denied, Transport, Library, Auto, Notification, App }

internal const val AUTO_PACKAGE = "com.google.android.projection.gearhead"

// Android Auto has its own release and rotated release certificates, distinct from Play services.
// https://github.com/android/uamp/blob/main/common/src/main/res/xml/allowed_media_browser_callers.xml
private val autoCertificates = setOf(
    "fdb00c43dbde8b51cb312aa81d3b5fa17713adb94b28f598d77f8eb89daceedf",
    "1ca8dcc0bed3cbd872d2cb791200c0292ca9975768a82d676b8b424fb65b5295",
)

@Suppress("DEPRECATION")
internal fun Context.verifiedAuto(packageName: String, uid: Int): Boolean {
    if (packageName != AUTO_PACKAGE || uid < 0 && Build.VERSION.SDK_INT >= 28) return false
    return try {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = packageManager.getPackageInfo(packageName, flags)
        if (uid >= 0 && info.applicationInfo?.uid != uid) {
            CarDiagnostics.record("auth.uid", SessionError.ERROR_PERMISSION_DENIED)
            return false
        }
        val signers = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.takeUnless { it.hasMultipleSigners() }?.signingCertificateHistory
        } else info.signatures?.singleOrNull()?.let { arrayOf(it) }
        val signed = signers?.any { Hashing.sha256Hex(it.toByteArray()) in autoCertificates } == true
        if (!signed) CarDiagnostics.record("auth.certificate", SessionError.ERROR_PERMISSION_DENIED)
        signed
    } catch (error: Exception) {
        CarDiagnostics.record("auth.package", SessionError.ERROR_PERMISSION_DENIED, error)
        false
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Context.accessFor(session: MediaSession, info: MediaSession.ControllerInfo): MediaAccess {
    val uid = info.uid
    val name = info.packageName
    val modern = info.controllerVersion != MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION
    val self = uid == Process.myUid()
    if (self && name == packageName && modern) {
        return if (session.isMediaNotificationController(info)) MediaAccess.Notification else MediaAccess.App
    }
    if (name == AUTO_PACKAGE) {
        // Only the Oreo framework transport may omit the UID, never a modern controller.
        return if ((uid >= 0 || !modern && !info.isPackageNameVerified) && verifiedAuto(name, uid)) MediaAccess.Auto else MediaAccess.Denied
    }
    val permission = "android.permission.MEDIA_CONTENT_CONTROL"
    val privileged = uid == Process.SYSTEM_UID ||
        (uid >= 0 && checkPermission(permission, -1, uid) == PackageManager.PERMISSION_GRANTED) ||
        (uid < 0 && !modern && Build.VERSION.SDK_INT < 28 && info.isTrusted &&
            packageManager.checkPermission(permission, name) == PackageManager.PERMISSION_GRANTED)
    val verified = info.isPackageNameVerified || uid >= 0 && packageManager.getPackagesForUid(uid)?.contains(name) == true
    val selectedAssistant = verified && !self && !privileged && listOf("assistant", "voice_interaction_service").any { key ->
        val component = runCatching { Settings.Secure.getString(contentResolver, key) }.getOrNull() ?: return@any false
        ComponentName.unflattenFromString(component)?.packageName == name
    }
    return when {
        privileged || selectedAssistant ||
            (verified && info.isTrusted && name == "com.android.systemui") -> MediaAccess.Library
        // Framework callbacks on Oreo have no UID. Grant transport only.
        info.isTrusted || (!modern && Build.VERSION.SDK_INT < 28 && uid < 0) -> MediaAccess.Transport
        else -> MediaAccess.Denied
    }
}

internal val MediaAccess.canBrowse get() = this != MediaAccess.Denied && this != MediaAccess.Transport

@androidx.annotation.OptIn(UnstableApi::class)
internal fun MediaAccess.playerCommands(): Player.Commands {
    if (this == MediaAccess.App) return MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
    if (this == MediaAccess.Denied) return Player.Commands.EMPTY
    return Player.Commands.Builder().addAll(
        Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP,
        Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
        Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_AUDIO_ATTRIBUTES,
    ).addIf(Player.COMMAND_SET_MEDIA_ITEM, canBrowse).apply {
        // Media3 mirrors the notification controller's commands to the platform session.
        if (this@playerCommands == MediaAccess.Auto || this@playerCommands == MediaAccess.Notification) {
            addAll(Player.COMMAND_GET_TIMELINE, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
        }
    }.build()
}

internal fun MediaAccess.sessionCommands(): SessionCommands {
    val commands = SessionCommands.Builder()
    if (canBrowse) {
        commands.add(SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT)
            .add(SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN)
            .add(SessionCommand.COMMAND_CODE_LIBRARY_GET_ITEM)
            .add(SessionCommand.COMMAND_CODE_LIBRARY_SEARCH)
            .add(SessionCommand.COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT)
            .add(SessionCommand.COMMAND_CODE_LIBRARY_SUBSCRIBE)
            .add(SessionCommand.COMMAND_CODE_LIBRARY_UNSUBSCRIBE)
            .add(SessionCommand.COMMAND_CODE_SESSION_SET_RATING)
        for (action in listOf(FAVORITE_ACTION, SHUFFLE_ACTION, REPEAT_ACTION, TRASH_ACTION)) {
            commands.add(SessionCommand(action, Bundle.EMPTY))
        }
    }
    if (this == MediaAccess.App) {
        for (action in listOf(SLEEP_TIMER, MIX_AUDIO, SWITCH_AUDIO_QUALITY, SWITCH_PLAYBACK_SOURCE,
                PROBE_PLAYBACK_SOURCES, EDIT_PLAYBACK_QUEUE, PLAYBACK_HANDOFF, DESKTOP_ACTION,
                CODA_CONNECT_SWITCH_TV, CODA_CONNECT_SWITCH_LOCAL, CODA_CONNECT_DISCONNECT, CODA_CONNECT_VOLUME)) {
            commands.add(SessionCommand(action, Bundle.EMPTY))
        }
    }
    return commands.build()
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Player.showPauseButton() = !androidx.media3.common.util.Util.shouldShowPlayButton(this)

internal fun nextRepeatMode(mode: Int) = when (mode) {
    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
    else -> Player.REPEAT_MODE_OFF
}

internal data class MediaButtons(val favorite: Boolean, val shuffled: Boolean, val repeat: Int, val radio: RadioMode? = null) {
    @androidx.annotation.OptIn(UnstableApi::class)
    fun preferences(): List<CommandButton> {
        fun button(action: String, label: String, icon: Int, slot: Int) = CommandButton.Builder(icon)
            .setDisplayName(label).setSessionCommand(SessionCommand(action, Bundle.EMPTY))
            .setSlots(slot, CommandButton.SLOT_OVERFLOW).build()
        val buttons = listOf(
            button(FAVORITE_ACTION, if (favorite) "取消本地收藏" else "本地收藏",
                if (favorite) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED,
                CommandButton.SLOT_BACK_SECONDARY),
            button(SHUFFLE_ACTION, if (shuffled) "随机播放" else "顺序播放",
                when {
                    shuffled -> CommandButton.ICON_SHUFFLE_ON
                    else -> CommandButton.ICON_SHUFFLE_OFF
                }, CommandButton.SLOT_FORWARD_SECONDARY),
            CommandButton.Builder(when (repeat) {
                Player.REPEAT_MODE_ONE -> CommandButton.ICON_REPEAT_ONE
                Player.REPEAT_MODE_ALL -> CommandButton.ICON_REPEAT_ALL
                else -> CommandButton.ICON_REPEAT_OFF
            }).setSessionCommand(SessionCommand(REPEAT_ACTION, Bundle.EMPTY))
                .setDisplayName(when (repeat) {
                    Player.REPEAT_MODE_ONE -> "单曲循环"
                    Player.REPEAT_MODE_ALL -> "列表循环"
                    else -> "关闭循环"
                }).setSlots(CommandButton.SLOT_OVERFLOW).build(),
        )
        return when {
            radio == null -> buttons
            radio.canDislike -> listOf(buttons.first(), button(TRASH_ACTION, "不喜欢",
                CommandButton.ICON_THUMB_DOWN_UNFILLED, CommandButton.SLOT_FORWARD_SECONDARY))
            else -> buttons.take(1)
        }
    }
}
