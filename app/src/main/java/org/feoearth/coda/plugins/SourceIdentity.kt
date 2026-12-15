// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.Locale

private val validSource = Regex("[a-z0-9._-]{1,64}")

@JvmInline
internal value class SourceId(val value: String) {
    init { require(value.matches(validSource)) }
}

internal data class ContentIdentity(val source: SourceId, val kind: String, val remoteId: String)

/**
 * Identity survives removing a package. The case-sensitive name is the original
 * Android serialization of the five legacy providers. New ids stay lowercase.
 * An ordinal is only a display tie breaker, never part of a persisted id.
 */
class MusicProvider private constructor(
    val name: String,
    private val title: String,
    val ordinal: Int,
) : java.io.Serializable {
    val sourceId = name.lowercase(Locale.ROOT)
    val label get() = directory.labels[sourceId] ?: title
    override fun toString() = name
    override fun equals(other: Any?) = other is MusicProvider && other.sourceId == sourceId
    override fun hashCode() = sourceId.hashCode()
    private fun readResolve(): Any = of(sourceId)

    companion object {
        // Computed by ObjectStreamClass on the pre-retirement class.
        private const val serialVersionUID = 1760388971215944911L
        val Netease = MusicProvider("Netease", "网易云音乐", 0)
        val QQ = MusicProvider("QQ", "QQ 音乐", 1)
        val Kugou = MusicProvider("Kugou", "酷狗音乐", 2)
        val Qishui = MusicProvider("Qishui", "汽水音乐", 3)
        val Bodian = MusicProvider("Bodian", "波点音乐", 4)
        internal val legacyIds = listOf(Netease, QQ, Kugou, Qishui, Bodian)
        private data class Directory(val labels: Map<String, String>, val visible: List<MusicProvider>)
        @Volatile private var directory = Directory(emptyMap(), emptyList())
        val entries: List<MusicProvider> get() = directory.visible

        internal fun publish(sources: Map<String, String>) {
            directory = Directory(sources.toMap(), sources.keys.map(::of))
        }
        fun of(sourceId: String): MusicProvider {
            legacyIds.firstOrNull { it.sourceId == sourceId }?.let { return it }
            require(sourceId.matches(validSource))
            return MusicProvider(sourceId, sourceId, legacyIds.size)
        }
        fun decode(name: String?): MusicProvider? = name?.lowercase(Locale.ROOT)
            ?.takeIf { it.matches(validSource) }?.let(::of)
        fun valueOf(name: String) = requireNotNull(decode(name))
        fun values() = entries.toTypedArray()
    }
}

internal fun legacyTrackProvider(id: String): MusicProvider? = when {
    id.isNotEmpty() && id.all { it in '0'..'9' } && id.any { it != '0' } -> MusicProvider.Netease
    ':' in id && id.substringBefore(':') !in setOf("local", "collection", "file", "content", "media", "http", "https") ->
        MusicProvider.decode(id.substringBefore(':'))
    else -> null
}

internal fun sourceTrackId(sourceId: String, remoteId: String, cloud: Boolean = false): String {
    SourceId(sourceId)
    require(remoteId.isNotEmpty())
    return when {
        cloud -> "cloud/$sourceId:$remoteId"
        sourceId == "netease" && remoteId.all { it in '0'..'9' } -> remoteId
        else -> "$sourceId:$remoteId"
    }
}

internal val Track.sourceKey: SourceId get() = SourceId(playbackProvider?.sourceId ?: if (localUri != null) "local" else "unknown")
internal val Track.remoteKey: String get() = remoteId ?: id.substringAfter(':')
internal val Track.contentIdentity get() = ContentIdentity(sourceKey, if (privateCloud) "cloud" else "song", remoteKey)

internal interface PlatformAdapter {
    val id: SourceId
    fun supports(capability: PlatformCapability): Boolean = PluginHub.supports(MusicProvider.of(id.value), capability)
}

internal class PlaceholderPlatformAdapter(override val id: SourceId) : PlatformAdapter {
    override fun supports(capability: PlatformCapability) = false
}

internal object PlatformRegistry {
    fun adapter(provider: MusicProvider): PlatformAdapter =
        if (PluginHub.isScript(provider)) ScriptPlatformAdapter(provider)
        else PlaceholderPlatformAdapter(SourceId(provider.sourceId))
}
