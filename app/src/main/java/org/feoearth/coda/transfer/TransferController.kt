// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.feoearth.coda.*
import java.io.File

internal data class Correction(
    val plan: TransferPlan,
    val row: TransferRow,
    val suggestions: List<Suggestion> = row.match.suggestions,
)

/** Owned by the settings destination. Leaving it cancels requests and retires the session snapshot. */
internal class TransferController(
    private val scope: CoroutineScope,
    private val root: File,
    private val remote: TransferRemote,
    private val refreshLibrary: () -> Unit,
) {
    var catalog by mutableStateOf<TransferCatalog?>(null)
        private set
    var selected by mutableStateOf<Map<Long, Long?>>(emptyMap())
        private set
    var preview by mutableStateOf<TransferPreview?>(null)
        private set
    // Only the current preview is affected by checkboxes. Corrections stay journalled separately.
    private var matched: TransferPreview? = null
    var excluded by mutableStateOf<Map<Long, Set<String>>>(emptyMap())
        private set
    var report by mutableStateOf<TransferReport?>(null)
        private set
    var correction by mutableStateOf<Correction?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    val busy by derivedStateOf { progress != null }
    private var job: Job? = null

    var stopping by mutableStateOf(false)
        private set

    fun pause() {
        if (!busy || stopping) return
        stopping = true
        job?.cancel()
    }

    private fun <T> operation(label: String, work: TransferEngine.() -> T, done: (T) -> Unit) {
        if (busy) return
        message = null
        progress = label
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val value = serial.withLock {
                    runInterruptible(Dispatchers.IO) {
                        remote.checkActive()
                        TransferDatabase(root, remote.route).use { database ->
                            val journal = TransferJournal(remote.route, database)
                            TransferEngine(remote, journal, progress = { progress = it }).work()
                        }
                    }
                }
                remote.checkActive()
                done(value)
            } catch (cancelled: CancellationException) {
                message = if (report != null) "已暂停，写入结果待核对。请刷新歌单并重新预览" else "已暂停，可继续操作"
                throw cancelled
            } catch (error: Exception) {
                message = transferMessage(error)
            } finally {
                stopping = false
                progress = null
            }
        }
    }

    fun load() = operation("验证账号并读取歌单", { catalog() }) {
        catalog = it
        selected = it.selected
        excluded = emptyMap()
        matched = null
        preview = null
        correction = null
        report = null
    }

    fun select(source: CatalogEntry, checked: Boolean) {
        if (busy) return
        selected = if (checked) selected + (source.id to catalog?.links?.get(source.id)?.targetId)
            else selected - source.id
    }

    fun selectVisible(entries: List<CatalogEntry>, checked: Boolean) {
        val lists = catalog ?: return
        if (!busy) selected = selectPlaylists(selected, entries, lists.links, checked)
    }

    fun selectSongs(plan: TransferPlan, keys: Set<String>, checked: Boolean) {
        if (busy || report != null || correction != null) return
        val id = plan.source.id
        val original = matched?.plans?.find { it.source.id == id } ?: return
        val previous = excluded[id].orEmpty()
        val skip = if (checked) previous - keys else previous + keys
        excluded = excluded + (id to skip)
        preview = preview?.replace(original.excluding(skip))
    }

    private fun update(plan: TransferPlan) {
        matched = matched?.replace(plan)
        preview = preview?.replace(plan.excluding(excluded[plan.source.id].orEmpty()))
    }

    fun bind(source: CatalogEntry, targetId: Long) {
        if (!busy) selected = selected + (source.id to targetId)
    }

    fun prepare() {
        val lists = catalog ?: return
        val selection = selected
        operation("正在生成差异预览", { preview(lists, selection) }) {
            excluded = emptyMap()
            matched = it
            preview = it
            report = null
        }
    }

    fun editSelection() {
        if (busy) return
        excluded = emptyMap()
        matched = null
        preview = null
        correction = null
        message = null
    }

    fun edit(value: Correction?) {
        if (busy || report != null) return
        message = null
        correction = value
    }

    fun search(query: String) {
        val edit = correction ?: return
        operation("搜索目标平台", { search(edit.row, query) }) { correction = edit.copy(suggestions = it) }
    }

    fun pick(track: Track?) {
        val edit = correction ?: return
        operation("保存手动选择", { correct(edit.plan, edit.row, track) }) {
            val id = edit.plan.source.id
            excluded = excluded + (id to (excluded[id].orEmpty() - edit.row.key))
            update(it)
            correction = null
        }
    }

    fun options(plan: TransferPlan, retry: Boolean = plan.retry, restore: Boolean = plan.restore) {
        operation("重新计算差异", { plan.copy(retry = retry, restore = restore).diff() }) {
            update(it)
        }
    }

    fun commit(confirmed: TransferPreview) {
        if (busy || preview !== confirmed || report != null || correction != null) return
        // Consume the confirmation even if the first request fails or the UI is dismissed.
        report = TransferReport(emptyList())
        operation("核对账号和歌单快照", { apply(confirmed) }) {
            report = it
            if (it.added > 0 && it.problem == null) refreshLibrary()
        }
    }

    private companion object {
        // Also covers the period a previous page is waiting for a blocking RPC to return after cancellation.
        val serial = Mutex()
    }
}

internal fun selectPlaylists(
    selected: Map<Long, Long?>, entries: List<CatalogEntry>, links: Map<Long, Link>, checked: Boolean,
): Map<Long, Long?> = selected.toMutableMap().apply {
    for (entry in entries) {
        if (!checked) remove(entry.id)
        else if (entry.id !in this) put(entry.id, links[entry.id]?.targetId)
    }
}

// Mask after diff so deselecting a recording never promotes a later duplicate into a write.
internal fun TransferPlan.excluding(keys: Set<String>) = if (keys.isEmpty()) this else copy(
    rows = rows.map { if (it.change == Change.Add && it.key in keys) it.copy(change = Change.Skipped) else it },
)
