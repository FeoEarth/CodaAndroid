// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.LruCache
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.io.FileNotFoundException

internal fun String.localCoverUri() = startsWith("content://org.feoearth.coda.localart/") &&
    substringAfter("content://org.feoearth.coda.localart/").let(HandoffCodec::uuid)

internal fun carArtSize(hint: Int): Int = if (hint <= 0) 512 else hint.coerceIn(96, 512)

/** Only service-issued keys are resolvable. Never accept a URI, file path or request headers from a client. */
internal object CarArtwork {
    private const val AUTHORITY = "org.feoearth.coda.media.artwork"
    data class Request(val url: String, val size: Int)

    private val urls = LruCache<String, Request>(4096)
    fun uri(url: String?, pixels: Int = 512): Uri? {
        if (url == null || url.length > 4096 || !(url.startsWith("https://") || url.localCoverUri())) return null
        val size = carArtSize(pixels)
        val key = Hashing.sha256Hex("$size|$url")
        urls.put(key, Request(url, size))
        return "content://$AUTHORITY/$key".toUri()
    }

    fun request(uri: Uri): Request? {
        if (uri.scheme != "content" || uri.authority != AUTHORITY || uri.pathSegments.size != 1 ||
            uri.query != null || uri.fragment != null) return null
        return urls.get(uri.lastPathSegment ?: return null)
    }

    fun lookup(uri: Uri): String? = request(uri)?.url

    fun clear() = urls.evictAll()
}

class CarArtworkProvider : ContentProvider() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(3))
    private val locks = Array(16) { Mutex() }
    // limitedParallelism alone doesn't bound suspended decodes or the number of open pipes.
    private val decoders = Semaphore(3)
    private val pending = Semaphore(32)

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = requireNotNull(context)
        val uid = Binder.getCallingUid()
        if (mode != "r" || !(uid == Process.myUid() || uid == Process.SYSTEM_UID ||
                app.verifiedAuto(callingPackage.orEmpty(), uid) ||
                app.checkCallingPermission("android.permission.MEDIA_CONTENT_CONTROL") == PackageManager.PERMISSION_GRANTED)) {
            throw FileNotFoundException()
        }
        val request = CarArtwork.request(uri) ?: throw FileNotFoundException()
        if (!pending.tryAcquire()) {
            CodaLogger.event(LogModule.AUTO, "artwork.busy", LogLevel.WARN)
            throw FileNotFoundException()
        }
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (error: Exception) {
            pending.release()
            throw error
        }
        scope.launch(CodaLogger.context()) {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                    val bitmap = withTimeout(8_000) {
                        locks[request.url.hashCode() and 15].withLock {
                            decoders.withPermit {
                                // Reuse the offline store and Coil cache used by the phone and widgets.
                                if (CarArtwork.request(uri) == request) {
                                    app.systemCover(request.url, request.size, network = true)
                                } else null
                            }
                        }
                    }
                    if (bitmap != null && CarArtwork.request(uri) == request) {
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)
                    }
                }
            } catch (error: Exception) {
                // The host may close its pipe at any time when scrolling or disconnecting.
                CodaLogger.event(LogModule.AUTO, "artwork.unavailable", LogLevel.DEBUG, error = error)
            } finally {
                pending.release()
            }
        }
        return pipe[0]
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
