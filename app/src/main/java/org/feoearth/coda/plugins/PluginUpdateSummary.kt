// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A matching id from another publisher is not an update for this installation. */
internal fun PluginRecord.acceptsLinkedUpdate(entry: PluginIndexEntry): Boolean =
    indexUrl != null && entry.indexUrl == indexUrl && entry.id == id && entry.compatible &&
        isNewerPluginVersion(entry.version, manifest.version)

internal fun PluginRecord.hasLinkedUpdate(entries: List<PluginIndexEntry>): Boolean =
    entries.any(this::acceptsLinkedUpdate)

/** Badges only reflect local subscriptions and explicit checks, never a network probe. */
@Composable
internal fun rememberPluginUpdates(installed: List<PluginRecord>): State<Set<String>> =
    produceState(emptySet(), installed) {
        value = emptySet()
        if (installed.isEmpty()) return@produceState
        value = withContext(Dispatchers.IO) {
            try {
                val packages = PluginHub.packages
                val indexes = if (installed.any { it.indexUrl != null }) packages.indexes().associateBy { it.url }
                    else emptyMap()
                installed.filter { record ->
                    packages.hasManifestUpdate(record) || record.hasLinkedUpdate(indexes[record.indexUrl]?.entries.orEmpty())
                }.mapTo(mutableSetOf()) { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The import page reports an unreadable subscription. Do not block access to settings.
                emptySet()
            }
        }
    }
