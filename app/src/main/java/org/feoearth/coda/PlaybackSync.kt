// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID

/** Shared by the UI and MediaSession. Never hold this lock around a MediaController call. */
internal class PlaybackSync(private val context: Context) {
    private val prefs = context.getSharedPreferences("coda", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val permission = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    val location get() = prefs.getString("sync-directory", null)
    val connected get() = location != null

    private fun storage(key: String): SyncStorage = if (key.startsWith("icloud:"))
        ICloudStorage(context, key.removePrefix("icloud:"))
    else FolderStorage(context, Uri.parse(key))

    fun connect(key: String): String = synchronized(lock) {
        val previous = location
        val cloud = key.startsWith("icloud:")
        if (!cloud) resolver.takePersistableUriPermission(Uri.parse(key), permission)
        try {
            val files = SyncRepository(storage(key), SyncClock(prefs), create = true)
            val edit = prefs.edit().putString("sync-directory", key).putString("sync-folder-label", files.folderName)
            if (key != previous) {
                if (cloud) edit.putString("sync-cloud-scope", UUID.randomUUID().toString())
                for (domain in SyncDomain.entries) edit.remove("withdraw-" + domain.file)
                edit.remove("sync-last").remove("sync-dismissed")
                // A new destination is never trusted with the previous folder's sensitive opt-ins.
                for (domain in SyncDomain.entries.filterNot { it.defaultOn }) edit.remove(domain.switchKey)
            }
            check(edit.commit())
            if (previous != null && key != previous) release(previous)
            files.folderName
        } catch (error: Exception) {
            if (previous != key) release(key)
            throw error
        }
    }

    fun disconnect() = synchronized(lock) {
        val key = location ?: return@synchronized
        check(prefs.edit().remove("sync-directory").remove("sync-folder-label").remove("sync-last").commit())
        release(key)
    }

    private fun release(key: String) {
        if (key.startsWith("icloud:")) ICloudSession.logout(context)
        else runCatching { resolver.releasePersistableUriPermission(Uri.parse(key), permission) }
    }

    fun <T> access(active: () -> Boolean = { true }, block: (SyncRepository) -> T): T = synchronized(lock) {
        val key = location ?: throw IOException("尚未连接同步目录")
        val clock = SyncClock(prefs)
        val files = SyncRepository(storage(key), clock) { active() && key == location }
        try {
            files.checkActive()
            block(files)
        } finally { clock.flush() }
    }

    private fun verify(account: Long) {
        if (!prefs.getBoolean(SyncDomain.Playback.switchKey, true) || account != handoffAccountId())
            throw IOException("接续账号或同步设置已变更")
    }

    fun publish(account: Long, checkpoint: QueueCheckpoint) = access { files ->
        verify(account)
        val arrangement = checkpoint.arrangement
        val slots = arrangement.slots
        val index = arrangement.order.indexOfFirst { slots[it].id == checkpoint.currentId }
        if (index < 0) throw IOException("当前播放进度无效")
        val track = slots[arrangement.order[index]].track
        val previous = files.ownRecord(SyncDomain.Playback)?.let { HandoffCodec.parseOffer(it, files.deviceID, account) }
        val current = HandoffCodec.encodeQueue(arrangement, account)
        val hash = Hashing.sha256Hex(current.toString())
        val old = previous?.queueRevision
        val reuse = old != null && files.hasQueue(old) && (
            prefs.getString("sync-queue-digest", null) == "$old:$hash" ||
                files.queue(files.deviceID, old).toString() == current.toString())
        if (reuse && previous.position == checkpoint.position && previous.index == index &&
            previous.repeat == checkpoint.repeat.wire && previous.track.id == track.id) return@access
        val revision = if (reuse) requireNotNull(old) else UUID.randomUUID().toString().uppercase(Locale.ROOT).also {
            files.writeQueue(it, current, old)
        }
        verify(account)
        val offer = PlaybackOffer(files.deviceID, files.deviceName, revision, account, files.nextRevision().counter,
            track, index, checkpoint.position, checkpoint.repeat.wire)
        files.writeRecord(SyncDomain.Playback, HandoffCodec.encodeOffer(offer))
        prefs.edit().putString("sync-queue-digest", "$revision:$hash").apply()
        CodaLogger.event(LogModule.SYNC, "queue.publish")
    }

    fun load(offer: PlaybackOffer): QueueCheckpoint = access { files ->
        verify(offer.account)
        val remote = files.pointer(offer.deviceID)?.let { HandoffCodec.parseOffer(it, offer.deviceID, offer.account) }
        if (remote == null || remote.queueRevision != offer.queueRevision || remote.counter < offer.counter ||
            remote.index != offer.index || remote.track.id != offer.track.id || remote.accountBinding != offer.accountBinding)
            throw IOException("其他设备已切歌或退出，请刷新接续列表")
        val checkpoint = HandoffCodec.decodeQueue(files.queue(remote.deviceID, remote.queueRevision), remote)
        verify(offer.account)
        checkpoint
    }

    private companion object { val lock = Any() }
}

internal fun SyncRepository.playbackOffers(account: Long?): List<PlaybackOffer> =
    records(SyncDomain.Playback).mapNotNull { json ->
        val id = json.getJSONObject("revision").getString("deviceID")
        if (id.equals(deviceID, true) || account == null) null else HandoffCodec.parseOffer(json, id, account)
    }.sortedWith(compareByDescending<PlaybackOffer> { it.updatedAt }.thenByDescending { it.counter })
