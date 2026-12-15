// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*

internal enum class Change(val label: String) {
    Add("待加入"), Present("已有"), Duplicate("重复"), Review("待核对"), Missing("未匹配"),
    Unavailable("无可用元数据"), Skipped("已跳过"), Removed("目标已移除"), Uncertain("写入未确认"),
}

internal data class TransferRow(
    val song: Track,
    val key: String,
    val match: Resolution,
    val change: Change = Change.Review,
)

internal data class TransferPlan(
    val route: TransferRoute,
    val source: CatalogEntry,
    val destination: CatalogEntry?,
    val name: String,
    val baseline: Link,
    val existing: List<Track>,
    val rows: List<TransferRow>,
    val retry: Boolean = false,
    val restore: Boolean = false,
) {
    val additions = rows.mapNotNull { if (it.change == Change.Add) it.match.choice else null }
    val counts = rows.groupingBy { it.change }.eachCount()
    val breakdown = Change.entries.mapNotNull { change ->
        counts[change]?.let { "${change.label} $it" }
    }.joinToString(" · ").ifEmpty { "空歌单" }

    val newList get() = destination == null
    val canRetry = counts.containsKey(Change.Uncertain) || retry
    val canRestore = counts.containsKey(Change.Removed) || restore
    val prepend get() = !route.append
    val orderNote: String
        get() = when {
            newList && additions.isEmpty() -> "没有待加入的歌曲，不创建空歌单"
            existing.isEmpty() -> "按来源顺序加入"
            additions.isEmpty() -> "保留目标原有 ${existing.size} 首及顺序"
            else -> "新增歌曲按来源顺序放在${if (prepend) "开头" else "末尾"}，保持目标原有 ${existing.size} 首的相对顺序"
        }

    fun projected(): List<Track> = if (prepend) additions + existing else existing + additions

    /** Every input position has one outcome, including repeated and unavailable rows. */
    fun diff(): TransferPlan {
        val target = RecordingIndex(existing)
        val planned = RecordingIndex()
        val sources = hashSetOf<String>()
        val sameList = destination != null && destination.id == baseline.targetId
        return copy(rows = rows.map { row ->
            val choice = row.match.choice
            val change = when {
                !sources.add(row.song.id) -> Change.Duplicate
                row.song.title.isBlank() -> Change.Unavailable
                row.match.skip -> Change.Skipped
                choice == null -> if (row.match.suggestions.isEmpty()) Change.Missing else Change.Review
                choice in planned -> Change.Duplicate
                choice in target -> Change.Present
                sameList && choice.id in baseline.pending && !retry -> Change.Uncertain
                sameList && choice.id in baseline.confirmed && !restore -> Change.Removed
                else -> Change.Add
            }
            if (choice != null && change != Change.Duplicate) planned.add(choice)
            row.copy(change = change)
        })
    }
}

internal data class TransferCatalog(
    val route: TransferRoute,
    val sources: List<CatalogEntry>,
    val destinations: List<CatalogEntry>,
    val links: Map<Long, Link>,
    val selected: Map<Long, Long?>,
)

internal data class TransferPreview(val route: TransferRoute, val plans: List<TransferPlan>) {
    val total = plans.sumOf { it.additions.size }
    val newLists = plans.count { it.newList && it.additions.isNotEmpty() }
    val canSave = plans.any { it.destination != null && it.baseline.targetId != it.destination.id }
    val skipped = plans.sumOf { it.rows.size - it.additions.size - (it.counts[Change.Present] ?: 0) }

    fun replace(plan: TransferPlan) = copy(plans = plans.map { if (it.source.id == plan.source.id) plan else it })
}

internal data class PlaylistResult(
    val sourceId: Long,
    val targetId: Long?,
    val added: Set<String>,
    val problem: String? = null,
) {
    fun summary(plan: TransferPlan): String {
        val existing = plan.counts[Change.Present] ?: 0
        val other = plan.rows.size - plan.additions.size - existing
        val remaining = plan.additions.size - added.size
        return "已核实新增 ${added.size} · 已有 $existing · 跳过 $other · 未完成 $remaining" +
            if (problem == null) "" else "\n$problem"
    }
}

internal data class TransferReport(val results: List<PlaylistResult>) {
    val added = results.sumOf { it.added.size }
    val problem = results.firstNotNullOfOrNull { it.problem }
}
