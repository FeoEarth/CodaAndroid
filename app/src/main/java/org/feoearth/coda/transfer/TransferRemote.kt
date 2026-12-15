// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** Deliberately no delete, replace, rename, reorder or subscription operation. */
internal interface TransferRemote {
    val route: TransferRoute
    fun checkActive()
    fun verify()
    fun playlists(provider: MusicProvider): List<CatalogEntry>
    fun read(entry: CatalogEntry): List<Track>
    fun positions(entry: CatalogEntry): List<String> = read(entry).map(Track::id)
    fun search(query: String): List<Track>
    fun createPrivate(name: String): Long
    fun add(entry: CatalogEntry, tracks: List<Track>)
}

internal class TransferProblem(message: String) : IOException(message)

internal fun transferMessage(error: Exception): String = when {
    error is TransferProblem ->
        error.message.orEmpty()
    error is PluginFailure -> pluginProblem(error)
    error.rateLimited() -> "平台限制了请求，请稍后重新预览"
    else -> "操作未确认。请检查网络和账号授权，重新预览后再试"
}

private fun Exception.rateLimited() = this is MusicRateLimit || this is PluginFailure && code == "rate-limit"

/** Shared between page instances. Called on interruptible IO, including inside paginated readers. */
internal class TransferPacer(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    private val next = mutableMapOf<MusicProvider, Long>()
    private val cooldown = mutableMapOf<MusicProvider, Long>()

    @Synchronized
    fun await(provider: MusicProvider, write: Boolean = false) {
        val now = clock()
        if ((cooldown[provider] ?: Long.MIN_VALUE) > now) throw TransferProblem("平台请求冷却中，请稍后重试")
        val remaining = (next[provider] ?: now) - now
        if (remaining > 0) sleep(remaining)
        next[provider] = clock() + if (write) 1500 else 700
    }

    @Synchronized
    fun limit(provider: MusicProvider, waitMs: Long = 60_000) {
        val now = clock()
        val until = if (now > Long.MAX_VALUE - waitMs) Long.MAX_VALUE else now + waitMs
        cooldown[provider] = maxOf(until, cooldown[provider] ?: now)
    }
}

internal class PlatformTransferRemote(
    override val route: TransferRoute,
    private val accounts: MusicAccounts,
    private val libraryBusy: () -> Boolean,
) : TransferRemote {
    private val source = route.source.provider
    private val target = route.target.provider
    private val generations = listOf(source, target).associateWith(accounts::generation)
    private val adapters = generations.keys.associateWith { it.requirePlatform() }
    private fun script(provider: MusicProvider) = adapters.getValue(provider)

    override fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (accounts.busy || libraryBusy()) throw TransferProblem("账号或曲库正在更新，请稍后重试")
        for (context in listOf(route.source, route.target)) {
            val provider = context.provider
            if (PluginHub.revision(provider) != route.revisions[provider] || accounts.requestContext(provider) != context ||
                accounts.generation(provider) != generations[provider]) {
                throw TransferProblem("平台、账号或授权已变化，请重新选择账号")
            }
            if (PluginHub.accountId(provider) != context.accountID) throw TransferProblem("插件账号已变化，请重新选择账号")
        }
    }

    private fun before(provider: MusicProvider, write: Boolean = false) {
        checkActive()
        pacer.await(provider, write)
        checkActive()
    }

    private inline fun <T> request(provider: MusicProvider, operation: () -> T): T {
        checkActive()
        try {
            return operation().also { checkActive() }
        } catch (error: Exception) {
            if (error.rateLimited()) pacer.limit(provider, (error as? MusicRateLimit)?.waitMs ?: 60_000)
            throw error
        }
    }

    override fun verify() {
        checkActive()
        for (provider in generations.keys) request(provider) {
            before(provider)
            val valid = script(provider).let { adapter ->
                if (!canTransfer(provider == target, adapter::has)) throw TransferProblem("${provider.label}未提供迁移所需功能或尚未授权")
                adapter.call("auth@1", "validate") == "valid"
            }
            if (!valid) throw TransferProblem("${provider.label}账号验证失败，请检查登录状态")
        }
    }

    override fun playlists(provider: MusicProvider) = request(provider) {
        val playlists = script(provider).let { adapter ->
            before(provider)
            adapter.library(CatalogKind.Playlists)
        }
        playlists.filter { it.provider == provider && it.kind == CatalogKind.Playlists && !it.isChart &&
            (provider != target || it.writable) }
    }

    override fun read(entry: CatalogEntry): List<Track> = request(entry.provider) {
        val provider = entry.provider
        before(provider)
        script(provider).details(entry).tracks
    }

    override fun search(query: String): List<Track> = request(target) {
        before(target)
        val result = script(target).search(query, CatalogKind.Songs, 20, 0)
        result.tracks.take(20)
    }

    override fun createPrivate(name: String): Long = request(target) {
        script(target).let { adapter ->
            before(target, write = true)
            val item = adapter.call("mutations@1", "createPlaylist", name, true) as? JSONObject
                ?: throw TransferProblem("未收到新歌单编号，请在目标平台核对")
            return@request item.scriptEntry(target, CatalogKind.Playlists).id
        }
    }

    override fun add(entry: CatalogEntry, tracks: List<Track>) = request(target) {
        require(entry.writable && entry.provider == target && tracks.isNotEmpty() && tracks.all { it.validTarget(target) })
        script(target).let { adapter ->
            // The journal stores only catalog ids and display metadata. Resolve song data with
            // the same destination adapter, never with the source account or a native service.
            val songs = if (adapter.has("songs@1", "getSongs")) {
                before(target)
                adapter.songs(tracks)
            } else tracks
            require(songs.map(Track::id) == tracks.map(Track::id) && songs.all { it.validTarget(target) })
            before(target, write = true)
            adapter.call("mutations@1", "updatePlaylistTracks", entry.scriptItem(), JSONArray(songs.map(Track::scriptSong)), true)
            return@request
        }
    }

    private companion object { val pacer = TransferPacer() }
}
