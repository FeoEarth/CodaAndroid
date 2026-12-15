// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class TransferDatabaseTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    @Test fun reopeningRecoversIntentsAndDoesNotLeakToAnotherAccountOrDirection() {
        val root = Files.createTempDirectory(RuntimeEnvironment.getApplication().noBackupFilesDir.toPath(), "transfer").toFile()
        val route = TransferRoute(MusicRequestContext(MusicProvider.QQ, "source-account"),
            MusicRequestContext(MusicProvider.Netease, "destination-account"))
        val source = Track("qq:song", "标题", "歌手", duration = 100_000)
        val hit = source.copy(id = "88", sourceId = "netease", remoteId = "88")
        val link = Link(targetId = 77, confirmed = setOf("9"), pending = setOf("88"), sentAt = 70, report = "暂停")
        val id = 8_866_234_234_234_234_234L
        try {
            TransferDatabase(root, route).use {
                val journal = TransferJournal(route, it)
                journal.selection = mapOf(id to 77L, -201L to null)
                journal.save(id, link)
                journal.correct(id, source.recordingKey(), hit.copy(providerToken = "private-key"))
            }
            TransferDatabase(root, route).use {
                val journal = TransferJournal(route, it)
                assertEquals(link, journal.link(id))
                assertEquals(mapOf(id to 77L, -201L to null), journal.selection)
                assertEquals(hit, journal.correction(id, source.recordingKey())?.choice)
            }
            val other = listOf(route.copy(source = route.source.copy(accountID = "another")),
                route.copy(target = route.target.copy(accountID = "another")), TransferRoute(route.target, route.source))
            for (scope in other) TransferDatabase(root, scope).use {
                val journal = TransferJournal(scope, it)
                assertEquals(Link(), journal.link(id))
                assertTrue(journal.selection.isEmpty())
                assertNull(journal.correction(id, source.recordingKey()))
            }
            assertFalse(root.listFiles().orEmpty().any { it.name.contains("account") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun refusesGuestAndReadOnlyDestinations() {
        val provider = MusicRequestContext(MusicProvider.Netease, "user")
        for (target in listOf(MusicRequestContext(MusicProvider.QQ, null),
            MusicRequestContext(MusicProvider.Bodian, "user"), MusicRequestContext(MusicProvider.Kugou, "user"), provider)) {
            assertThrows(IllegalArgumentException::class.java) { TransferRoute(provider, target) }
        }
    }
}
