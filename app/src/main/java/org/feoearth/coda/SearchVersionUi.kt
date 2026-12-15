package org.feoearth.coda

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SearchCollectionCard(
    entry: CatalogEntry, modifier: Modifier, search: AggregateSearch, result: CatalogSearchResult, aggregate: Boolean,
    open: (CatalogEntry) -> Unit,
) {
    val menu = rememberCodaMenuState(entry.searchKey())
    val providers = if (entry.kind == CatalogKind.Albums || entry.kind == CatalogKind.Artists)
        detailPlatforms(entry, search.platforms) else emptyList()
    val supported = providers.size > 1
    val known = result.collectionVersions[entry.searchKey()].orEmpty().ifEmpty { listOf(entry) }
    val badge: (@Composable () -> Unit)? = if (aggregate && entry.kind == CatalogKind.Playlists) {
        {
            val colors = MaterialTheme.colorScheme
            Row(Modifier.padding(6.dp).background(colors.surface, RoundedCornerShape(4.dp))
                .padding(horizontal = 5.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(PlatformMarks[entry.provider], null, Modifier.size(12.dp),
                    tint = platformTint(entry.provider, colors.onSurface))
                Text(entry.provider.shortLabel, color = colors.onSurface, fontSize = 10.sp, maxLines = 1)
            }
        }
    } else null
    Box(modifier) {
        CatalogCoverCard(entry, Modifier.fillMaxWidth(), open, subtitle = when (entry.kind) {
            CatalogKind.Albums -> entry.subtitle
            CatalogKind.Playlists -> entry.songCountLabel
            else -> null
        },
            reserveTitleSpace = true, reserveSubtitleSpace = entry.kind == CatalogKind.Albums,
            versions = badge, showVersions = if (supported) ({ menu.open() }) else null)
        if (supported) CodaMenu(menu, "切换平台") {
            CollectionPlatformOptions(providers, search, entry, known = known) {
                menu.dismiss()
                open(it)
            }
        }
    }
}
