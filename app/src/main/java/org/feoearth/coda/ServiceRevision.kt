// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Reusing presentation data is safe only across a pure binding edit. Never treat an
 * installation, login, network grant or ownership transition as a service refresh. */
internal data class ServiceRevision(
    val previous: String, val current: String, val affected: Boolean,
)

internal fun serviceRevisions(before: List<PluginRecord>, after: List<PluginRecord>): Map<MusicProvider, ServiceRevision> = buildMap {
    for (next in after) {
        val old = before.firstOrNull { it.installation == next.installation } ?: continue
        if (old.services == next.services || old.revision + 1 != next.revision ||
            old.copy(services = next.services, revision = next.revision) != next) continue
        val changed = next.manifest.services.filter { old.services[it.id] != next.services[it.id] }
        val prefix = "${next.installation}:${next.digest}:"
        for (source in next.manifest.sources) {
            if (!next.owns(source.id)) continue
            put(MusicProvider.of(source.id), ServiceRevision(prefix + old.revision, prefix + next.revision,
                changed.any { it.source == source.id }))
        }
    }
}
