// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

internal data class SearchKeyword(val text: String, val collection: CatalogEntry? = null, val track: Track? = null)

internal object SearchKeywords {
    fun sources(
        order: List<MusicProvider>, scope: MusicProvider?,
        supports: (MusicProvider) -> Boolean = { MusicPlatformCapabilities.supports(it, PlatformCapability.Suggestions) },
    ) = order.filter { (scope == null || it == scope) && supports(it) }

    fun load(provider: MusicProvider, keyword: String): List<SearchKeyword> {
        val query = keyword.trim()
        if (query.length > 150) return emptyList()
        val words = provider.requirePlatform().suggestions(query)
        return select(words, query)
    }

    /** Round-robin across platforms so one source cannot crowd out the others. */
    fun merge(groups: List<List<SearchKeyword>>): List<SearchKeyword> {
        val max = groups.maxOfOrNull { it.size } ?: return emptyList()
        val out = ArrayList<SearchKeyword>(8)
        val seen = HashSet<String>()
        for (rank in 0 until max) {
            for (group in groups) {
                val word = group.getOrNull(rank) ?: continue
                if (seen.add(word.text)) out += word
                if (out.size == 8) return out
            }
        }
        return out
    }

    fun select(words: List<SearchKeyword>, query: String): List<SearchKeyword> = words.asSequence()
        .map { it.copy(text = it.text.safeDisplayText().orEmpty()) }
        .filter { it.text.isNotEmpty() && (it.text != query || it.collection != null || it.track != null) }
        .distinctBy(SearchKeyword::text)
        .take(8)
        .toList()
}
