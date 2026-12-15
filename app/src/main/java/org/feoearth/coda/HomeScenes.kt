// SPDX-License-Identifier: AGPL-3.0-or-later
// AggregateHomeModel and QishuiSceneCache, Coda 575e364.
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Short lists, including the three local fallback modes, form a single horizontal shelf. */
internal fun sceneRowCount(count: Int) = if (count <= 3) 1 else 4

/** Use integer pixels to leave both content insets intact even at fractional densities. */
internal fun sceneSidePx(count: Int, available: Int, gap: Int, preferred: Int, largeText: Boolean): Int {
    if (largeText || count !in 1..3) return preferred
    return minOf(preferred, ((available - (count - 1) * gap) / count).coerceAtLeast(1))
}

private val requiresServiceEdit = setOf(
    "signer-token-required", "signer-token-rejected", "signer-config", "signer-account", "signer-permission",
)

internal enum class SceneIssue { Retry, Service, Login, Permission }

internal fun Throwable.sceneIssue(): SceneIssue = when (homeCode.homeRecovery()) {
    SettingsPage.Overview -> SceneIssue.Login
    SettingsPage.PluginService -> SceneIssue.Service
    SettingsPage.PluginPermissions -> SceneIssue.Permission
    else -> SceneIssue.Retry
}

/** Null on a home that has no scene module. Defaults belong to the view, never to the cache. */
internal data class HomeScenes(
    val modes: List<ListeningScene> = emptyList(),
    val refreshing: Boolean = false,
    val issue: SceneIssue? = null,
    val attemptedAt: Long? = null,
    val failureCode: String? = null,
) {
    val loading get() = refreshing && modes.isEmpty()
    val blocked get() = issue != null && issue != SceneIssue.Retry
    val failed get() = issue != null && issue != SceneIssue.Login

    val mayRetry get() = !refreshing && (issue == SceneIssue.Retry || issue == SceneIssue.Service &&
        failureCode !in requiresServiceEdit)

    // After a service edit the previous verdict belongs to the retired session.
    // Leave a pending read for the next visit even if Home isn't ready to run now.
    fun rebind(affected: Boolean): HomeScenes {
        if (!affected && !refreshing) return this
        if (issue == SceneIssue.Login || issue == SceneIssue.Permission) return copy(refreshing = false)
        return HomeScenes(modes)
    }

    fun displayIssue(playback: SceneIssue?) = if (blocked) issue else playback?.takeUnless { it == SceneIssue.Retry } ?: issue

    fun due(now: Long, lifetime: Long, force: Boolean): Boolean = when {
        refreshing -> false
        issue == SceneIssue.Service && !mayRetry -> false
        force || attemptedAt == null -> true
        blocked -> false // Authorization edits explicitly retry this shelf.
        else -> now - attemptedAt >= if (failed) 30_000L else lifetime
    }
}

/** Only public display fields, isolated by installation, package, source and account (including guest). */
internal class HomeSceneCache(private val directory: File) {
    private fun target(home: ProviderHomeData): File {
        val owner = home.scriptRevision?.substringBeforeLast(':').orEmpty()
        val key = JSONArray().put(owner).put(home.provider.sourceId).put(home.accountId ?: JSONObject.NULL)
        return File(directory, Hashing.sha256Hex(key.toString()) + ".json")
    }

    fun load(home: ProviderHomeData): List<ListeningScene> = runRequest {
        val file = target(home)
        if (file.length() !in 1..262144) return emptyList()
        parseListeningScenes(JSONArray(file.readText()))
    }.getOrDefault(emptyList())

    fun save(home: ProviderHomeData, modes: List<ListeningScene>) {
        if (modes.isEmpty()) return
        // Disk pressure must not invalidate an otherwise usable live answer.
        runRequest {
            val body = JSONArray()
            modes.forEach { body.put(it.toSceneJson()) }
            val bytes = body.toString().encodeToByteArray()
            if (bytes.size > 262144) return
            directory.mkdirs()
            val file = target(home)
            val temp = File.createTempFile("scene", ".part", directory)
            try {
                temp.writeBytes(bytes)
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
            directory.listFiles { f -> f.extension == "json" && f != file }
                ?.sortedByDescending(File::lastModified)?.drop(31)?.forEach { it.delete() }
        }
    }
}

/** Separate tickets let the shelf settle while other recommendations are still loading. */
internal class HomeSceneRequests(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val lifetime: Long,
    private val cache: HomeSceneCache?,
    private val scheduler: HomeRequestScheduler = HomeRequestScheduler(),
) {
    private val gates = mutableMapOf<MusicProvider, AggregateRequestGate>()

    fun cancel(provider: MusicProvider?) {
        if (provider != null) gates.remove(provider)?.cancel()
        else {
            gates.values.forEach(AggregateRequestGate::cancel)
            gates.clear()
        }
    }

    fun load(home: ProviderHomeData, force: Boolean, current: () -> Boolean, publish: (HomeScenes) -> Unit,
             request: () -> List<ListeningScene>) {
        val previous = home.sceneShelf ?: return
        if (!previous.due(clock(), lifetime, force)) return
        val gate = gates.getOrPut(home.provider) { AggregateRequestGate() }
        if (gate.job?.isActive == true) return
        val pending = previous.copy(refreshing = true)
        publish(pending)
        gate.begin(scope) { ticket ->
            fun valid() = gate.isCurrent(ticket) && current()
            var visible = pending
            try {
                if (previous.modes.isEmpty() && previous.attemptedAt == null && cache != null) {
                    val saved = withContext(Dispatchers.IO) { cache.load(home) }
                    if (!valid()) return@begin
                    if (saved.isNotEmpty()) {
                        visible = pending.copy(modes = saved)
                        publish(visible)
                    }
                }
                val result = homeRequest { scheduler.request(request) }
                if (!valid()) return@begin
                val fresh = result.getOrNull()
                if (fresh.isNullOrEmpty()) {
                    publish(visible.copy(refreshing = false, attemptedAt = clock(),
                        failureCode = result.exceptionOrNull().homeCode,
                        issue = result.exceptionOrNull()?.sceneIssue() ?: SceneIssue.Retry))
                    return@begin
                }
                val changed = fresh != visible.modes
                visible = HomeScenes(fresh, attemptedAt = clock())
                publish(visible)
                if (cache != null && changed) withContext(Dispatchers.IO) { cache.save(home, fresh) }
            } catch (cancelled: CancellationException) {
                if (valid() && visible.refreshing) publish(visible.copy(refreshing = false))
                throw cancelled
            }
        }
    }
}
