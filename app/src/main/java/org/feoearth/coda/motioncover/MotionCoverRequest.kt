// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Drop stale results synchronously. A clear blanks this presentation without triggering a new download. */
@Composable
internal fun rememberMotionCover(track: Track, eligible: Boolean): File? {
    if (RuntimeSafety.mode.simpleGraphics || LocalFluidBackgroundSettings.current?.motionCover != true) return null
    val app = LocalContext.current.applicationContext
    var resolved by remember(app) { mutableStateOf<MotionCoverStore?>(null) }
    if (resolved == null && eligible) LaunchedEffect(app) {
        resolved = withContext(Dispatchers.IO) { MotionCovers.obtain(app) }
    }
    val store = resolved ?: return null
    val generation by store.generation.collectAsState()
    val lead = track.artists.firstOrNull()
    val displayed = remember(generation, track.sourceId, track.albumId, track.albumMid, track.album, lead ?: track.artist) {
        mutableStateOf<File?>(null)
    }
    DisposableEffect(store) { onDispose { store.stop() } }
    LaunchedEffect(track, eligible) {
        if (eligible) {
            try {
                displayed.value = store.video(track)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                CodaLogger.event(LogModule.CACHE, "motion.unavailable", LogLevel.WARN)
            }
        }
    }
    return displayed.value
}

internal suspend fun rejectMotionCover(context: Context, file: File) = withContext(Dispatchers.IO) {
    try {
        MotionCovers.obtain(context).reject(file)
    } catch (_: java.io.IOException) {
        CodaLogger.event(LogModule.CACHE, "motion.remove", LogLevel.WARN)
    }
}
