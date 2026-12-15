// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/**
 * Pure-JVM, lock-light LRU cache safe in both Android runtime and unmocked JVM unit tests
 * (unlike android.util.LruCache, which throws NotMocked in unit tests).
 */
internal class FastLruCache<K : Any, V : Any>(private val maxEntries: Int) {
    private val map = object : LinkedHashMap<K, V>(minOf(maxEntries, 64), 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
    }

    @Synchronized
    operator fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        map[key] = value
    }

    operator fun set(key: K, value: V) = put(key, value)

    inline fun getOrPut(key: K, compute: () -> V): V {
        get(key)?.let { return it }
        val computed = compute()
        put(key, computed)
        return computed
    }

    @Synchronized
    fun remove(key: K): V? = map.remove(key)

    @Synchronized
    fun clear() = map.clear()
}
