// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class HomeRegion(val label: String, val id: Int) {
    All("全部", 0), Chinese("华语", 7), Western("欧美", 96), Japanese("日本", 8), Korean("韩国", 16),
}

/** The feed key the aggregate home and its detail page read for the selected Netease region. */
internal fun aggregateRegionFeed(region: HomeRegion): DiscoveryFeed =
    if (region == HomeRegion.All) DiscoveryFeed.Regional else DiscoveryFeed.RegionalSelection

internal suspend fun detailsFor(entry: CatalogEntry): CollectionDetails = withContext(Dispatchers.IO) {
    entry.provider.requirePlatform().details(entry)
}
