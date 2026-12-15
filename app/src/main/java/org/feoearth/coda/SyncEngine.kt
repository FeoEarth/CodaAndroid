// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import java.util.concurrent.CancellationException

internal val SyncDomain.label get() = when (this) {
    SyncDomain.Playback -> R.string.device_sync_playback
    SyncDomain.Preferences -> R.string.device_sync_preferences
    SyncDomain.Accounts -> R.string.device_sync_accounts
    SyncDomain.Plugins -> R.string.device_sync_plugins
    SyncDomain.Listening -> R.string.device_sync_listening
}

internal data class SyncRound(
    val devices: List<SyncDevice>, val offers: List<PlaybackOffer>, val failures: List<SyncDomain>,
)

private class Publication(private val files: SyncRepository) : SyncFiles by files {
    override fun records(domain: SyncDomain) = listOfNotNull(files.ownRecord(domain))
    override fun listeningNames() = files.listeningNames().filter { it == "listening-$deviceID.json" }
}

/** Each domain has its own merge boundary. Never turn a missing remote file into a deletion. */
internal class SyncEngine(private val app: Context, private val store: PlaybackSync) {
    private val prefs = app.getSharedPreferences("coda", 0)
    private val plugins by lazy { SyncCollections(app, SyncDomain.Plugins, PluginSyncSource(app)) }
    private val accounts by lazy { SyncCollections(app, SyncDomain.Accounts, AccountSyncSource(app)) }
    private val listening by lazy { ListeningSync(app) }

    fun run(domains: Set<SyncDomain>, account: Long?, empty: Boolean, ready: Boolean,
        manual: Boolean, upload: Boolean, active: () -> Boolean): SyncRound = store.access(active) { repository ->
        val failed = mutableListOf<SyncDomain>()
        val files = if (upload) Publication(repository) else repository
        var offers = emptyList<PlaybackOffer>()
        for (domain in SyncDomain.entries) {
            val key = "withdraw-" + domain.file
            val withdrawing = domain !in domains
            if (withdrawing && !prefs.getBoolean(key, false)) continue
            if (domain == SyncDomain.Plugins || domain == SyncDomain.Accounts) {
                if (!RuntimeSafety.mode.extensions || !ready) continue
            }
            files.checkActive()
            try {
                when (domain) {
                    SyncDomain.Playback -> {
                        if (!withdrawing && !upload) offers = repository.playbackOffers(account)
                        if (withdrawing || ready && (empty || account == null)) {
                            val local = repository.ownRecord(domain)
                            if (local?.optJSONObject("payload") != null) files.publish(domain, null)
                        }
                    }
                    SyncDomain.Preferences -> if (!withdrawing) SyncPreferenceMerge(app).synchronize(files, upload)
                    SyncDomain.Plugins, SyncDomain.Accounts -> {
                        val collection = if (domain == SyncDomain.Plugins) plugins else accounts
                        if (withdrawing) collection.withdraw(files)
                        else collection.synchronize(files, manual)
                    }
                    SyncDomain.Listening -> if (withdrawing) repository.withdrawListening()
                        else listening.synchronize(files, upload)
                }
                if (withdrawing) prefs.edit().remove(key).apply()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is ICloudException || error is SecurityException) throw error
                failed += domain
                CodaLogger.event(LogModule.SYNC, "sync.failed." + domain.file, LogLevel.WARN)
            }
        }
        SyncRound(repository.devices, offers, failed)
    }
}
