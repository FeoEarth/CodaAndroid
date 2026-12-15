// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.os.Binder
import android.os.IInterface
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.util.function.Consumer

/** Let the real API 35 MediaController read from the token instead of ShadowMediaController's fields. */
@Implements(MediaController::class)
class PlatformController

/**
 * Robolectric has no system_server. Bridge just the framework ISession/ISessionController IPC.
 * Both compat clients, the service Binder, framework callback, Media3 and ExoPlayer run unchanged.
 * No app callbacks, synthetic metadata, playback state or acceptance decisions here.
 */
internal class LegacySessionRelay(private val uid: Int) {
    private fun endpoint(name: String, call: (String, Array<out Any?>) -> Any?): Any {
        val type = Class.forName("android.media.session.$name")
        val binder = Binder()
        val instance = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.first()
                else -> call(method.name, args.orEmpty()) ?: when (method.returnType) {
                    Boolean::class.java -> false
                    Int::class.java -> 0
                    Long::class.java -> 0L
                    else -> null
                }
            }
        }
        binder.attachInterface(instance as IInterface, type.name)
        return instance
    }

    fun install(context: Context) {
        val manager = context.getSystemService(MediaSessionManager::class.java)
        ReflectionHelpers.setField(manager, "mService", endpoint("ISessionManager") { method, args ->
            if (method == "createSession") session(requireNotNull(args[1])) else null
        })
    }

    private fun session(callback: Any): Any {
        var metadata: Any? = null
        var playback: Any? = null
        var queue: Any? = null
        val controller = endpoint("ISessionController") { name, args ->
            when (name) {
                "getMetadata" -> metadata
                "getPlaybackState" -> playback
                "getQueue" -> queue
                "playFromMediaId", "prepareFromSearch", "playFromSearch", "play", "pause", "seekTo", "skipToQueueItem" -> {
                    val event = if (name == "skipToQueueItem") "onSkipToTrack" else "on" + name.replaceFirstChar(Char::uppercaseChar)
                    Class.forName("android.media.session.ISessionCallback").methods.single { it.name == event }
                        .invoke(callback, args[0], 1234, uid, *args.drop(1).toTypedArray())
                }
                else -> null
            }
        }
        return endpoint("ISession") { name, args ->
            when (name) {
                "getController" -> controller
                "setMetadata" -> { metadata = args[0] }
                "setPlaybackState" -> { playback = args[0] }
                "resetQueue" -> { queue = null }
                "getBinderForSetQueue" -> Class.forName("android.media.session.ParcelableListBinder")
                    .getConstructor(Class::class.java, Consumer::class.java)
                    .newInstance(MediaSession.QueueItem::class.java, Consumer<List<*>> {
                        queue = Class.forName("android.content.pm.ParceledListSlice").getConstructor(List::class.java).newInstance(it)
                    })
                else -> null
            }
        }
    }
}

/**
 * Robolectric reports every buffered byte as already played, including pre-roll written
 * before AudioTrack.play(). Limit that head to frames due at the actual sample rate.
 * Never create audio, trigger callbacks, or advance past PCM accepted by AudioTrack.
 */
@Implements(android.media.AudioTrack::class)
class ClockedPcmTrack : org.robolectric.shadows.ShadowAudioTrack() {
    @org.robolectric.annotation.RealObject
    private lateinit var device: android.media.AudioTrack
    @Volatile private var started: Long? = null

    // The default shadow accepts the entire file before play and then stops the sink.
    // Model the non-blocking, finite output buffer of this stereo PCM16 test device.
    @org.robolectric.annotation.Implementation(minSdk = 29)
    override fun native_write_native_bytes(
        data: java.nio.ByteBuffer, offset: Int, size: Int, format: Int, blocking: Boolean,
    ): Int {
        val queued = super.getPlaybackHeadPosition() - getPlaybackHeadPosition()
        val space = (device.sampleRate / 4 - queued).coerceAtLeast(0) * 4
        if (space == 0) return 0
        return super.native_write_native_bytes(data, offset, minOf(size, space), format, blocking)
    }

    @org.robolectric.annotation.Implementation
    override fun play() {
        super.play()
        started = android.os.SystemClock.elapsedRealtime()
    }

    @org.robolectric.annotation.Implementation
    override fun getPlaybackHeadPosition(): Int {
        val start = started ?: return 0
        val due = (android.os.SystemClock.elapsedRealtime() - start) * device.sampleRate / 1000L
        return minOf(super.getPlaybackHeadPosition().toLong(), due).toInt()
    }
}
