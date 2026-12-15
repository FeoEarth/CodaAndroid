// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FavoriteMatchingTest {
    private val provider = MusicProvider.QQ
    private val account = PlaybackAccount("user", "plugin-revision", PlaybackAccounts.version(provider).epoch)
    private val original = Track("101", "晴天", "周杰伦", "叶惠美", duration = 269_000)
    private val target = original.copy(id = "qq:abc", sourceId = "qq", remoteId = "abc", duration = 269_500,
        opaqueData = """{"qqSongId":123}""")

    @Test fun writesUseTheOriginalIdAtHomeAndCompleteTargetDtoElsewhere() = runBlocking {
        var searches = 0
        val matcher = FavoriteMatcher({ account }, { it == provider }, { p, keyword, authority ->
            searches++
            assertEquals(provider, p)
            assertEquals("晴天 周杰伦", keyword)
            assertEquals(account, authority)
            listOf(target)
        }, PlaybackVersionIndex())
        assertSame(original, (matcher.resolve(original, MusicProvider.Netease) as FavoriteMatch.Found).track)
        val legacy = original.copy(id = "netease:101")
        assertSame(legacy, (matcher.resolve(legacy, MusicProvider.Netease) as FavoriteMatch.Found).track)
        assertEquals(0, searches)
        val hit = matcher.resolve(original, provider) as FavoriteMatch.Found
        assertSame(target, hit.track)
        assertTrue(matcher.current(provider, hit))
        assertFalse(matcher.current(MusicProvider.Netease, hit))
        assertEquals(1, searches)
    }

    @Test fun privateTracksNeverLeaveTheirOwningAccount() = runBlocking {
        val cloud = target.copy(id = "cloud/qq:abc", privateCloud = true, cloudAccount = account.id)
        val matcher = FavoriteMatcher({ account }, { true }, { _, _, _ -> error("No search for private tracks") })
        assertSame(cloud, (matcher.resolve(cloud, provider) as FavoriteMatch.Found).track)
        assertTrue(matcher.resolve(cloud.copy(cloudAccount = "other"), provider) is FavoriteMatch.Failed)
        assertTrue(matcher.resolve(cloud, MusicProvider.Netease) is FavoriteMatch.Failed)
    }

    @Test fun titleAloneCannotOverrideRecordingEvidenceOrAmbiguity() {
        for (wrong in listOf(target.copy(artist = "另一位歌手"), target.copy(album = "精选集"),
            target.copy(title = "晴天 (Live)"), target.copy(title = "晴天 (Remix)"), target.copy(title = "晴天 (伴奏)"),
            target.copy(artist = "周杰伦 / 另一位歌手"), target.copy(title = "另一首歌"),
            target.copy(duration = 0), target.copy(duration = 275_000), target.copy(remoteId = "wrong"),
            target.copy(privateCloud = true), target.copy(localUri = "content://audio/1"))) {
            assertNull(favoriteRecording(original, provider, listOf(wrong)))
        }
        assertNull(favoriteRecording(original, provider, listOf(target, target.copy(id = "qq:two", remoteId = "two"))))
        assertNull(favoriteRecording(original.copy(isrc = "TWABC2300123"), provider,
            listOf(target.copy(isrc = "TWABC2300124"))))
        assertSame(target, favoriteRecording(original, provider, listOf(target, target)))
        assertNull(favoriteRecording(original, provider, List(10) { target.copy(title = "其他歌曲") } + target))
    }

    @Test fun accountAndPermissionChangesInvalidateFlightsAndSavedMatches() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var current: PlaybackAccount? = account
        var granted = true
        val calls = AtomicInteger()
        val matcher = FavoriteMatcher({ current }, { granted }, { _, _, _ ->
            calls.incrementAndGet()
            entered.complete(Unit)
            resume.await()
            listOf(target)
        }, PlaybackVersionIndex())
        withTimeout(5_000) {
            val lookup = async { matcher.resolve(original, provider) }
            entered.await()
            current = account.copy(id = "other", epoch = account.epoch + 1)
            resume.complete(Unit)
            assertTrue(lookup.await() is FavoriteMatch.Failed)
        }
        val hit = matcher.resolve(original, provider) as FavoriteMatch.Found
        assertEquals(current, hit.account)
        assertEquals(2, calls.get())
        granted = false
        assertFalse(matcher.current(provider, hit))
        assertTrue(matcher.resolve(original, provider) is FavoriteMatch.Failed)
        current = null
        assertFalse(matcher.current(provider, hit))
        assertTrue(matcher.resolve(original, MusicProvider.Netease) is FavoriteMatch.Failed)
        assertEquals(2, calls.get())
    }

    @Test fun reusesOnlyCurrentRecordingMatchesAndRefreshesAfterExpiry() = runBlocking {
        val index = PlaybackVersionIndex()
        index.remember(original, listOf(target), aggregate = true)
        var current = account
        val calls = AtomicInteger()
        var now = 0L
        val matcher = FavoriteMatcher({ current }, { true }, { _, _, _ ->
            calls.incrementAndGet()
            listOf(target)
        }, index, { now })
        assertSame(target, (matcher.resolve(original, provider) as FavoriteMatch.Found).track)
        assertEquals(0, calls.get())
        current = account.copy(epoch = account.epoch + 1)
        assertTrue(matcher.resolve(original, provider) is FavoriteMatch.Found)
        assertTrue(matcher.resolve(original, provider) is FavoriteMatch.Found)
        assertEquals(1, calls.get())
        now += TimeUnit.MINUTES.toNanos(3)
        assertTrue(matcher.resolve(original, provider) is FavoriteMatch.Found)
        assertEquals(2, calls.get())
        assertTrue(matcher.resolve(original, provider, refresh = true) is FavoriteMatch.Found)
        assertEquals(3, calls.get())
    }

    @Test fun noHitAndRequestFailuresAreDistinctAndRetryable() = runBlocking {
        val calls = AtomicInteger()
        val matcher = FavoriteMatcher({ account }, { true }, { _, _, _ ->
            when (calls.incrementAndGet()) {
                1 -> throw IOException("sensitive query")
                2 -> throw PluginFailure("permission-denied", "sensitive plugin message")
                3 -> emptyList()
                else -> listOf(target)
            }
        }, PlaybackVersionIndex())
        val network = matcher.resolve(original, provider) as FavoriteMatch.Failed
        val denied = matcher.resolve(original, provider) as FavoriteMatch.Failed
        assertFalse(network.message.contains("sensitive"))
        assertFalse(denied.message.contains("sensitive"))
        assertNotEquals(network, denied)
        assertEquals(FavoriteMatch.NotFound, matcher.resolve(original, provider))
        assertTrue(matcher.resolve(original, provider) is FavoriteMatch.Found)
        for (track in listOf(original.copy(localUri = "content://media/1"), original.copy(privateCloud = true),
            original.copy(remoteId = "wrong"))) {
            assertTrue(matcher.resolve(track, provider) is FavoriteMatch.Failed)
        }
        assertEquals(4, calls.get())
    }

    @Test fun callersShareOneSearchAndCancellationOnlyDetachesThatCaller() = runBlocking {
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val matcher = FavoriteMatcher({ account }, { true }, { _, _, _ ->
            calls.incrementAndGet()
            entered.complete(Unit)
            resume.await()
            listOf(target)
        }, PlaybackVersionIndex())
        withTimeout(5_000) {
            val first = async { matcher.resolve(original, provider) }
            entered.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { matcher.resolve(original, provider) }
            first.cancelAndJoin()
            resume.complete(Unit)
            assertTrue(second.await() is FavoriteMatch.Found)
            assertEquals(1, calls.get())
        }
    }

    @Test fun boundsConcurrentRequestsAcrossRecordings() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val saturated = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val matcher = FavoriteMatcher({ account }, { true }, { _, _, _ ->
            val count = active.incrementAndGet()
            peak.updateAndGet { maxOf(count, it) }
            if (count >= 3) saturated.complete(Unit)
            resume.await()
            active.decrementAndGet()
            emptyList()
        }, PlaybackVersionIndex())
        withTimeout(5_000) {
            val lookups = List(12) { async { matcher.resolve(original.copy(id = (it + 100).toString()), provider) } }
            saturated.await()
            resume.complete(Unit)
            assertTrue(lookups.awaitAll().all { it == FavoriteMatch.NotFound })
            assertEquals(3, peak.get())
        }
    }
}
