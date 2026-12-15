// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** One library mutation at a time. The operation belongs to the account, not to
 * the lifetime of the sheet that started it. Never replay a failed mutation. */
internal class LibraryWriter(
    private val scope: CoroutineScope,
    private val current: (LibrarySession) -> Boolean,
) {
    private data class Write(val provider: MusicProvider, val task: Job, val subscription: CatalogEntry?)
    private var active: Write? by mutableStateOf(null)
    fun pending(entry: CatalogEntry) = active?.subscription?.matches(entry) == true
    val busy get() = active != null

    fun invalidate(provider: MusicProvider) {
        if (active?.provider == provider) {
            val retired = active
            active = null
            retired?.task?.cancel()
        }
    }

    suspend fun execute(stamp: LibrarySession?, subscription: CatalogEntry? = null, action: suspend (LibrarySession) -> FavoriteResult): FavoriteResult {
        val expired = FavoriteResult(false, "账号或插件已变更，请重新打开收藏面板")
        if (stamp == null || !current(stamp)) return expired
        if (busy) return FavoriteResult(false, "正在更新曲库，请稍候")
        val task = scope.async(CodaLogger.context(), start = CoroutineStart.LAZY) {
            try {
                if (!current(stamp)) return@async expired
                action(stamp).takeIf { current(stamp) } ?: expired
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!current(stamp)) expired else FavoriteResult(false, when ((failure as? PluginFailure)?.code) {
                    "auth-required" -> "登录已过期，请重新登录"
                    "permission-denied" -> "请检查插件权限"
                    "unsupported", "read-only" -> "该来源不支持这项操作"
                    "network" -> "网络连接失败，请检查网络后重试"
                    "invalid-response" -> "平台未确认操作，请刷新后重试"
                    "timeout" -> "操作超时，请刷新确认结果"
                    else -> "未能确认曲库更新，请刷新后重试"
                })
            } finally {
                if (active?.task === coroutineContext[Job]) active = null
            }
        }
        active = Write(stamp.provider, task, subscription)
        return try { task.await() } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            expired
        }
    }

    suspend fun <T> invoke(stamp: LibrarySession, member: String, call: (ScriptPlatformAdapter) -> T): T {
        val adapter = stamp.provider.requirePlatform()
        check(current(stamp) && adapter.revision == stamp.revision)
        if (!adapter.has("mutations@1", member)) throw PluginFailure("unsupported", "插件不支持此操作")
        val result = pluginAction(stamp.provider.pluginManifest(), PluginStage.Library, "mutations@1.$member") {
            runInterruptible(Dispatchers.IO) { call(adapter) }
        }
        check(current(stamp))
        return result
    }
}
