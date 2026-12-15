// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi

/** Session-facing view only. The underlying timeline still owns ordering and the actual sources. */
@UnstableApi
internal class SessionQueueTimeline(val source: Timeline, val shuffled: Boolean) : Timeline() {
    // Each Coda audio item has one period. Preserve an unfamiliar multi-period source unchanged.
    private val order = if (shuffled && source.periodCount == source.windowCount)
        source.playbackOrder(true).toIntArray() else null
    private val rank = order?.let { indices -> IntArray(indices.size).also { out ->
        indices.forEachIndexed { logical, physical -> out[physical] = logical }
    } }
    private val items = arrayOfNulls<MediaItem>(source.windowCount)
    fun physical(index: Int) = order?.getOrNull(index) ?: index
    fun logical(index: Int) = rank?.getOrNull(index) ?: index

    override fun getWindowCount() = source.windowCount
    override fun getPeriodCount() = source.periodCount
    override fun getUidOfPeriod(periodIndex: Int) = source.getUidOfPeriod(physical(periodIndex))
    override fun getIndexOfPeriod(uid: Any) = logical(source.getIndexOfPeriod(uid))
    override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
        source.getPeriod(physical(periodIndex), period, setIds).also { it.windowIndex = logical(it.windowIndex) }

    override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
        source.getWindow(physical(windowIndex), window, defaultPositionProjectionUs)
        if (order != null) {
            window.firstPeriodIndex = windowIndex
            window.lastPeriodIndex = windowIndex
        }
        window.mediaItem = items[windowIndex] ?: window.mediaItem.sessionItem().also { items[windowIndex] = it }
        return window
    }

    override fun equals(other: Any?) = this === other ||
        other is SessionQueueTimeline && source === other.source && shuffled == other.shuffled
    override fun hashCode() = 31 * System.identityHashCode(source) + shuffled.hashCode()
}

/** The controller sees a stable occurrence ID and local artwork, never the private Track JSON,
 * provider token, account scope, local file URI, resolver data or custom cache key. */
@UnstableApi
internal fun MediaItem.sessionItem(): MediaItem {
    val slot = queueSlotId() ?: return this
    val extras = Bundle().apply {
        putString(QUEUE_SLOT_KEY, slot)
        putString(RESOURCE_KEY, playbackResourceId())
        putBoolean(PREVIEW_KEY, mediaMetadata.extras?.getBoolean(PREVIEW_KEY) == true)
        radioState()?.let { putString(RADIO_MODE_KEY, it.mode.name) }
    }
    val metadata = mediaMetadata.buildUpon().setExtras(extras)
        .setArtworkUri(CarArtwork.uri(mediaMetadata.artworkUri?.toString())).build()
    return MediaItem.Builder().setMediaId("$CAR_QUEUE/$slot").setMediaMetadata(metadata).build()
}

/** Only created inside the service after checking the current slot. Keep Media3 in charge of prepare/play. */
internal data class ExistingQueueSelection(val slot: String, val resume: Boolean)
