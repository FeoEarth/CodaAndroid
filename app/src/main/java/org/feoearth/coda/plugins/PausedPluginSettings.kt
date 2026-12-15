// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import java.io.File
import org.json.JSONObject

/** The running lifecycle is the exclusive writer in normal and graphics modes. In full
 * recovery there is no lifecycle. Edit its encrypted pointer without publishing sources,
 * opening a session, probing WebView or loading executable code. */
internal object PausedPluginSettings {
    private fun store(context: Context): PluginPersistence {
        check(!RuntimeSafety.mode.extensions && !RuntimeSafety.pendingRecovery)
        return PluginPersistence(File(context.noBackupFilesDir, "coda-v1"), PluginCipher())
    }

    @Synchronized fun read(context: Context) = store(context).load()

    @Synchronized fun save(context: Context, snapshot: PluginRecord, grants: PluginGrants, enabled: Boolean): List<PluginRecord> {
        val store = store(context)
        val records = store.load()
        val live = records.single { it.id == snapshot.id }
        val reviewed = live.withReviewedGrants(snapshot, grants)
        val next = when {
            enabled == live.enabled -> reviewed
            !enabled -> reviewed.copy(enabled = false).restrictServiceGrants()
            else -> {
                // A new package, an untested upgrade or an ownership change must go
                // through normal activation and rollback. Only resume a known installation.
                require(live.canResumeOffline(records))
                val manifest = PluginPackages(File(context.noBackupFilesDir, "coda-v1"))
                    .verify(live.id, live.digest, live.signedBy)
                grants.validate(manifest)
                reviewed.copy(enabled = true)
            }
        }
        if (next == live) return records
        val result = records.map { if (it.id == live.id) next.copy(revision = live.revision + 1) else it }
        store.commit(result)
        return result
    }
}

internal fun PluginRecord.canResumeOffline(records: List<PluginRecord>) =
    approved && previous == null && modes.values.any { it != SourceMode.Disabled } &&
        modes.activeOwners(records).values.all { it.plugin == id } &&
        modes.all { (key, mode) -> mode == SourceMode.Disabled || JSONObject(registration).optJSONObject(key) != null }
