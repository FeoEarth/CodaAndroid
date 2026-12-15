// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

internal data class LocalPlaylistTargets(
    val page: LocalPage,
    val occurrences: Map<String, Int>,
)

internal sealed interface LocalPlaylistEdit {
    data class Create(val name: String) : LocalPlaylistEdit
    data class Membership(val playlist: String, val include: Boolean, val observedCount: Int) : LocalPlaylistEdit
}

private fun LocalMusicIndex.hasPlaylistSong(id: String): Boolean =
    readableDatabase.value("SELECT id FROM songs WHERE id=? AND hidden=0 AND retired=0", id) != null

/** Read only the displayed page. A CUE track's stable song ID is distinct from the shared file URI. */
internal fun LocalMusicIndex.playlistTargets(id: String, search: String, pageNumber: Int): LocalPlaylistTargets? {
    if (!hasPlaylistSong(id)) return null
    val page = page(LocalQuery(LocalShelf.Playlists, search = search), pageNumber * 10, 10)
    val keys = page.groups.map(LocalGroup::key)
    if (keys.isEmpty()) return LocalPlaylistTargets(page, emptyMap())
    val sql = "SELECT pid,COUNT(*) FROM members WHERE pid IN (${keys.joinToString { "?" }}) AND song=? GROUP BY pid"
    val counts = readableDatabase.rawQuery(sql, (keys + id).toTypedArray()).use { rows ->
        buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getInt(1)) }
    }
    return LocalPlaylistTargets(page, counts)
}

/** The original playlist format allows repeated entries imported from M3U. Do not collapse those
 * on add, or silently remove more than the number of occurrences the user saw. */
internal fun LocalMusicIndex.editPlaylistTarget(id: String, edit: LocalPlaylistEdit) {
    writableDatabase.atomic {
        check(hasPlaylistSong(id))
        when (edit) {
            is LocalPlaylistEdit.Create -> createPlaylist(edit.name, listOf(id))
            is LocalPlaylistEdit.Membership -> {
                val pid = edit.playlist
                check(value("SELECT pid FROM playlists WHERE pid=?", pid) != null)
                val count = first("SELECT COUNT(*) FROM members WHERE pid=? AND song=?", pid, id) { it.getInt(0) }!!
                when {
                    edit.include && count == 0 -> addMember(pid, id)
                    !edit.include && count > 0 -> {
                        check(edit.observedCount == count)
                        check(delete("members", "pid=? AND song=?", arrayOf(pid, id)) == count)
                    }
                }
            }
        }
        Unit
    }
}
