// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Kill a real child JVM while QuickJS is executing. Host pipes substitute for
 * Android Binder here. LxBinderRecoveryTest covers the Binder lifetime separately.
 */
class LxProcessRecoveryTest {
    object Child {
        @JvmStatic fun main(args: Array<String>) {
            val input = DataInputStream(System.`in`)
            val output = DataOutputStream(System.out)
            LxWorker(File("src/main/assets/lx-host.js").readBytes()).use { worker ->
                while (true) {
                    val op = try { input.readUTF() } catch (_: EOFException) { break }
                    val meta = input.readUTF()
                    val data = ByteArray(input.readInt()).also(input::readFully)
                    if (op == "call" && JSONObject(String(data)).getJSONObject("info")
                            .getJSONObject("musicInfo").optBoolean("hold")) {
                        // Wait for an actual JNI frame before authorizing the parent to kill us.
                        val owner = Thread.currentThread()
                        Thread {
                            while (owner.stackTrace.none { it.isNativeMethod && it.methodName == "nativeRun" }) {
                                Thread.sleep(1)
                            }
                            output.writeInt(-1)
                            output.flush()
                        }.apply { isDaemon = true }.start()
                    }
                    val reply = worker.execute(op, meta, data, System.nanoTime() + TimeUnit.SECONDS.toNanos(10))
                    output.writeInt(reply.size)
                    output.write(reply)
                    output.flush()
                }
            }
        }
    }

    private class ChildLink(val onDeath: () -> Unit) : LxLink {
        private val classpath = listOf(Child::class.java, LxWorker::class.java, Unit::class.java, JSONObject::class.java)
            .map { File(requireNotNull(it.protectionDomain).codeSource.location.toURI()).absolutePath }
            .distinct().joinToString(File.pathSeparator)
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").absolutePath, "-Xcheck:jni",
            "-Dcoda.quickjs.library=" + System.getProperty("coda.quickjs.library"),
            "-cp", classpath, Child::class.java.name,
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val output = DataOutputStream(process.outputStream)
        private val input = DataInputStream(process.inputStream)
        override val alive: Boolean get() = process.isAlive
        val calling = CountDownLatch(1)

        override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
            output.writeUTF(operation)
            output.writeUTF(metadata)
            output.writeInt(payload.size)
            output.write(payload)
            output.flush()
            return try {
                var length = input.readInt()
                if (length == -1) {
                    calling.countDown()
                    length = input.readInt()
                }
                check(length in 0..LxIpc.MAX_REPLY)
                ByteArray(length).also(input::readFully)
            } catch (_: java.io.IOException) {
                onDeath()
                throw LxDisconnected()
            }
        }

        override fun close() {
            output.close()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            input.close()
        }
    }

    @Test fun killingWorkerDuringExecutionLeavesPlayerAndSubsequentSessionsAlive() {
        val children = mutableListOf<ChildLink>()
        val pool = LxRuntimePool { death -> ChildLink(death).also { children.add(it) } }
        val executor = Executors.newSingleThreadExecutor()
        val script = """
            lx.on(lx.EVENT_NAMES.request, ({info}) => {
              if (info.musicInfo.hold) { while (true) {} }
              return 'https://example.org/' + info.musicInfo.id
            })
            lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
        """.trimIndent()
        try {
            LxScriptHost(pool).use { host ->
                assertNull(host.load(script, JSONObject()).failure)
                val pending = executor.submit<Throwable?> {
                    runCatching { host.musicUrl("wy", "128k", JSONObject().put("hold", true)) }.exceptionOrNull()
                }
                val child = children.single()
                assertTrue(child.calling.await(3, TimeUnit.SECONDS))
                child.process.destroyForcibly()
                assertTrue(pending.get(3, TimeUnit.SECONDS) is LxDisconnected)
                assertTrue(host.broken)
            }
            LxScriptHost(pool).use { host ->
                assertNull(host.load(script, JSONObject()).failure)
                assertEquals("https://example.org/fresh",
                    host.musicUrl("wy", "128k", JSONObject().put("id", "fresh")))
            }
            assertEquals(2, children.size)
            assertTrue(children.none { it.alive })
        } finally {
            children.filter { it.alive }.forEach { it.process.destroyForcibly() }
            executor.shutdownNow()
        }
    }
}
