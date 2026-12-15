// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceDiagnosticsSettingsTest {
    @Test fun settingsReturnToTheirOwnHubOnWideAndCompactLayouts() {
        assertEquals(SettingsPage.Devices, SettingsPage.Vehicle.backPage)
        assertEquals(SettingsPage.Devices, SettingsPage.BluetoothLyrics.backPage)
        assertEquals(SettingsPage.PluginDiagnostics, SettingsPage.PluginLogs.backPage)
        assertEquals(SettingsPage.PluginDetail, SettingsPage.PluginService.backPage)
        assertEquals(SettingsPage.PluginDetail, SettingsPage.PluginPermissions.backPage)
        assertEquals(SettingsPage.Plugins, SettingsPage.PluginDetail.backPage)
        val viewers = listOf(SettingsPage.LiveLogs, SettingsPage.HistoryLogs, SettingsPage.Errors,
            SettingsPage.Traces, SettingsPage.Performance)
        assertEquals(viewers, SettingsPage.entries.filter { it.parent == SettingsPage.Diagnostics })
        SettingsPage.entries.forEach { page ->
            val seen = mutableSetOf<SettingsPage>()
            var next = page
            while (next != SettingsPage.Overview) {
                assertTrue("Navigation cycle at $next", seen.add(next))
                next = next.backPage
            }
        }
    }

    @Test fun carTabControlsNeverHideTheLastTabOrOverwriteOtherPreferences() {
        val original = AutoPreferences(quality = AudioQuality.HiRes)
        val ids = original.order
        val oneLeft = ids.fold(original) { current, id -> current.setVisible(id, false) }
        assertEquals(listOf(ids.last()), oneLeft.order - oneLeft.hidden)
        val reordered = oneLeft.moveColumn(ids.lastIndex, -1)
        assertEquals(ids.last(), reordered.order[ids.lastIndex - 1])
        assertEquals(ids.toSet(), reordered.order.toSet())
        assertEquals(ids.size, reordered.order.size)
        assertEquals(oneLeft.hidden, reordered.hidden)
        assertEquals(AudioQuality.HiRes, reordered.quality)
        assertEquals(reordered, reordered.moveColumn(0, -1))
        assertEquals(reordered, reordered.moveColumn(ids.lastIndex, 1))
        assertEquals(reordered, reordered.setVisible("unrecognized", false))
        val restored = ids.fold(reordered) { current, id -> current.setVisible(id, true) }
        assertTrue(restored.hidden.isEmpty())
        assertEquals(original, restored.moveColumn(ids.lastIndex - 1, 1))
    }

    @Test fun historicalFiltersKeepOneUpperBoundAndLiveFiltersRemainOpen() {
        val end = 1_783_456_789_111L
        val history = logViewFilter(SettingsPage.HistoryLogs, end, LogPeriod.Day, "  latency  ",
            LogModule.NETWORK, LogLevel.WARN, null)
        assertEquals("latency", history.query)
        assertEquals(end, history.untilMs)
        assertEquals(end - 86_400_000L, history.sinceMs)
        assertEquals(LogModule.NETWORK, history.module)
        assertEquals(LogLevel.WARN, history.level)
        assertFalse(history.performanceOnly)
        assertFalse(history.errorsOnly)
        val live = logViewFilter(SettingsPage.LiveLogs, Long.MAX_VALUE, LogPeriod.All, "", null, null, null)
        assertEquals(Long.MAX_VALUE, live.untilMs)
        assertEquals(0L, live.sinceMs)
        val errors = logViewFilter(SettingsPage.Errors, end, LogPeriod.All, "", null, null, null)
        assertTrue(errors.errorsOnly)
        assertFalse(errors.performanceOnly)
        val performance = logViewFilter(SettingsPage.Performance, end, LogPeriod.All, "", null, null, null)
        assertFalse(performance.errorsOnly)
        assertTrue(performance.performanceOnly)
    }

    @Test fun openingTraceFromAnErrorIncludesSuccessfulParentsAndOtherModules() {
        val id = "a1b2c3d4".repeat(4)
        val expanded = logViewFilter(SettingsPage.Errors, 1_783_456_789_111L, LogPeriod.Hour, "timeout",
            LogModule.IPC, LogLevel.ERROR, id)
        assertEquals(id, expanded.traceId)
        assertEquals(0L, expanded.sinceMs)
        assertNull(expanded.module)
        assertNull(expanded.level)
        assertTrue(expanded.query.isEmpty())
        assertFalse(expanded.errorsOnly)
        assertFalse(expanded.performanceOnly)
    }

    @Test fun storageAndDocumentTypesMatchTheExportedRepresentation() {
        assertEquals("0 B", logSize(0))
        assertEquals("64.0 KiB", logSize(64L * 1024))
        assertEquals("20.00 MiB", logSize(20L * 1024 * 1024))
        assertEquals("text/plain", LogFormat.TXT.mime)
        assertEquals("application/x-ndjson", LogFormat.JSONL.mime)
        assertEquals("application/zip", LogFormat.ZIP.mime)
        assertEquals(LogModule.entries.size, LogModule.entries.map { it.title }.distinct().size)
    }
}
