package org.feoearth.coda

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MusicPlatformDirectoryTest {
    private val netease = MusicProvider.Netease
    private val qq = MusicProvider.QQ
    private val kugou = MusicProvider.Kugou
    private val bodian = MusicProvider.Bodian
    private val qishui = MusicProvider.Qishui

    private fun account(provider: MusicProvider, id: String, selected: Boolean = true) =
        SavedMusicAccount(provider, id, id, null, selected)

    @Test fun defaultsUsePriorityAndEnablementIndependentlyOfThePage() {
        val items = listOf(account(netease, "10"), account(qq, "20"), account(qq, "21", false), account(kugou, "30"))
        val initial = PlatformDirectory(order = listOf(qq, kugou, netease, qishui, bodian))
        assertEquals(MusicRequestContext(qq, "20"), initial.defaultRequest(items))
        val disabled = initial.setEnabled(qq, false)
        assertEquals(listOf(kugou, netease), disabled.activeAccounts(items).map { it.provider })
        assertEquals(MusicRequestContext(kugou, "30"), disabled.defaultRequest(items))
        assertEquals(initial.order, disabled.order)
        val ordered = initial.move(netease, -2)
        assertEquals(MusicRequestContext(netease, "10"), ordered.defaultRequest(items))
        assertEquals(4, items.size)
    }

    @Test fun disablingAProviderResetsViewsAndRefreshesDownloadScopes() {
        val calls = mutableListOf<String>()
        val onDisabled = disabledProviderHandler(
            resetProviderViews = { provider -> calls += "reset:$provider" },
            refreshDownloadScopes = { calls += "refresh-scopes" },
        )

        onDisabled(qq)

        assertEquals(listOf("reset:$qq", "refresh-scopes"), calls)
    }

    @Test fun guestsAffectBrowsingAndNeverAcquireAnAccountIdentity() {
        val initial = PlatformDirectory(order = listOf(qq, kugou)).setEnabled(kugou, false).toggleGuest(kugou)
        assertTrue(initial.guestEnabled(kugou))
        assertEquals(listOf(kugou), initial.browsingProviders(emptyList()))
        assertEquals(MusicRequestContext(kugou, null), initial.defaultRequest(emptyList()))
        val withAccount = listOf(account(qq, "2"))
        assertEquals(listOf(qq, kugou), initial.browsingProviders(withAccount))
        assertEquals(MusicRequestContext(qq, "2"), initial.defaultRequest(withAccount))
        assertFalse(initial.toggleGuest(kugou).guestEnabled(kugou))
        assertEquals(listOf(qq, kugou), initial.order)
    }

    @Test fun oldPrioritiesDiscardDuplicatesAndAppendNewPlatforms() {
        val other = MusicProvider.of("independent")
        MusicProvider.publish(mapOf("qq" to "A", "independent" to "B", "bodian" to "C"))
        try {
            assertEquals(listOf(bodian, qq, other),
                PlatformDirectory.normalize(listOf("bodian", "deprecated", "QQ", "Bodian")))
        } finally {
            MusicProvider.publish(emptyMap())
        }
    }

    @Test fun addingAnAccountDoesNotDisplaceTheCurrentProfile() {
        assertFalse(loginActivatesAccount("current", "new", addOnly = true))
        assertTrue(loginActivatesAccount("current", "current", addOnly = true))
        assertTrue(loginActivatesAccount(null, "first", addOnly = true))
        assertTrue(loginActivatesAccount("current", "new", addOnly = false))
    }

    @Test fun qrForegroundDefersCommitAndResumesAWaitingPollImmediately() = runBlocking {
        val foreground = AccountLoginForeground(true)
        val next = CompletableDeferred<Unit>()
        val polling = launch(start = CoroutineStart.UNDISPATCHED) {
            foreground.pause(60_000)
            next.complete(Unit)
        }
        foreground.setActive(false)
        yield()
        assertFalse(next.isCompleted)
        foreground.setActive(true)
        polling.join()
        assertTrue(next.isCompleted)

        foreground.setActive(false)
        var committed = 0
        val saving = launch(start = CoroutineStart.UNDISPATCHED) { foreground.finish { committed++ } }
        assertEquals(0, committed)
        foreground.setActive(true)
        saving.join()
        assertEquals(1, committed)
    }

    @Test fun terminalLoginFailuresAreNotRetried() = runBlocking {
        val foreground = AccountLoginForeground(true)
        var attempts = 0
        val outcome = runCatching { foreground.finish { attempts++; throw IOException("cancelled by provider") } }
        assertTrue(outcome.isFailure)
        assertEquals(1, attempts)
        assertTrue(SocketTimeoutException().isTransientLoginNetworkError())
    }

    @Test fun avatarsWrapWithoutChangingAccountActivationOrPlatformOrder() {
        val initial = PlatformDirectory()
        assertEquals(listOf(2, 3, 0, 1), (0..3).map { libraryAvatarDepth(it, 2, 4) })
        assertEquals(1f, libraryAvatarAlpha(0), 0f)
        assertEquals(.6f, libraryAvatarAlpha(1), .0001f)
        assertEquals(.45f, libraryAvatarAlpha(2), .0001f)
        assertEquals(0f, libraryAvatarAlpha(3), 0f)
        assertTrue(initial.disabled.isEmpty())
        assertEquals(initial.order, initial.copy().order)
    }
}
