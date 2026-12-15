package org.feoearth.coda

import androidx.core.content.FileProvider
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class ListeningJournalTest {
    @Test fun checkpointReplacesRatherThanAppendsAndOnlySharesImage() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = ListeningJournal(context)
        val range = ReportPeriod.All.range(0, LocalDate.now())
        store.clear()
        val revision = store.revision.value
        val epoch = store.generation
        val event = ListeningEvent("a", Track("qq:123", "Song", "Artist"), System.currentTimeMillis(), 6_000, 60_000)
        store.record(event, epoch)
        store.record(event.copy(heardMs = 35_000), epoch)
        withTimeout(10_000) { store.revision.first { it >= revision + 2 } }
        val report = store.read(range)
        assertEquals(35_000L, report.totalMs)
        assertEquals(1, report.plays)
        val image = renderReportCard(context, report, range.label, ReportGradient.fallback, emptyMap())
        assertEquals(1080, image.width)
        assertEquals(1920, image.height)
        val intent = reportShareIntent(context, image)
        assertEquals("image/png", intent.type)
        assertEquals(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
        val uri = requireNotNull(intent.clipData).getItemAt(0).uri
        assertEquals("${context.packageName}.reports", uri.authority)
        assertTrue(context.contentResolver.openInputStream(uri)!!.use { it.read() >= 0 })
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(context, uri.authority!!, java.io.File(context.noBackupFilesDir, "listening.db"))
        }
        store.clear()
        store.record(event, epoch)
        assertTrue(store.read(range).songs.isEmpty())
        store.close()
    }
}
