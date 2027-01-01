// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentResolver
import android.content.res.Resources
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import java.io.IOException

internal sealed interface CatalogChoice {
    data object SaveOnly : CatalogChoice
    class Read(val entries: List<PluginIndexEntry>) : CatalogChoice {
        init { require(entries.isNotEmpty()) }
    }
}

internal class IndexReview(
    val index: PluginIndex?,
    val entries: List<PluginIndexEntry>,
    val subscribe: Boolean,
    val conflicts: Set<String>,
    val result: CompletableDeferred<CatalogChoice?> = CompletableDeferred(),
) {
    val id = pluginNonce()
    val selection = mutableStateOf<Map<String, PluginIndexEntry>>(emptyMap())

    fun readSelected() {
        val selected = selection.value.values.toList()
        if (selected.isNotEmpty()) result.complete(CatalogChoice.Read(selected))
    }
}

/** Owned by the settings session, independent of the current page and its lazy list. */
internal class PluginIntake(
    private val scope: CoroutineScope,
    private val resolver: ContentResolver,
    private val resources: Resources,
    private val sources: () -> LxSource,
) {
    var ready by mutableStateOf(false)
        private set
    var indexes by mutableStateOf<List<PluginIndex>>(emptyList())
        private set
    var offers by mutableStateOf<Map<String, List<PluginIndexEntry>>>(emptyMap())
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    var batch by mutableStateOf<PluginBatch?>(null)
        private set
    var catalog by mutableStateOf<IndexReview?>(null)
        private set
    var sourceReview by mutableStateOf<LxImportReview?>(null)
        private set
    var report by mutableStateOf<String?>(null)
    var checking by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set
    var updateRevision by mutableIntStateOf(0)
        private set
    private var loaded = false
    private var queue: PluginInstallQueue? = null
    private var job: Job? = null
    private val results = mutableListOf<String>()
    val committing get() = queue?.committing == true

    private suspend fun readIndexes() {
        val (list, grouped) = withContext(Dispatchers.IO) {
            val list = PluginHub.packages.indexes()
            list to list.flatMap { it.entries }.groupBy { it.id }
        }
        indexes = list
        offers = grouped
        loaded = true
        updateRevision++
    }

    suspend fun initialize(context: android.content.Context, preloadIndexes: Boolean) {
        try {
            if (!ready) withContext(Dispatchers.IO) { PluginHub.configure(context) }
            ready = true
            if (preloadIndexes && !loaded) readIndexes()
        } catch (error: Exception) { report = intakeProblem(error) }
    }

    private fun start(title: String, importing: Boolean = false, operation: suspend PluginInstallQueue.() -> Unit) {
        if (progress != null) return
        progress = title
        results.clear()
        stopping = false
        checking = importing
        val work = PluginInstallQueue({ progress = it }, { results.add(it) }) { review ->
            batch = review
            try { review.result.await() } finally { batch = null }
        }
        queue = work
        job = scope.launch(CodaLogger.context()) {
            val started = System.nanoTime()
            try {
                if (importing) pluginResult(null, PluginStage.Import, outcome = PluginOutcome.Started)
                work.operation()
                work.submit()
                if (importing) pluginResult(null, PluginStage.Import, started = started, outcome = work.outcome)
            } catch (e: CancellationException) {
                if (importing) pluginResult(null, PluginStage.Import, started = started, outcome = PluginOutcome.Cancelled)
                if (work.stopped) results += "已取消，未提交的项目不会安装"
                else throw e
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                pluginResult(null, PluginStage.Read, error = error, started = started)
                results += intakeProblem(error)
            } finally {
                // A cancelled network read must still discard every staged directory and unlock the UI.
                withContext(NonCancellable) {
                    work.release()
                    if (results.isNotEmpty()) report = results.joinToString("\n\n")
                    progress = null
                    catalog = null
                    batch = null
                    queue = null
                    checking = false
                }
            }
        }
    }

    fun stopBatch() {
        stopping = true
        queue?.stop()
        if (!committing) job?.cancel()
    }

    fun change(title: String, after: () -> Unit = {}, command: () -> Unit) = start(title) {
        withContext(NonCancellable + Dispatchers.IO) { command() }
        currentCoroutineContext().ensureActive()
        after()
    }

    fun verifyService(record: PluginRecord, service: ServiceBinding) = start("检查服务连接") {
        read {
            require(PluginHub.services.selection(record, service.spec) == service)
            require(record.allowsHost(service.spec.target.host)) { "请先允许被签名目标的网络访问" }
            pluginSpan(record.manifest, PluginStage.Check) {
                PluginNetworkPolicy.verifyTls(service.endpoint) {
                    val active = PluginHub.installed.value.firstOrNull { it.installation == record.installation }
                    if (active?.revision != record.revision || "net" !in active.grants.permissions)
                        throw PluginFailure("cancelled", "授权已变更")
                }
            }
        }
        results += "TLS 连接和证书检查通过。未调用签名接口，未验证服务协议或令牌。"
    }

    fun fromFiles(uris: List<Uri>) = start("读取文件", true) {
        if (uris.size > 16) results += "单次最多读取 16 个文件，已跳过 ${uris.size - 16} 个"
        uris.take(16).forEachIndexed { i, uri ->
            attempt("读取文件 ${i + 1}/${minOf(uris.size, 16)}") {
                var name = "LX 音源"
                val item = readImport {
                    name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }?.take(160) ?: name
                    resolver.openInputStream(uri)?.use { PluginHub.packages.inspect(it, name, transfer) }
                        ?: throw IOException("无法读取文件")
                }
                consume(item, name, null)
            }
        }
    }

    /** Inspects temporary files staged by the TV LAN companion through the exact same review pipeline. */
    fun fromLocalFiles(files: List<Pair<java.io.File, String>>, onFinished: () -> Unit = {}) = start("读取文件", true) {
        try {
            if (files.size > 16) results += "单次最多读取 16 个文件，已跳过 ${files.size - 16} 个"
            val capped = files.take(16)
            capped.forEachIndexed { i, (file, rawName) ->
                attempt("读取文件 ${i + 1}/${capped.size}") {
                    val name = rawName.trim().ifBlank { "LX 音源" }.take(160)
                    val item = readImport {
                        file.inputStream().use { PluginHub.packages.inspect(it, name, transfer) }
                    }
                    consume(item, name, null)
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                files.forEach { (file, _) -> runCatching { file.delete() } }
            }
            onFinished()
        }
    }

    fun fromUrl(url: String) = start("读取链接", true) {
        val item = readImport { PluginHub.packages.inspectUrl(url, transfer) }
        consume(item, lxHttpsUrl(url).path.substringAfterLast('/').ifBlank { "LX 音源" }, url)
    }

    private suspend fun PluginInstallQueue.consume(item: PluginImport, label: String, url: String?) {
        when (item) {
            is PluginImport.Bundle -> Unit
            is PluginImport.Subscription -> {
                readIndexes()
                choose(item.index, item.index.entries, true)
            }
            is PluginImport.Lx -> {
                val lx = sources()
                val source = withContext(Dispatchers.IO) { lx.importScript(item.script, label, url) }
                val grant = lx.access.grant(source.id)
                if (grant.mode == SourceNetworkMode.Unset) {
                    val review = LxImportReview(source, grant)
                    sourceReview = review
                    val choice = try { review.result.await() } finally { sourceReview = null }
                    if (choice == null) lx.dismissNetworkChoice(source.id)
                    else withContext(Dispatchers.IO) { choice.applyTo(lx, source.id) }
                }
                val status = when {
                    lx.access.grant(source.id).mode == SourceNetworkMode.Unset -> R.string.simple_lx_import_offline
                    lx.statuses.value[source.id] is SourceStatus.Failed -> R.string.simple_lx_import_failed
                    else -> R.string.simple_lx_imported
                }
                results += "LX · ${source.name}　" + resources.getString(status)
            }
        }
    }

    fun refresh(index: PluginIndex) = start("刷新插件源", true) {
        val latest = read { PluginHub.packages.refresh(index.url, transfer) }
        readIndexes()
        choose(latest, latest.entries, false)
    }

    fun remove(index: PluginIndex) = start("移除插件源") {
        withContext(Dispatchers.IO) { PluginHub.removeIndex(index.url) }
        readIndexes()
    }

    fun browse(index: PluginIndex) = start("查看插件源", true) { choose(index, index.entries, false) }

    fun available(record: PluginRecord): List<PluginIndexEntry> = buildList {
        addAll(offers[record.id].orEmpty().filter(record::acceptsLinkedUpdate))
        PluginHub.packages.manifestUpdate(record)?.let { add(it) }
    }

    fun updateSelected(entries: List<PluginIndexEntry>) = start("选择更新", true) {
        choose(null, entries, false)
    }

    fun updates(record: PluginRecord? = null) = start("检查更新", true) {
        if (!loaded) readIndexes()
        val records = record?.let(::listOf) ?: PluginHub.installed.value
        val failed = mutableSetOf<String>()
        val linked = records.mapNotNull { it.indexUrl }.toSet()
        for (index in indexes.filter { it.url in linked && it.url.startsWith("https:", true) }) {
            failed.add(index.url)
            attempt("刷新 ${index.name}") {
                read { PluginHub.packages.refresh(index.url, transfer) }
                failed.remove(index.url)
            }
        }
        readIndexes()
        val candidates = mutableListOf<PluginIndexEntry>()
        for (item in records) {
            val entries = offers[item.id].orEmpty().filter { it.indexUrl !in failed }
            candidates += entries.filter(item::acceptsLinkedUpdate)
            if (item.manifest.updateURL != null) attempt("检查 ${item.manifest.name}") {
                read { PluginHub.packages.checkManifest(item, transfer) }?.let { candidates.add(it) }
            }
        }
        updateRevision++
        if (candidates.isNotEmpty()) choose(null, candidates, false)
        else if (results.isEmpty()) results += "暂无可用更新。可从文件、链接或其他插件源手动安装。"
    }

    private suspend fun PluginInstallQueue.choose(index: PluginIndex?, entries: List<PluginIndexEntry>, subscribe: Boolean) {
        val conflicts = withContext(Dispatchers.Default) { pluginIndexConflicts(indexes, index) }
        val review = IndexReview(index, entries, subscribe, conflicts)
        catalog = review
        val choice = try { review.result.await() } finally { catalog = null }
        if (choice == null) throw CancellationException()
        if (subscribe && index != null) {
            progress = "保存插件源"
            withContext(Dispatchers.IO) { PluginHub.packages.subscribe(index) }
            readIndexes()
            if (choice == CatalogChoice.SaveOnly) {
                results += "已保存插件源「${index.name}」"
                return
            }
        }
        check(choice is CatalogChoice.Read)
        fetch(choice.entries)
        // An index refresh may fail without invalidating packages already verified and staged.
        attempt("更新插件源列表") { readIndexes() }
    }
}
