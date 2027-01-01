// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSink
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheDataSink
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.SimpleCache
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.TreeSet

internal class Media3CacheLeaseTracker {
    private val lock = Any()
    private val pins = LinkedHashMap<String, String>() // token -> cacheKey
    private val deferredEvicts = LinkedHashSet<String>()

    fun acquire(key: String): String {
        val token = java.util.UUID.randomUUID().toString()
        synchronized(lock) { pins[token] = key }
        return token
    }

    /** Releases [token] and returns the cache key if it was marked for deferred eviction and has no remaining leases. */
    fun release(token: String): String? = synchronized(lock) {
        val key = pins.remove(token) ?: return null
        if (key !in pins.values && deferredEvicts.remove(key)) key else null
    }

    fun isPinned(key: String): Boolean = synchronized(lock) { key in pins.values }

    /** Marks [key] for deferred eviction if currently pinned; returns true if caller may evict immediately. */
    fun requestEvict(key: String): Boolean = synchronized(lock) {
        if (key in pins.values) {
            deferredEvicts += key
            false
        } else true
    }

    fun activeCount(): Int = synchronized(lock) { pins.size }
}

@OptIn(UnstableApi::class)
internal class StreamingAudioCache private constructor(context: Context) {
    private val directory = File(context.cacheDir, "official-audio")
    private val database = StandaloneDatabaseProvider(context)
    private val index = context.getSharedPreferences("official-audio-index", Context.MODE_PRIVATE)
    private val settings = Library(context).preferences
    private val qishuiAudioCache = QishuiAudioCache.obtain(context.cacheDir)
    internal val leases = Media3CacheLeaseTracker()

    // In-memory index mirroring SharedPreferences for O(1) track -> keys and key -> slots lookups
    private val indexLock = Any()
    private val slotToKeys = HashMap<String, List<String>>()
    private val legacySlotToKey = HashMap<String, String>()
    private val keyToSlots = HashMap<String, MutableSet<String>>()

    init {
        loadIndexIntoMemory()
    }

    // Non-blocking hints only. Observers always re-read the current resource binding and spans.
    val mixUpdates = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val eviction = SizedEvictor(
        directory = directory,
        manualLimit = {
            if (!isEnabled()) 0L
            else if (settings.getBoolean("automatic-audio-cache", true)) null
            else settings.getInt("audio-cache-megabytes", 5000).toLong() * 1_000_000L
        },
        externalAudioBytes = { qishuiAudioCache.bytes() },
        isKeyPinned = leases::isPinned,
        onEvictedKeys = ::removeKeysFromIndex,
        onCommitted = { if (MixMonitor.enabled) mixUpdates.tryEmit(it) },
    )
    private val cache = SimpleCache(directory, eviction, database)
    /** Lets the regression test fail metadata persistence without substituting Media3's cache. */
    @Volatile internal var metadataMutationWriterForTests: ((String, ContentMetadataMutations) -> Unit)? = null

    private fun loadIndexIntoMemory() = synchronized(indexLock) {
        slotToKeys.clear()
        legacySlotToKey.clear()
        keyToSlots.clear()
        for ((slot, value) in index.all) {
            val str = value as? String ?: continue
            if (slot.startsWith(TRACK_SLOT_PREFIX) || slot.startsWith(PROVISIONAL_SLOT_PREFIX)) {
                val arr = runCatching { JSONArray(str) }.getOrNull() ?: continue
                val keys = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val k = arr.optString(i)
                    if (k.startsWith(FILE_PREFIX)) {
                        keys.add(k)
                        keyToSlots.getOrPut(k) { LinkedHashSet() }.add(slot)
                    }
                }
                if (keys.isNotEmpty()) slotToKeys[slot] = keys
            } else if (str.startsWith(FILE_PREFIX)) {
                legacySlotToKey[slot] = str
                keyToSlots.getOrPut(str) { LinkedHashSet() }.add(slot)
            }
        }
    }

    fun isEnabled(): Boolean = settings.getBoolean("enable-audio-cache", true)

    /** O(1) exact byte count maintained in memory by Media3 [SimpleCache]. */
    fun bytes(): Long = cache.cacheSpace.coerceAtLeast(0L)

    fun effectiveBudgetBytes(): Long {
        if (!isEnabled()) return 0L
        val manual = if (settings.getBoolean("automatic-audio-cache", true)) null
        else settings.getInt("audio-cache-megabytes", 5000).toLong() * 1_000_000L
        val external = qishuiAudioCache.bytes()
        return manual ?: run {
            val free = runCatching { android.os.StatFs(directory.path).availableBytes }.getOrDefault(0L)
            automaticBytes(free, bytes() + external)
        }
    }

    fun acquirePin(key: String?): String? {
        if (key == null || !key.startsWith(FILE_PREFIX)) return null
        return leases.acquire(key)
    }

    fun releasePin(token: String) {
        val deferredKey = leases.release(token) ?: return
        runCatching { cache.removeResource(deferredKey) }
        removeKeyFromIndex(deferredKey)
    }

    fun isPinned(key: String): Boolean = leases.isPinned(key)

    fun isCompletelyCached(key: String): Boolean {
        if (!key.startsWith(FILE_PREFIX)) return false
        val metadata = cache.getContentMetadata(key)
        val length = ContentMetadata.getContentLength(metadata)
        return length > 0L && cache.isCached(key, 0L, length)
    }

    // Fragment the existing response, never issue extra ranges just to make an analysis window.
    // A 5 MiB fragment otherwise keeps several minutes of compressed playback invisible.
    private fun writer() = DataSink.Factory {
        object : DataSink {
            private var sink: DataSink? = null
            override fun open(dataSpec: DataSpec) {
                val factory = CacheDataSink.Factory().setCache(cache)
                if (dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION) && MixMonitor.enabled) {
                    val size = if (dataSpec.length > 16L * 1024 * 1024) 1024L else 256L
                    factory.setFragmentSize(size * 1024)
                }
                sink = factory.createDataSink()
                requireNotNull(sink).open(dataSpec)
            }
            override fun write(buffer: ByteArray, offset: Int, length: Int) =
                requireNotNull(sink).write(buffer, offset, length)
            override fun close() {
                val old = sink
                sink = null
                old?.close()
            }
        }
    }

    fun fragmentForMix(spec: DataSpec): DataSpec =
        if (MixMonitor.enabled && settings.getBoolean(MIX_ONLINE, true) &&
            settings.getString(MIX_METHOD, null) != MixMethod.Crossfade.name && spec.key?.startsWith(FILE_PREFIX) == true)
            spec.buildUpon().setFlags(spec.flags or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build()
        else spec

    fun createPrefetchDataSource(upstream: DataSource.Factory): CacheDataSource =
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(writer())
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .createDataSourceForDownloading()

    fun factory(upstream: DataSource.Factory, joinWriter: Boolean = false): DataSource.Factory {
        val cached = PlaybackReadAccounting.cached(
            CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream)
                .setCacheWriteDataSinkFactory(writer())
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR or
                    (if (joinWriter) CacheDataSource.FLAG_BLOCK_ON_CACHE else 0)),
        )
        // A picker reservation promises local bytes. If those disappear, fail the switch
        // without ever opening a network connection (including after the cache is disabled).
        val local = PlaybackReadAccounting.cached(CacheDataSource.Factory().setCache(cache)
            .setCacheWriteDataSinkFactory(null))
        return DataSource.Factory {
            SelectedDataSource { spec ->
                when {
                    spec.uri.scheme == PICKER_CACHE_SCHEME -> local to spec
                    isEnabled() && spec.key?.startsWith(FILE_PREFIX) == true -> cached to fragmentForMix(spec)
                    else -> upstream to spec
                }
            }
        }
    }

    /** Browse certified entries across requested tiers without altering the selection or evicting siblings. */
    fun pickerEntries(
        scope: String, track: Track, provider: MusicProvider, account: PlaybackAccount,
        source: String? = null, revision: String? = null, matchedId: String = track.id,
    ) = completeEntriesForTrack(scope, matchedId, "$PICKER_CACHE_SCHEME://audio").filter { (key, audio) ->
            val metadata = cache.getContentMetadata(key)
            audio.sourceId == source && audio.matchedTrackId == matchedId &&
                (source == null || audio.sourceRevision == revision &&
                    audio.sourcePlatform == CustomSourceScript.platform(provider)) &&
                MusicProvider.decode(metadata.get("coda.source-platform", "")) == provider &&
                metadata.get("coda.account-revision", "") == account.cacheFingerprint() &&
                metadata.get("coda.target-duration-ms", 0L) == track.duration && audio.provesCompleteAudio(track)
        }

    fun readComplete(
        request: DataSpec,
        scope: String,
        id: String,
        quality: AudioQuality,
        highest: Boolean,
        offline: Boolean = false,
        provider: MusicProvider? = null,
        expectedIdentity: PlaybackCacheIdentity? = null,
        preferSpatialAudio: Boolean = false,
        isUsable: (OfficialAudio) -> Boolean = { true },
    ): Pair<String, OfficialAudio>? {
        val candidates = completeEntriesForTrack(scope, id, request.uri.toString(), expectedIdentity)
        if (candidates.isEmpty()) return null
        return selectCachedEntry(
            entries = candidates,
            requested = quality,
            highest = highest,
            offline = offline,
            provider = provider,
            preferSpatialAudio = preferSpatialAudio,
            isUsable = isUsable,
        )
    }

    fun findReusableForDownload(
        scope: String,
        id: String,
        authorized: DownloadResource,
        provider: MusicProvider,
        expectedIdentity: PlaybackCacheIdentity,
    ): Pair<String, OfficialAudio>? {
        val candidates = completeEntriesForTrack(scope, id, "https://cache.local/$id", expectedIdentity)
        if (candidates.isEmpty()) return null
        return candidates
            .filter { (_, cached) -> PlatformDownloadAuthorization.canReuseCachedAudio(provider, authorized, cached) }
            .maxByOrNull { (_, cached) -> cached.bitrate ?: 0 }
    }

    internal fun prefixBytes(key: String): Long =
        if (!key.startsWith(FILE_PREFIX)) 0L else cache.getCachedLength(key, 0, Long.MAX_VALUE).coerceAtLeast(0)

    // A provisional entry is private to the exact live playback request. This never adds
    // entries to the certified index, changes length metadata or makes a partial exportable.
    internal fun analysisBytes(key: String, live: ResolvedPlayback? = null): MixBytes? {
        val bound = live?.cacheKey == key && live.audio.preview.not()
        val complete = isCompletelyCached(key)
        if (!bound && (isProvisional(key) || !complete)) return null
        val length = if (complete) ContentMetadata.getContentLength(cache.getContentMetadata(key)) else prefixBytes(key)
        if (length <= 0L) return null
        val spans = cache.getCachedSpans(key).takeWhile { it.position < length }
        return MixBytes(length, spans.map { it.position to (it.file ?: return null) })
    }

    fun exportToFile(key: String, destination: File): Boolean = exportToFileWithSha256(key, destination) != null

    fun exportToFileWithSha256(key: String, destination: File): String? {
        // An unconfirmed entry is never a download source, whatever the caller believes about it.
        if (!key.startsWith(FILE_PREFIX) || isProvisional(key)) return null
        val pin = acquirePin(key) ?: return null
        val reader = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(null)
            .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE)
            .createDataSource()
        return try {
            val metadata = cache.getContentMetadata(key)
            val length = ContentMetadata.getContentLength(metadata)
            if (length <= 0L || !cache.isCached(key, 0L, length)) return null
            destination.parentFile?.mkdirs()
            val opened = reader.open(DataSpec.Builder().setUri(Uri.parse("cache://export")).setKey(key).build())
            val expected = if (opened > 0L) opened else length
            val shaDigest = java.security.MessageDigest.getInstance("SHA-256")
            var total = 0L
            destination.outputStream().buffered(64 * 1024).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = reader.read(buf, 0, buf.size)
                    if (read < 0) break
                    shaDigest.update(buf, 0, read)
                    out.write(buf, 0, read)
                    total += read
                }
            }
            if (total == expected && total > 0L) Hex.lower(shaDigest.digest())
            else {
                destination.delete()
                null
            }
        } catch (_: Exception) {
            destination.delete()
            null
        } finally {
            runCatching { reader.close() }
            releasePin(pin)
        }
    }

    fun remember(request: DataSpec, scope: String, id: String, audio: OfficialAudio, identity: PlaybackCacheIdentity): DataSpec {
        val resolved = request.withUri(Uri.parse(audio.url.toASCIIString()))
        if (!isEnabled()) return resolved
        if (audio.preview || audio.quality == null || identity.preview ||
            identity.verifiedQuality != audio.quality || identity.matchedTrackId != id) return resolved
        // Bytes may only be keyed by something that names the content. Without such evidence the
        // buffer is isolated to the exact request that produced it, so two requests can never mix
        // their bytes even when the song, revision, token and tier are identical.
        val buffer = streamingBufferIdentity(audio, identity)
        if (identity.bufferIdentity != null && identity.bufferIdentity != buffer.value) return resolved
        val cacheIdentity = identity.copy(bufferIdentity = buffer.value)
        if (!audio.verified) {
            // An uninspected resource may still be buffered ahead of playback, but never into the
            // certified index: it stays invisible to offline reads, downloads and source
            // optimisation until playback confirms the media and [certify] upgrades it in place.
            if (!audio.trustedForPlayback) return resolved
            val key = FILE_PREFIX + PROVISIONAL_TAG +
                digest("$scope|$id|${cacheIdentity.cacheKeyMaterial()}|${buffer.value}|${audio.bytes ?: 0}")
            if (!writeEntryMetadata(key, audio, cacheIdentity, provisional = true, isolated = buffer.isolated)) return resolved
            recordKeyInIndex(scope, id, key, provisional = true)
            return resolved.buildUpon().setKey(key).build()
        }
        if (!identity.integrityVerified ||
            (identity.targetDurationMs > 0L && (identity.durationEvidence != AudioHeader.DurationEvidence.Actual ||
                identity.durationMs == null || !PlaybackDuration.matches(identity.targetDurationMs, identity.durationMs)))) return resolved
        val key = FILE_PREFIX + digest("$scope|$id|${cacheIdentity.cacheKeyMaterial()}|${buffer.value}|${audio.bytes ?: 0}")
        if (!writeEntryMetadata(key, audio, cacheIdentity, provisional = false, isolated = buffer.isolated)) return resolved
        recordKeyInIndex(scope, id, key)
        PlaybackAudioFacts.set(scope, id, audio)
        return resolved.buildUpon().setKey(key).build()
    }

    /**
     * Upgrades a provisional entry in place once the media behind it has been confirmed.
     *
     * The key is unchanged so every byte already buffered stays reusable; the entry only becomes
     * visible to certified reads after the confirmed identity has been written. Returns false and
     * changes nothing when the evidence is insufficient, so an unconfirmed resource can never be
     * promoted by a caller that merely saw the player become ready.
     *
     * Everything the entry was buffered under is checked again against the confirmed resource: the
     * account, the authorisation and source that granted it, the resource version, and the identity
     * of the bytes. An entry whose bytes were isolated to one request is only ever certified for
     * that very request, so bytes fetched through one address can never be promoted on behalf of
     * another.
     */
    fun certify(
        key: String,
        scope: String,
        id: String,
        audio: OfficialAudio,
        identity: PlaybackCacheIdentity,
        isStillAuthorized: () -> Boolean = { true },
    ): Boolean {
        if (!key.startsWith(FILE_PREFIX + PROVISIONAL_TAG)) return false
        if (!audio.verified || audio.preview || audio.quality == null || !identity.integrityVerified || identity.preview ||
            identity.verifiedQuality != audio.quality || identity.matchedTrackId != id) return false
        if (identity.targetDurationMs > 0L && (identity.durationEvidence != AudioHeader.DurationEvidence.Actual ||
                identity.durationMs == null || !PlaybackDuration.matches(identity.targetDurationMs, identity.durationMs))) return false
        val metadata = cache.getContentMetadata(key)
        if (metadata.get("coda.identity-version", 0L) != 2L ||
            metadata.get("coda.provisional", 0L) != 1L ||
            metadata.get("coda.preview", 1L) != 0L ||
            metadata.get("coda.matched-track-id", "") != id ||
            metadata.get("coda.tier", "") != audio.quality.wire ||
            metadata.get("coda.requested-tier", "") != identity.requestedQuality.wire ||
            metadata.get("coda.requested-highest", 0L) != (if (identity.requestedHighest) 1L else 0L) ||
            metadata.get("coda.target-duration-ms", 0L) != identity.targetDurationMs) return false
        // The account, the source that authorised this resource and the version it was resolved
        // from all have to be the ones the bytes were buffered under.
        if (metadata.get("coda.account-revision", "") != identity.accountRevision.orEmpty() ||
            metadata.get("coda.source-id", "") != identity.sourceId.orEmpty() ||
            metadata.get("coda.source-platform", "") != identity.platform?.name.orEmpty() ||
            metadata.get("coda.source-platform-code", "") != audio.sourcePlatform.orEmpty() ||
            metadata.get("coda.source-revision", "") != identity.sourceRevision.orEmpty() ||
            metadata.get("coda.requested-token", "") != identity.requestedToken.orEmpty()) return false
        // The bytes under this key were buffered for one content identity, so the confirmed media
        // has to name that same content; anything else stays provisional and is pruned on its own.
        val buffered = metadata.get("coda.buffer-identity", "").orEmpty().takeIf(String::isNotBlank) ?: return false
        val buffer = streamingBufferIdentity(audio, identity)
        if (buffer.value != buffered || (metadata.get("coda.buffer-isolated", 0L) == 1L) != buffer.isolated) return false
        val cacheIdentity = identity.copy(bufferIdentity = buffer.value)
        if (!runCatching(isStillAuthorized).getOrDefault(false)) return false
        val metadataWritten = writeEntryMetadata(key, audio, cacheIdentity, provisional = false, isolated = buffer.isolated)
        if (!metadataWritten) return false
        if (!runCatching(isStillAuthorized).getOrDefault(false)) {
            // A revoked or superseded result must never remain discoverable as certified. Restore
            // the provisional state; if that write also fails, remove the index and defer deletion.
            if (!writeEntryMetadata(key, audio, cacheIdentity, provisional = true, isolated = buffer.isolated)) {
                if (leases.requestEvict(key)) runCatching { cache.removeResource(key) }
                removeKeyFromIndex(key)
            }
            return false
        }
        // Move the key in one preference edit, so certification does not enqueue two disk writes.
        moveKeyToCertifiedIndex(key, scope, id)
        PlaybackAudioFacts.set(scope, id, audio)
        return true
    }

    /**
     * Whether [key] names an entry that was buffered before its media was confirmed.
     *
     * The key keeps its provisional prefix after [certify] so the buffered bytes stay reusable, so
     * the entry's own metadata decides: an upgraded entry is a certified resource again and must be
     * exportable, downloadable and immune to a later trust downgrade.
     */
    fun isProvisional(key: String?): Boolean = key != null && key.startsWith(FILE_PREFIX + PROVISIONAL_TAG) &&
        cache.getContentMetadata(key).get("coda.provisional", 0L) == 1L

    /**
     * Drops exactly the unconfirmed entries of one source identity, e.g. once that source may no
     * longer skip up-front verification for [declared]. Confirmed entries and other sources are
     * left untouched, so losing trust never costs already verified bytes.
     */
    fun discardProvisional(sourceId: String?, sourcePlatform: String?, revision: String?, declared: AudioQuality?): Int {
        val removed = mutableListOf<String>()
        for (key in cache.keys.toList()) {
            if (!isProvisional(key)) continue
            val metadata = cache.getContentMetadata(key)
            val entrySourceId = metadata.get("coda.source-id", "").orEmpty().takeIf(String::isNotBlank)
            val entryPlatform = metadata.get("coda.source-platform", "").orEmpty().takeIf(String::isNotBlank)
            val entryRevision = metadata.get("coda.source-revision", "").orEmpty().takeIf(String::isNotBlank)
            if (entrySourceId != sourceId?.takeIf(String::isNotBlank) ||
                entryPlatform != sourcePlatform?.takeIf(String::isNotBlank) ||
                entryRevision != revision?.takeIf(String::isNotBlank) ||
                AudioQuality.parse(metadata.get("coda.tier", "")) != declared) continue
            if (!leases.requestEvict(key)) continue
            cache.removeResource(key)
            removed += key
        }
        if (removed.isNotEmpty()) removeKeysFromIndex(removed)
        return removed.size
    }

    /** Drops unconfirmed entries that were never confirmed in time; their bytes are re-fetchable. */
    fun pruneProvisional(now: Long = System.currentTimeMillis()): Int {
        val removed = mutableListOf<String>()
        for (key in cache.keys.toList()) {
            if (!isProvisional(key)) continue
            val bufferedAt = cache.getContentMetadata(key).get("coda.provisional-at", 0L)
            if (bufferedAt <= 0L || now - bufferedAt <= PROVISIONAL_TTL_MS) continue
            if (!leases.requestEvict(key)) continue
            cache.removeResource(key)
            removed += key
        }
        if (removed.isNotEmpty()) removeKeysFromIndex(removed)
        return removed.size
    }

    private fun writeEntryMetadata(
        key: String, audio: OfficialAudio, cacheIdentity: PlaybackCacheIdentity, provisional: Boolean,
        isolated: Boolean,
    ): Boolean {
        return try {
            val mutations = AudioSpecificationCacheCodec.write(
                audio.specification,
                ContentMetadataMutations()
                    .set("coda.identity-version", 2L)
                    .set("coda.provisional", if (provisional) 1L else 0L)
                    .set("coda.provisional-at", if (provisional) System.currentTimeMillis() else 0L)
                    .set("coda.tier", requireNotNull(audio.quality).wire)
                    .set("coda.requested-tier", cacheIdentity.requestedQuality.wire)
                    .set("coda.requested-highest", if (cacheIdentity.requestedHighest) 1L else 0L)
                    .set("coda.requested-token", cacheIdentity.requestedToken.orEmpty())
                    .set("coda.verified-tier", if (provisional) "" else cacheIdentity.verifiedQuality?.wire.orEmpty())
                    .set("coda.bitrate", audio.bitrate?.toLong() ?: 0L)
                    .set("coda.file-id", audio.fileId?.trim().orEmpty())
                    .set("coda.variant", audio.tierCode.orEmpty())
                    .set("coda.duration-ms", if (provisional) 0L else cacheIdentity.durationMs ?: 0L)
                    .set("coda.target-duration-ms", cacheIdentity.targetDurationMs)
                    .set("coda.duration-evidence", if (provisional) AudioHeader.DurationEvidence.Unknown.name
                        else cacheIdentity.durationEvidence.name)
                    .set("coda.integrity-verified", if (provisional) 0L else if (cacheIdentity.integrityVerified) 1L else 0L)
                    .set("coda.preview", if (cacheIdentity.preview) 1L else 0L)
                    .set("coda.source-id", cacheIdentity.sourceId.orEmpty())
                    .set("coda.source-platform", cacheIdentity.platform?.name.orEmpty())
                    .set("coda.source-platform-code", audio.sourcePlatform.orEmpty())
                    .set("coda.matched-track-id", cacheIdentity.matchedTrackId)
                    .set("coda.source-revision", cacheIdentity.sourceRevision.orEmpty())
                    .set("coda.account-revision", cacheIdentity.accountRevision.orEmpty())
                    .set("coda.resource-identity", cacheIdentity.resourceIdentity.orEmpty())
                    .set("coda.buffer-identity", cacheIdentity.bufferIdentity.orEmpty())
                    .set("coda.buffer-isolated", if (isolated) 1L else 0L)
                    .set("coda.content-identity", audio.contentIdentity.orEmpty())
                    .set("coda.bitrate-estimated", if (audio.estimatedBitrate) 1L else 0L)
                    .set("coda.identity-digest", digest(cacheIdentity.cacheKeyMaterial())),
            )
            val testWriter = metadataMutationWriterForTests
            if (testWriter == null) cache.applyContentMetadataMutations(key, mutations)
            else testWriter(key, mutations)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun trimToCurrentLimit() {
        eviction.enforceNow(cache)
        pruneProvisional()
        pruneStaleIndex()
    }

    fun pruneStaleIndex() {
        val existingKeys = cache.keys
        synchronized(indexLock) {
            val editor = index.edit()
            var mutated = false
            val slotSnap = slotToKeys.entries.toList()
            for ((slot, keys) in slotSnap) {
                val live = keys.filter { it in existingKeys }.distinct()
                if (live.isEmpty()) {
                    slotToKeys.remove(slot)
                    keys.forEach { k -> keyToSlots[k]?.remove(slot); if (keyToSlots[k]?.isEmpty() == true) keyToSlots.remove(k) }
                    editor.remove(slot)
                    mutated = true
                } else if (live.size != keys.size) {
                    slotToKeys[slot] = live
                    (keys - live.toSet()).forEach { k -> keyToSlots[k]?.remove(slot); if (keyToSlots[k]?.isEmpty() == true) keyToSlots.remove(k) }
                    editor.putString(slot, JSONArray(live).toString())
                    mutated = true
                }
            }
            val legacySnap = legacySlotToKey.entries.toList()
            for ((slot, key) in legacySnap) {
                if (key !in existingKeys) {
                    legacySlotToKey.remove(slot)
                    keyToSlots[key]?.remove(slot)
                    if (keyToSlots[key]?.isEmpty() == true) keyToSlots.remove(key)
                    editor.remove(slot)
                    mutated = true
                }
            }
            if (mutated) editor.apply()
        }
    }

    fun discard(key: String) {
        if (!key.startsWith(FILE_PREFIX)) return
        if (leases.requestEvict(key)) {
            cache.removeResource(key)
            removeKeyFromIndex(key)
        }
    }

    fun clear() {
        val removed = mutableListOf<String>()
        for (key in cache.keys.toList()) {
            if (leases.requestEvict(key)) {
                cache.removeResource(key)
                removed += key
            }
        }
        if (removed.isNotEmpty()) removeKeysFromIndex(removed)
        pruneStaleIndex()
    }

    private fun completeEntriesForTrack(
        scope: String, id: String, fallbackUri: String, expectedIdentity: PlaybackCacheIdentity? = null,
    ): List<Pair<String, OfficialAudio>> {
        val slot = trackSlot(scope, id)
        val keys: Set<String> = synchronized(indexLock) {
            val primary = slotToKeys[slot]
            if (legacySlotToKey.isEmpty()) {
                primary?.toSet() ?: emptySet()
            } else {
                val out = LinkedHashSet<String>()
                if (primary != null) out.addAll(primary)
                for (q in AudioQuality.entries) {
                    legacySlotToKey[legacySelection(scope, id, q, false)]?.let(out::add)
                    legacySlotToKey[legacySelection(scope, id, q, true)]?.let(out::add)
                }
                out
            }
        }
        if (keys.isEmpty()) return emptyList()
        val stale = mutableListOf<String>()
        val results = ArrayList<Pair<String, OfficialAudio>>(keys.size)
        for (key in keys) {
            val audio = readVerifiedKey(key, fallbackUri, expectedIdentity)
            if (audio != null) results += key to audio
            // A partial CacheWriter entry is resumable, not stale. Keep its index until final
            // metadata and bytes arrive; only missing or complete-but-invalid entries are stale.
            else if (!hasCacheEntry(key) || isCompletelyCached(key) &&
                (expectedIdentity == null || readVerifiedKey(key, fallbackUri) == null)) stale += key
        }
        if (stale.isNotEmpty()) removeKeysFromIndex(stale)
        return results
    }

    private fun hasCacheEntry(key: String): Boolean {
        if (cache.getCachedSpans(key).isNotEmpty()) return true
        val metadata = cache.getContentMetadata(key)
        return metadata.get("coda.identity-version", 0L) != 0L || ContentMetadata.getContentLength(metadata) > 0L
    }

    private fun readVerifiedKey(key: String, fallbackUri: String, expectedIdentity: PlaybackCacheIdentity? = null): OfficialAudio? {
        val metadata = cache.getContentMetadata(key)
        val length = ContentMetadata.getContentLength(metadata)
        if (length <= 0L || !cache.isCached(key, 0L, length) || metadata.get("coda.identity-version", 0L) != 2L ||
            metadata.get("coda.integrity-verified", 0L) != 1L || metadata.get("coda.preview", 1L) != 0L) return null
        val tier = AudioQuality.parse(metadata.get("coda.tier", "")) ?: return null
        val durationMs = metadata.get("coda.duration-ms", 0L).takeIf { it > 0L }
        val durationEvidence = AudioHeader.DurationEvidence.entries.firstOrNull {
            it.name == metadata.get("coda.duration-evidence", "")
        } ?: AudioHeader.DurationEvidence.Unknown
        val matchedTrackId = metadata.get("coda.matched-track-id", "").orEmpty().takeIf(String::isNotBlank) ?: return null
        val verifiedTier = AudioQuality.parse(metadata.get("coda.verified-tier", "")) ?: return null
        val identity = PlaybackCacheIdentity(
            sourceId = metadata.get("coda.source-id", "").orEmpty().takeIf(String::isNotBlank),
            platform = MusicProvider.decode(metadata.get("coda.source-platform", "")),
            matchedTrackId = matchedTrackId,
            sourceRevision = metadata.get("coda.source-revision", "").orEmpty().takeIf(String::isNotBlank),
            accountRevision = metadata.get("coda.account-revision", "").orEmpty().takeIf(String::isNotBlank),
            requestedQuality = AudioQuality.parse(metadata.get("coda.requested-tier", "")) ?: return null,
            requestedHighest = metadata.get("coda.requested-highest", 0L) == 1L,
            requestedToken = metadata.get("coda.requested-token", "")?.takeIf { it.isNotBlank() },
            resourceIdentity = metadata.get("coda.resource-identity", "")?.takeIf { it.isNotBlank() },
            bufferIdentity = metadata.get("coda.buffer-identity", "")?.takeIf { it.isNotBlank() },
            verifiedQuality = verifiedTier,
            durationMs = durationMs,
            targetDurationMs = metadata.get("coda.target-duration-ms", 0L),
            durationEvidence = durationEvidence,
            integrityVerified = true,
            preview = false,
        )
        if (metadata.get("coda.identity-digest", "") != digest(identity.cacheKeyMaterial()) ||
            expectedIdentity?.let { !identity.matches(it) } == true || verifiedTier != tier) return null
        val spec = AudioSpecificationCacheCodec.read(metadata)
        if (tier.isSpecial && spec == null) return null
        return OfficialAudio(
            url = URI(fallbackUri),
            quality = tier,
            bytes = length,
            bitrate = metadata.get("coda.bitrate", 0L).toInt().takeIf { it > 0 },
            fileId = metadata.get("coda.file-id", "").orEmpty().takeIf(String::isNotBlank),
            tierCode = metadata.get("coda.variant", "").orEmpty().takeIf(String::isNotBlank),
            estimatedBitrate = metadata.get("coda.bitrate-estimated", 0L) == 1L,
            specification = spec,
            durationMs = durationMs,
            durationEvidence = durationEvidence,
            sourceId = identity.sourceId,
            sourcePlatform = metadata.get("coda.source-platform-code", "").orEmpty().takeIf(String::isNotBlank),
            matchedTrackId = identity.matchedTrackId,
            sourceRevision = identity.sourceRevision,
            requestedQuality = identity.requestedQuality,
            requestedToken = identity.requestedToken,
            resourceIdentity = identity.resourceIdentity,
            contentIdentity = metadata.get("coda.content-identity", "").orEmpty().takeIf(String::isNotBlank),
            // Only entries whose integrity was certified ever reach this cache.
            verification = AudioVerification.Verified,
        )
    }

    private fun recordKeyInIndex(scope: String, id: String, key: String, provisional: Boolean = false) = synchronized(indexLock) {
        val slot = if (provisional) provisionalSlot(scope, id) else trackSlot(scope, id)
        val existing = slotToKeys[slot].orEmpty()
        if (existing.lastOrNull() == key) return@synchronized
        val updated = (existing.filterNot { it == key } + key).takeLast(8)
        slotToKeys[slot] = updated
        for (evicted in existing) {
            if (evicted !in updated) {
                keyToSlots[evicted]?.remove(slot)
                if (keyToSlots[evicted]?.isEmpty() == true) keyToSlots.remove(evicted)
            }
        }
        keyToSlots.getOrPut(key) { LinkedHashSet() }.add(slot)
        index.edit().putString(slot, JSONArray(updated).toString()).apply()
    }

    private fun moveKeyToCertifiedIndex(key: String, scope: String, id: String) = synchronized(indexLock) {
        val target = trackSlot(scope, id)
        val previousSlots = keyToSlots[key]?.toList().orEmpty()
        val editor = index.edit()
        var changed = false
        for (slot in previousSlots) {
            if (slot == target) continue
            val existing = slotToKeys[slot]
            if (existing != null) {
                val remaining = existing.filterNot { it == key }
                if (remaining.size != existing.size) {
                    if (remaining.isEmpty()) {
                        slotToKeys.remove(slot)
                        editor.remove(slot)
                    } else {
                        slotToKeys[slot] = remaining
                        editor.putString(slot, JSONArray(remaining).toString())
                    }
                    changed = true
                }
            } else if (legacySlotToKey[slot] == key) {
                legacySlotToKey.remove(slot)
                editor.remove(slot)
                changed = true
            }
            keyToSlots[key]?.remove(slot)
        }

        val existing = slotToKeys[target].orEmpty()
        val updated = (existing.filterNot { it == key } + key).takeLast(8)
        if (updated != existing) {
            slotToKeys[target] = updated
            editor.putString(target, JSONArray(updated).toString())
            changed = true
        }
        for (evicted in existing) {
            if (evicted !in updated) {
                keyToSlots[evicted]?.remove(target)
                if (keyToSlots[evicted]?.isEmpty() == true) keyToSlots.remove(evicted)
            }
        }
        keyToSlots.getOrPut(key) { LinkedHashSet() }.add(target)
        if (changed) editor.apply()
    }

    private fun removeKeyFromIndex(key: String) = removeKeysFromIndex(listOf(key))

    private fun removeKeysFromIndex(keys: Collection<String>) {
        if (keys.isEmpty()) return
        synchronized(indexLock) {
            val editor = index.edit()
            var changed = false
            val affectedSlots = LinkedHashSet<String>()
            val removedKeys = HashSet<String>(keys.size)
            for (key in keys) {
                val slots = keyToSlots.remove(key) ?: continue
                removedKeys.add(key)
                affectedSlots.addAll(slots)
            }
            if (removedKeys.isEmpty()) return
            for (slot in affectedSlots) {
                if (slot.startsWith(TRACK_SLOT_PREFIX) || slot.startsWith(PROVISIONAL_SLOT_PREFIX)) {
                    val existing = slotToKeys[slot] ?: continue
                    val remaining = existing.filterNot { it in removedKeys }
                    if (remaining.size != existing.size) {
                        if (remaining.isEmpty()) {
                            slotToKeys.remove(slot)
                            editor.remove(slot)
                        } else {
                            slotToKeys[slot] = remaining
                            editor.putString(slot, JSONArray(remaining).toString())
                        }
                        changed = true
                    }
                } else if (legacySlotToKey[slot] in removedKeys) {
                    legacySlotToKey.remove(slot)
                    editor.remove(slot)
                    changed = true
                }
            }
            if (changed) editor.apply()
        }
    }

    private fun trackSlot(scope: String, id: String) = TRACK_SLOT_PREFIX + digest("$scope|$id")

    private fun provisionalSlot(scope: String, id: String) = PROVISIONAL_SLOT_PREFIX + digest("$scope|$id")

    private fun legacySelection(scope: String, id: String, quality: AudioQuality, highest: Boolean) =
        digest("$scope|$id|${quality.wire}|$highest")

    companion object {
        private const val FILE_PREFIX = "coda-official|"
        private const val PROVISIONAL_TAG = "provisional|"
        private const val TRACK_SLOT_PREFIX = "track-v2|"
        private const val PROVISIONAL_SLOT_PREFIX = "provisional-v1|"

        /** An unconfirmed entry that was never played is stale after this long. */
        private const val PROVISIONAL_TTL_MS = 30 * 60_000L
        private var instance: StreamingAudioCache? = null

        @Synchronized
        fun obtain(context: Context): StreamingAudioCache = instance ?: StreamingAudioCache(context.applicationContext).also { instance = it }

        /** Clear the process singleton between Robolectric tests that may reuse the same sandbox. */
        @Synchronized
        internal fun resetForTests() {
            val previous = instance ?: return
            instance = null
            try {
                previous.cache.release()
            } finally {
                previous.database.close()
            }
        }

        internal fun automaticBytes(free: Long, used: Long): Long {
            val recoverable = free.coerceAtLeast(0) + used.coerceAtLeast(0)
            return (recoverable / 10).coerceIn(2_000_000_000, 30_000_000_000)
                .coerceAtMost((recoverable - 1_000_000_000).coerceAtLeast(0)) / 1_000_000 * 1_000_000
        }

        internal fun selectCachedEntry(
            entries: List<Pair<String, OfficialAudio>>,
            requested: AudioQuality,
            highest: Boolean,
            offline: Boolean,
            provider: MusicProvider?,
            preferSpatialAudio: Boolean = false,
            isUsable: (OfficialAudio) -> Boolean = { true },
        ): Pair<String, OfficialAudio>? {
            val compatible = entries.filter { (_, audio) -> isUsable(audio) }
            if (compatible.isEmpty()) return null
            if (offline) return compatible.sortedWith(
                compareByDescending<Pair<String, OfficialAudio>> { audioRank(it.second.quality) }
                    .thenByDescending { it.second.bitrate ?: 0 }
            ).first()
            val order = AudioQualityPolicy.order(provider, requested, highest, preferSpatialAudio)
            val usable = compatible.filter { (_, audio) -> audio.quality in order }
            if (usable.isEmpty()) return null
            val sorted = usable.sortedWith(
                compareBy<Pair<String, OfficialAudio>> { order.indexOf(it.second.quality) }
                    .thenByDescending { it.second.bitrate ?: 0 }
            )
            val targetTop = order.firstOrNull() ?: return null
            return if (highest) {
                sorted.firstOrNull { it.second.quality == targetTop }
            } else {
                sorted.firstOrNull { entry -> requested.fulfilledBy(entry.second.quality) }
            }
        }

        private fun digest(value: String): String = Hashing.sha256Hex(value)
    }

    private class SizedEvictor(
        private val directory: File,
        private val manualLimit: () -> Long?,
        private val externalAudioBytes: () -> Long,
        private val isKeyPinned: (String) -> Boolean,
        private val onEvictedKeys: (Collection<String>) -> Unit,
        private val onCommitted: (String) -> Unit,
    ) : CacheEvictor {
        private val lock = Any()
        private val leastRecent = TreeSet(compareBy<CacheSpan> { it.lastTouchTimestamp }.thenBy { it.key }.thenBy { it.position })
        private var automaticLimit = 0L
        private var nextCheck = 0L
        override fun requiresCacheSpanTouches() = true
        override fun onCacheInitialized() = Unit
        override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) =
            trim(cache, length.coerceAtLeast(0))
        override fun onSpanAdded(cache: Cache, span: CacheSpan) {
            synchronized(lock) { leastRecent.add(span) }
            trim(cache, 0)
            onCommitted(span.key)
        }
        override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
            synchronized(lock) { leastRecent.remove(span) }
        }
        override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
            synchronized(lock) {
                leastRecent.remove(oldSpan)
                leastRecent.add(newSpan)
            }
        }

        fun enforceNow(cache: Cache) {
            synchronized(cache) {
                synchronized(lock) { nextCheck = 0L }
                trim(cache, 0L)
            }
        }

        private fun trim(cache: Cache, pending: Long) {
            val external = externalAudioBytes().coerceAtLeast(0L)
            val totalBudget = manualLimit() ?: run {
                val now = android.os.SystemClock.elapsedRealtime()
                synchronized(lock) {
                    if (now >= nextCheck) {
                        val free = runCatching { android.os.StatFs(directory.path).availableBytes }.getOrDefault(0)
                        automaticLimit = automaticBytes(free, cache.cacheSpace + external)
                        nextCheck = now + 600_000
                    }
                    automaticLimit
                }
            }
            val target = (totalBudget - external).coerceAtLeast(0L)
            val evictedKeys = mutableSetOf<String>()
            while (cache.cacheSpace + pending > target) {
                val victim = synchronized(lock) { leastRecent.firstOrNull { !isKeyPinned(it.key) } } ?: break
                evictedKeys += victim.key
                cache.removeSpan(victim)
            }
            val fullyEvicted = evictedKeys.filter { cache.getCachedSpans(it).isEmpty() }
            if (fullyEvicted.isNotEmpty()) onEvictedKeys(fullyEvicted)
        }
    }
}

@androidx.media3.common.util.UnstableApi
internal object AudioSpecificationCacheCodec {
    fun write(
        specification: AudioSpecification?,
        mutations: ContentMetadataMutations,
    ): ContentMetadataMutations = mutations
        .set("coda.mime", specification?.mime.orEmpty())
        .set("coda.sample-rate", specification?.sampleRate?.toLong() ?: 0L)
        .set("coda.bits-per-sample", specification?.bitsPerSample?.toLong() ?: 0L)
        .set("coda.channels", specification?.channels?.toLong() ?: 0L)
        .set("coda.codecs", specification?.codecs.orEmpty())

    fun read(metadata: ContentMetadata): AudioSpecification? = metadata
        .get("coda.mime", "")
        .orEmpty()
        .takeIf(String::isNotBlank)
        ?.let { mime ->
            AudioSpecification(
                mime = mime,
                sampleRate = metadata.get("coda.sample-rate", 0L).toInt(),
                bitsPerSample = metadata.get("coda.bits-per-sample", 0L).toInt(),
                channels = metadata.get("coda.channels", 0L).toInt(),
                codecs = metadata.get("coda.codecs", "").orEmpty().takeIf(String::isNotBlank),
            )
        }
}

internal const val PICKER_CACHE_SCHEME = "coda-cache"

internal object PlaybackAudioFacts {
    private val latest = LinkedHashMap<Pair<String, String>, OfficialAudio>(32, .75f, true)

    @Synchronized
    fun set(scope: String, id: String, audio: OfficialAudio) {
        latest[scope to id] = audio
        while (latest.size > 64) latest.remove(latest.keys.first())
    }

    @Synchronized
    fun get(scope: String, id: String): OfficialAudio? = latest[scope to id]
}

/** Where the bytes one read produced really came from. */
internal enum class PlaybackReadPath { Network, Cache, Local }

/**
 * Counts what playback really read, by where the bytes came from.
 *
 * A load event reports how much a load task read, not where those bytes came from, so a cache hit
 * would be reported as a network transfer. The accounting therefore sits on the data sources: every
 * byte the innermost source hands out is a network transfer or a local read by its address, and
 * whatever a cache read produced without reaching that source came from the cache.
 */
@OptIn(UnstableApi::class)
internal object PlaybackReadAccounting {
    private val localSchemes = setOf("file", "content", "android.resource", "asset")

    // A cached read can synchronously reach the upstream source. Share only the counter of
    // that read, without boxing each byte count or retaining a running total on loader threads.
    private class ReadCounter { var bytes = 0L }
    private val currentRead = ThreadLocal<ReadCounter>()

    private fun elapsedSince(startedAt: Long): Long =
        (android.os.SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)

    /** Counts every byte [factory] produces, as a network transfer or as a local read. */
    fun counted(factory: DataSource.Factory): DataSource.Factory = object : DataSource.Factory {
        override fun createDataSource(): DataSource = CountedDataSource(factory.createDataSource())
    }

    /** Counts what a cache read produced without reaching the innermost source. */
    fun cached(factory: DataSource.Factory): DataSource.Factory = object : DataSource.Factory {
        override fun createDataSource(): DataSource = CachedReadDataSource(factory.createDataSource())
    }

    private class CountedDataSource(private val source: DataSource) : DataSource {
        private var scheme: String? = null

        override fun addTransferListener(transferListener: TransferListener) {
            source.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            if (!CodaLogger.enabled()) {
                scheme = null
                return source.open(dataSpec)
            }
            scheme = dataSpec.uri.scheme
            val epoch = CodaLogger.generation
            val startedAt = android.os.SystemClock.elapsedRealtime()
            return try {
                source.open(dataSpec)
            } finally {
                // Opening a network source costs time even when it hands out no byte at all.
                if (epoch == CodaLogger.generation && CodaLogger.enabled() && scheme !in localSchemes) {
                    PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 0L, elapsedSince(startedAt))
                }
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!CodaLogger.enabled()) return source.read(buffer, offset, length)
            val epoch = CodaLogger.generation
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val count = source.read(buffer, offset, length)
            if (count > 0 && epoch == CodaLogger.generation && CodaLogger.enabled()) {
                currentRead.get()?.let { it.bytes += count.toLong() }
                // An already open stream can be enabled between reads.
                val path = if ((scheme ?: source.uri?.scheme) in localSchemes) PlaybackReadPath.Local else PlaybackReadPath.Network
                PlaybackPerformance.onReadBytes(path, count.toLong(), elapsedSince(startedAt))
            }
            return count
        }

        override fun getUri(): Uri? = source.uri

        override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders

        override fun close() = source.close()
    }

    private class CachedReadDataSource(private val source: DataSource) : DataSource {
        private var counter: ReadCounter? = null

        override fun addTransferListener(transferListener: TransferListener) {
            source.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long = source.open(dataSpec)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!CodaLogger.enabled()) return source.read(buffer, offset, length)
            val epoch = CodaLogger.generation
            val active = counter ?: ReadCounter().also { counter = it }
            val previous = currentRead.get()
            currentRead.set(active)
            try {
                val count = source.read(buffer, offset, length)
                if (count > 0 && epoch == CodaLogger.generation && CodaLogger.enabled()) {
                    PlaybackPerformance.onReadBytes(
                        PlaybackReadPath.Cache, (count.toLong() - active.bytes).coerceAtLeast(0L),
                    )
                }
                return count
            } finally {
                active.bytes = 0
                currentRead.set(previous)
            }
        }

        override fun getUri(): Uri? = source.uri

        override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders

        override fun close() = source.close()
    }
}

@OptIn(UnstableApi::class)
internal class SelectedDataSource(private val select: (DataSpec) -> Pair<DataSource.Factory, DataSpec>) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var current: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) { listeners.add(transferListener) }

    override fun open(dataSpec: DataSpec): Long {
        val (factory, adjusted) = select(dataSpec)
        val source = factory.createDataSource()
        listeners.forEach(source::addTransferListener)
        current = source
        if (!CodaLogger.enabled(LogLevel.ERROR)) return openSource(source, adjusted)
        val context = adjusted.customData as? PlaybackDataSourceContext
            ?: decodePlaybackDataSourceContext(adjusted.httpRequestHeaders[PLAYBACK_DATA_SOURCE_CONTEXT_HEADER])
        val resource = context?.resourceId ?: if (adjusted.uri.scheme == "file" || adjusted.uri.scheme == "content") {
            adjusted.key?.let { runCatching { org.json.JSONObject(it).optString(RESOURCE_KEY) }.getOrNull() }
        } else null
        val trace = CodaLogger.child(PlaybackTimeline.traceFor(resource))
        return CodaLogger.withTrace(trace) {
            val started = System.nanoTime()
            try {
                openSource(source, adjusted).also {
                    CodaLogger.event(LogModule.PLAYBACK, "datasource.open", value = it,
                        elapsedMs = (System.nanoTime() - started) / 1_000_000)
                }
            } catch (error: IOException) {
                logFailure(LogModule.PLAYBACK, "datasource.open", error)
                throw error
            }
        }
    }

    private fun openSource(source: DataSource, adjusted: DataSpec): Long = source.open(adjusted)

    override fun getUri(): Uri? = current?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders.orEmpty()
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = checkNotNull(current).read(buffer, offset, length)
    override fun close() {
        val previous = current
        current = null
        previous?.close()
    }
}

/** Rejoin independent Media3 callbacks by the ephemeral resource UUID assigned in PlaybackService.
 * Neither the UUID nor any diagnostic field is passed on to a server or media controller. */
internal object PlaybackTimeline {
    private val active = LinkedHashMap<String, LogTrace>(32, .75f, true)

    // A resume or repeat can reuse a resource previously traced by restore or prefetch.
    fun bind(id: String?) {
        if (id?.length != 36 || !CodaLogger.enabled(LogLevel.ERROR)) return
        synchronized(active) {
            active.remove(id)
            traceFor(id)
        }
    }

    fun traceFor(id: String?): LogTrace? {
        if (!CodaLogger.enabled(LogLevel.ERROR)) return null
        if (id == null || id.length != 36) return CodaLogger.current()
        synchronized(active) {
            if (!CodaLogger.enabled(LogLevel.ERROR)) return null
            val current = active[id]
            if (current != null && current.generation == CodaLogger.generation) return current
            val trace = CodaLogger.child() ?: return null
            active[id] = trace
            if (active.size > 64) active.remove(active.keys.first())
            return trace
        }
    }

    fun clear() = synchronized(active) { active.clear() }
}
