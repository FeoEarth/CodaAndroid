// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.*

/** Review happens after staging all requested packages. Each commit is still a separate,
 * non-interruptible registry transaction. Abandoned and rejected directories are always discarded. */
internal class PluginInstallQueue(
    private val progress: (String) -> Unit,
    private val report: (String) -> Unit,
    private val commit: (PluginApproval) -> Unit = PluginHub::installReviewed,
    private val packages: () -> PluginPackages = { PluginHub.packages },
    private val review: suspend (PluginBatch) -> List<PluginApproval>?,
) {
    val transfer = PackageTransfer()
    private val staged = mutableListOf<StagedPlugin>()
    private var preparationFailures = 0
    private var declined = false
    private var committed = 0
    private var commitFailures = 0
    val outcome: PluginOutcome get() = when {
        stopped || declined -> PluginOutcome.Cancelled
        preparationFailures + commitFailures == 0 -> PluginOutcome.OK
        committed > 0 -> PluginOutcome.Partial
        else -> PluginOutcome.Failed
    }
    @Volatile var stopped = false
        private set
    @Volatile var committing = false
        private set

    fun stop() {
        stopped = true
        transfer.cancel()
    }

    suspend fun <T> read(body: () -> T): T = runInterruptible(Dispatchers.IO) {
        transfer.checkActive()
        body()
    }

    // Register the directory on the worker before a cancellable dispatcher handoff. Do not
    // infer the package from a generic return value: a Unit caller can discard it entirely.
    private fun retain(pkg: StagedPlugin) {
        staged.add(pkg)
        pluginResult(pkg.manifest, PluginStage.Read)
    }

    suspend fun readImport(body: () -> PluginImport): PluginImport = read {
        body().also { if (it is PluginImport.Bundle) retain(it.staged) }
    }

    suspend fun stage(body: () -> StagedPlugin) = read { retain(body()) }

    suspend fun attempt(title: String, work: suspend () -> Unit) {
        if (stopped) throw CancellationException()
        progress(title)
        val started = System.nanoTime()
        try {
            work()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (stopped) throw CancellationException()
            preparationFailures++
            NetworkEvents.failure(error, NetworkStage.Install)
            pluginResult(null, PluginStage.Read, error = error, started = started)
            report("$title · ${intakeProblem(error)}")
        }
    }

    suspend fun fetch(entries: List<PluginIndexEntry>) {
        entries.forEachIndexed { i, entry ->
            attempt("读取 ${entry.name}  ${i + 1}/${entries.size}") {
                stage { packages().stage(entry, transfer) }
            }
        }
    }

    suspend fun submit(installed: List<PluginRecord> = PluginHub.installed.value) {
        if (staged.isEmpty() || stopped) return
        pluginResult(null, PluginStage.Review, "prepare", outcome = PluginOutcome.Started)
        val duplicate = staged.groupingBy { it.manifest.id }.eachCount().filterValues { it > 1 }
        val items = mutableListOf<PreparedPlugin>()
        for (pkg in staged) {
            val name = pkg.manifest.name
            attempt("核对 $name") {
                require(pkg.manifest.id !in duplicate) { "同一 ID 选择了多个包，请只选择一个来源" }
                val item = withContext(Dispatchers.Default) { PreparedPlugin(pkg, installed) }
                if (item.unchanged) report("$name · 内容相同，已保留现有设置")
                else items += item
            }
        }
        if (items.isEmpty()) {
            pluginResult(null, PluginStage.Review, "prepare", outcome =
                if (preparationFailures == 0) PluginOutcome.Skipped else PluginOutcome.Failed)
            return
        }
        currentCoroutineContext().ensureActive()
        if (stopped) throw CancellationException()
        pluginResult(null, PluginStage.Review, "prepare", outcome =
            if (preparationFailures == 0) PluginOutcome.OK else PluginOutcome.Partial)
        val accepted = review(PluginBatch(items))
        if (accepted.isNullOrEmpty()) {
            declined = true
            pluginResult(null, PluginStage.Review, "confirm", outcome = PluginOutcome.Cancelled)
            report("已取消安装，未提交任何插件")
            return
        }
        pluginResult(null, PluginStage.Review, "confirm")
        if (accepted.size < items.size) report("已跳过 ${items.size - accepted.size} 项")
        for ((index, approval) in accepted.withIndex()) {
            if (stopped) break
            currentCoroutineContext().ensureActive()
            val pkg = approval.item
            val manifest = pkg.manifest
            progress("${if (pkg.previous == null) "安装" else "更新"} ${manifest.name}  ${index + 1}/${accepted.size}")
            committing = true
            try {
                pluginResult(manifest, if (pkg.previous == null) PluginStage.Install else PluginStage.Update,
                    outcome = PluginOutcome.Started)
                withContext(NonCancellable + Dispatchers.IO) { commit(approval) }
                committed++
                val status = if (approval.enable) "已启用" else "未启用"
                val restore = if (pkg.previous != null && pkg.identical == null) {
                    listOfNotNull("保留的账号需重新选择".takeIf { pkg.previous.logins.isNotEmpty() },
                        "签名服务范围已变更，请重新确认".takeIf {
                            pkg.previous.services.isNotEmpty() && pkg.previous.servicesFor(pkg.staged).size < pkg.previous.services.size
                        }).joinToString("，")
                } else ""
                report("${manifest.name} ${manifest.version} · $status" + if (restore.isBlank()) "" else "\n$restore")
            } catch (error: Exception) {
                commitFailures++
                NetworkEvents.failure(error, NetworkStage.Install)
                report("${manifest.name} · 失败，${intakeProblem(error)}")
            } finally {
                committing = false
            }
        }
        if (accepted.isNotEmpty()) {
            report("成功 $committed 项，失败 ${preparationFailures + commitFailures} 项，未执行 ${accepted.size - committed - commitFailures} 项")
        }
    }

    suspend fun release() = withContext(NonCancellable + Dispatchers.IO) {
        staged.forEach { runCatching { packages().discard(it) } }
        staged.clear()
    }
}

internal fun intakeProblem(error: Exception): String {
    if (error is CancellationException) throw error
    if (error is PluginFailure) return pluginProblem(error)
    if (error is java.net.UnknownHostException) return "域名解析失败，请检查网络或 VPN"
    if (error is java.net.SocketTimeoutException) return "读取超时，请稍后重试"
    if (error is javax.net.ssl.SSLException) return "HTTPS 证书或连接校验失败"
    return redactSecrets(error.message.orEmpty().take(600)).ifBlank { "操作失败，请检查文件或网络" }
}
