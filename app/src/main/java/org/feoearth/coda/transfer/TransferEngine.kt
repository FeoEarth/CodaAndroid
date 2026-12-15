// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import kotlinx.coroutines.CancellationException
import org.feoearth.coda.*

/** All methods run serially on interruptible IO. A preview grants no permission to mutate. */
internal class TransferEngine(
    private val remote: TransferRemote,
    private val journal: TransferJournal,
    private val progress: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val route = remote.route
    private val from = route.source.provider
    private val to = route.target.provider

    init { require(journal.route == route) }

    fun catalog(): TransferCatalog = loggedOperation(LogModule.SYNC, "playlist.catalog") {
        remote.verify()
        val sources = remote.playlists(from)
        val destinations = remote.playlists(to).filter { it.provider == to && it.writable }
        remote.checkActive()
        val links = sources.associate { it.id to journal.link(it.id) }
        val selected = journal.selection.filterKeys { it in links }.mapValues { (id, saved) ->
            // A crash after create may have committed the binding before the batch selection.
            links.getValue(id).targetId ?: saved?.takeIf { it > 0 }
        }
        TransferCatalog(route, sources, destinations, links, selected)
    }

    private fun read(entry: CatalogEntry): List<Track> {
        remote.checkActive()
        val tracks = remote.read(entry)
        remote.checkActive()
        if (tracks.size < entry.trackCount || tracks.any {
                it.privateCloud || it.playbackProvider != entry.provider || it.id.isBlank()
            }) throw TransferProblem("《${entry.title}》曲目不完整或含私有资源，已暂停，请刷新后重试")
        return tracks.map(Track::catalogCopy)
    }

    private fun destination(entries: List<CatalogEntry>, id: Long): CatalogEntry =
        entries.singleOrNull { it.id == id && it.provider == to && it.writable }
            ?: throw TransferProblem("目标歌单不可用或不属于当前账号，请重新选择")

    fun preview(catalog: TransferCatalog, selected: Map<Long, Long?>): TransferPreview = loggedOperation(LogModule.SYNC, "playlist.preview") {
        remote.checkActive()
        require(catalog.route == route && selected.isNotEmpty())
        val bound = selected.values.filterNotNull().filter { it > 0 }
        if (bound.distinct().size != bound.size) throw TransferProblem("同一批次的不同歌单请分别选择目标")
        journal.selection = selected
        val names = catalog.destinations.mapTo(mutableSetOf()) { it.title }
        val searches = mutableMapOf<String, List<Track>>()
        val plans = selected.entries.mapIndexed { index, (sourceId, requested) ->
            val source = catalog.sources.singleOrNull { it.id == sourceId && it.provider == from &&
                it.kind == CatalogKind.Playlists && !it.isChart } ?: throw TransferProblem("来源歌单已变化")
            var link = journal.link(sourceId)
            if (requested == null && (link.creating != null || link.targetId != null)) {
                throw TransferProblem("请核对《${source.title}》上次的创建结果，并明确选择目标")
            }
            val target = requested?.takeIf { it > 0 }?.let { destination(catalog.destinations, it) }
            val name = target?.title ?: newTitle(source.title, names)
            val prefix = "${index + 1}/${selected.size} · ${source.title}"
            progress("$prefix · 读取歌曲")
            val songs = read(source)
            val existing = target?.let(::read).orEmpty()
            if (target != null && target.id == link.targetId && link.pending.isNotEmpty()) {
                // A lost reply may be the last write. Reconcile even if no new additions need confirmation.
                val arrived = link.pending.intersect(existing.mapTo(hashSetOf(), Track::id))
                if (arrived.isNotEmpty()) {
                    link = link.copy(pending = link.pending - arrived, confirmed = link.confirmed + arrived,
                        report = "已回读确认上次写入 ${arrived.size} 首，仍未确认 ${link.pending.size} 首")
                    journal.save(sourceId, link)
                }
            }
            val local = RecordingIndex(existing)
            val resolved = mutableMapOf<String, Resolution>()
            val rows = songs.mapIndexed { position, song ->
                remote.checkActive()
                val key = song.recordingKey()
                val match = resolved.getOrPut(key) {
                    journal.correction(sourceId, key) ?: resolve(song, key, local, searches) {
                        progress("$prefix · 匹配 ${position + 1}/${songs.size}")
                    }
                }
                TransferRow(song, key, match)
            }
            TransferPlan(route, source, target, name, link, existing, rows).diff()
        }
        TransferPreview(route, plans)
    }

    private fun resolve(
        song: Track, key: String, local: RecordingIndex, searches: MutableMap<String, List<Track>>, onSearch: () -> Unit,
    ): Resolution {
        if (!song.canMatchPlaybackSource() || LyricMatching.artists(song).isEmpty()) return Resolution()
        val existing = RecordingMatcher.rank(song, local.titled(song), to)
        if (existing.firstOrNull()?.confidence?.let { it <= Confidence.Recording } == true) return Resolution(existing)
        journal.matches(key, clock())?.let { return Resolution(RecordingMatcher.rank(song, it, to)) }
        val query = PlaybackIdentity.queries(song).firstOrNull()?.take(180) ?: return Resolution()
        val hits = searches.getOrPut(query) {
            if (searches.size >= MAX_SEARCHES) throw TransferProblem("本轮已查询 $MAX_SEARCHES 次，匹配进度已保存。请稍后继续预览")
            onSearch()
            remote.search(query).also { remote.checkActive() }
        }
        val ranked = RecordingMatcher.rank(song, hits, to)
        journal.cache(key, ranked, clock())
        return Resolution(ranked)
    }

    fun search(row: TransferRow, query: String): List<Suggestion> {
        remote.checkActive()
        require(query.isNotBlank() && query.length <= 180)
        return RecordingMatcher.rank(row.song, remote.search(query.trim()), to).also { remote.checkActive() }
    }

    fun correct(plan: TransferPlan, row: TransferRow, pick: Track?): TransferPlan {
        remote.checkActive()
        require(plan.route == route && row in plan.rows && (pick == null || pick.validTarget(to)))
        journal.correct(plan.source.id, row.key, pick)
        return plan.copy(rows = plan.rows.map {
            if (it.key != row.key) it else it.copy(match = it.match.copy(manual = pick?.catalogCopy(), skip = pick == null))
        }).diff()
    }

    fun apply(preview: TransferPreview): TransferReport = loggedOperation(LogModule.SYNC, "playlist.apply") {
        require(preview.route == route && (preview.total > 0 || preview.canSave))
        require(preview.plans.all { it.route == route })
        remote.verify()
        val sources = remote.playlists(from)
        val targets = remote.playlists(to).toMutableList()
        val results = mutableListOf<PlaylistResult>()
        for (plan in preview.plans) {
            val id = plan.source.id
            val verified = linkedSetOf<String>()
            if (journal.link(id) != plan.baseline) {
                results += PlaylistResult(id, plan.destination?.id, emptySet(), "同步进度已变化，请重新预览")
                break
            }
            val result = try {
                applyOne(plan, sources, targets, verified)
                PlaylistResult(id, journal.link(id).targetId, verified)
            } catch (error: CancellationException) {
                throw error
            } catch (error: InterruptedException) {
                throw error
            } catch (error: Exception) {
                PlaylistResult(id, journal.link(id).targetId, verified, transferMessage(error))
            }
            val state = journal.link(id)
            journal.save(id, state.copy(report = result.summary(plan)))
            results += result
            if (result.problem != null) break
        }
        if (results.lastOrNull()?.problem != null) {
            CodaLogger.event(LogModule.SYNC, "playlist.interrupted", LogLevel.ERROR)
        }
        TransferReport(results)
    }

    private fun applyOne(
        plan: TransferPlan, sources: List<CatalogEntry>, targets: MutableList<CatalogEntry>, verified: MutableSet<String>,
    ) {
        remote.checkActive()
        val id = plan.source.id
        val before = plan.baseline
        val source = sources.singleOrNull { it.id == id && it.provider == from && it.title == plan.source.title &&
            it.kind == CatalogKind.Playlists && it.remoteKey == plan.source.remoteKey &&
            it.providerSource == plan.source.providerSource } ?: stale()
        progress("复核《${source.title}》")
        if (read(source).map(Track::recordingKey) != plan.rows.map { it.key }) stale()
        val additions = plan.additions
        require(additions.all { it.validTarget(to) } && additions.distinctBy(Track::id).size == additions.size)
        val target = if (plan.destination == null) {
            if (additions.isEmpty()) return
            if (targets.any { it.title == plan.name }) stale()
            journal.save(id, Link(creating = plan.name, sentAt = clock()))
            remote.checkActive()
            val createdId = remote.createPrivate(plan.name)
            if (createdId <= 0 || targets.any { it.id == createdId }) stale()
            remote.checkActive()
            val created = destination(remote.playlists(to), createdId)
            if (created.title != plan.name) stale()
            targets += created
            journal.save(id, Link(targetId = createdId))
            created
        } else {
            destination(targets, plan.destination.id).also {
                if (it.title != plan.name || it.providerSource != plan.destination.providerSource ||
                    it.remoteKey != plan.destination.remoteKey) stale()
            }
        }
        val current = read(target)
        var original = current.map(Track::id)
        if (original != plan.existing.map(Track::id)) stale()
        val existing = current.mapTo(hashSetOf(), Track::id)
        val previous = before.takeIf { it.targetId == target.id } ?: Link(targetId = target.id)
        val acknowledged = plan.rows.mapNotNullTo(hashSetOf()) { it.match.choice?.id?.takeIf(existing::contains) }
        var state = previous.copy(confirmed = previous.confirmed + acknowledged + previous.pending.intersect(existing),
            pending = previous.pending - existing)
        journal.save(id, state)
        if (plan.newList) journal.selection = journal.selection + (id to target.id)
        val index = RecordingIndex(current)
        if (additions.any { it in index }) stale()
        if (additions.any { it.id in state.pending } && (!plan.retry || clock() - state.sentAt < RECONCILE_MS)) {
            throw TransferProblem("上次写入可能仍在生效，请至少等待 30 秒后重新预览")
        }

        // When prepending, reverse blocks without reversing the tracks inside each block.
        val prepend = plan.prepend
        val chunks = additions.chunked(BATCH_SIZE)
        for (batch in if (prepend) chunks.asReversed() else chunks) {
            progress("《${source.title}》· 已核实 ${verified.size}/${additions.size}")
            val ids = batch.map(Track::id)
            state = state.copy(pending = state.pending + ids, sentAt = clock())
            journal.save(id, state)
            remote.checkActive()
            remote.add(target, batch)
            val actual = remote.positions(target)
            remote.checkActive()
            val expected = if (prepend) ids + original else original + ids
            if (actual != expected) {
                throw TransferProblem("目标返回的曲目或顺序与预期不同，已暂停。请核对后重新预览")
            }
            original = actual
            verified += ids
            state = state.copy(confirmed = state.confirmed + ids, pending = state.pending - ids)
            journal.save(id, state)
        }
    }

    private fun stale(): Nothing = throw TransferProblem("歌单、归属或同步进度已变化，请刷新并重新预览")

    private fun newTitle(source: String, used: MutableSet<String>): String {
        val base = source.filterNot(Char::isISOControl).trim().ifEmpty { "迁移歌单" }
        val limit = 20
        var number = 1
        while (true) {
            val suffix = if (number == 1) "" else " (${number})"
            val end = base.offsetByCodePoints(0, minOf(limit - suffix.length, base.codePointCount(0, base.length)))
            val name = base.take(end).trimEnd() + suffix
            if (used.add(name)) return name
            number++
        }
    }

    companion object {
        const val BATCH_SIZE = 50
        const val MAX_SEARCHES = 200
        const val RECONCILE_MS = 30_000L
    }
}
