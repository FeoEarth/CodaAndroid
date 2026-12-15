// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LxSourcePersistenceTest {
    @Test fun failedMarkerBeforeFirstTurnCannotStrandSourceLoading() {
        val entered = CountDownLatch(1)
        val loads = AtomicInteger()
        val app = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                if (name != "audio-sources") return real
                return object : SharedPreferences by real {
                    override fun edit(): SharedPreferences.Editor {
                        val next = real.edit()
                        return object : SharedPreferences.Editor by next {
                            private var marking = false
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                                if (key == "lx-attempts" && !values.isNullOrEmpty()) marking = true
                                next.putStringSet(key, values)
                                return this
                            }
                            override fun commit(): Boolean {
                                if (!marking) return next.commit()
                                entered.countDown()
                                return false
                            }
                        }
                    }
                }
            }
        }
        val source = LxSource.obtain(app, LxRuntimePool {
            object : LxLink {
                override var alive = true
                override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
                    check(operation == "load")
                    loads.incrementAndGet()
                    return LxEvents().apply {
                        append("touch", "")
                        append("inited", """{"sources":{"wy":{"actions":["musicUrl"],"qualitys":["128k"]}}}""")
                    }.encode()
                }
                override fun close() { alive = false }
            }
        })
        source.importData("/* @name MarkerFixture */\nlx.send(lx.EVENT_NAMES.inited, {sources:{}})")
        val id = source.sources.value.last().id
        try {
            source.grantOrigins(id, listOf("https://fixture.invalid"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (source.statuses.value[id] == SourceStatus.Loading && System.nanoTime() < end) Thread.sleep(5)
            assertEquals("loads=${loads.get()}", SourceStatus.Ready, source.statuses.value[id])
            assertEquals(1, loads.get())
            assertEquals(listOf("128k"), source.find(id)?.capabilities?.get("wy"))
            assertFalse(source.isIsolated(id))
        } finally {
            source.remove(id)
        }
    }
}
