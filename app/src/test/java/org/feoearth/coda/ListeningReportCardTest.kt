// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ListeningReportCardTest {
    @Test fun exportedPngMatchesOpaquePreviewWithFiveSongsAndThreeArtists() {
        val context = RuntimeEnvironment.getApplication()
        val range = ReportPeriod.All.range(0)
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.CYAN, Color.YELLOW, Color.MAGENTA)
        val covers = colors.mapIndexed { i, color ->
            "cover$i" to createBitmap(42, 29).apply { eraseColor(color) }
        }.toMap()
        val events = colors.indices.asSequence().map { i ->
            val track = Track("qq:$i", "Long title ".repeat(12), "Artist $i", artwork = "cover$i")
            ListeningEvent("$i", track, 1_000_000L, 90_000L - i * 1_000, 100_000L)
        }
        val report = listeningReport(events, range, null)
        val preview = renderReportCard(context, report, range.label, ReportGradient.fallback, covers)
        assertEquals(1080, preview.width)
        assertEquals(1920, preview.height)
        assertEquals(255, Color.alpha(preview.getPixel(0, 0)))
        assertEquals(255, Color.alpha(preview.getPixel(1079, 1919)))
        assertEquals(colors[0], preview.getPixel(68 * 3, 225 * 3))
        val ranking = (310..505).map { preview.getPixel(71 * 3, it * 3) }.filter { it in colors }.distinct()
        assertEquals(colors.subList(1, 5), ranking)
        val artists = (510..568).flatMap { y -> (26..334).map { x -> preview.getPixel(x * 3, y * 3) } }
        assertEquals(colors.take(3).toSet(), artists.filter { it in colors }.toSet())

        val saved = ByteArrayOutputStream().apply { writeReportPng(preview, this) }.toByteArray()
        val uri = requireNotNull(reportShareIntent(context, preview).clipData).getItemAt(0).uri
        val shared = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertArrayEquals(saved, shared)
        assertTrue(preview.sameAs(BitmapFactory.decodeByteArray(saved, 0, saved.size)))
    }
}
