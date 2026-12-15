// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class SourceAccessTest {
    @Test
    fun legacyOriginsStayStrictAndEmptyOriginsStayUnset() {
        val listed = migrateSourceNetwork(null, setOf("https://cdn.example"))
        assertEquals(SourceNetworkMode.Strict, listed.mode)
        assertEquals(setOf("https://cdn.example"), listed.origins)
        assertEquals(SourceNetworkMode.Unset, migrateSourceNetwork(null, emptySet()).mode)
        assertEquals(SourceNetworkMode.Public, migrateSourceNetwork("public", emptySet()).mode)
        assertEquals(SourceNetworkMode.Unset, migrateSourceNetwork("unset", setOf("https://cdn.example")).mode)
    }

    @Test
    fun decisionsRememberDenialsAndDoNotTreatUnsetAsPublic() {
        val strict = migrateSourceNetwork("strict", setOf("https://cdn.example"), denied = setOf("https://blocked.example"))
        assertTrue(decideSourceAddress(strict, "https://cdn.example") is SourceAddressDecision.Allowed)
        assertTrue(decideSourceAddress(strict, "https://blocked.example") is SourceAddressDecision.Denied)
        assertTrue(decideSourceAddress(strict, "https://new.example") is SourceAddressDecision.NeedsApproval)
        val unset = migrateSourceNetwork("unset", emptySet(), denied = setOf("https://blocked.example"))
        assertTrue(decideSourceAddress(unset, "https://blocked.example") is SourceAddressDecision.Denied)
        assertTrue(decideSourceAddress(unset, "https://cdn.example") is SourceAddressDecision.NeedsApproval)
        assertTrue(decideSourceAddress(SourceNetworkGrant(SourceNetworkMode.Public), "https://anywhere.example") is SourceAddressDecision.Allowed)
        assertFalse(isolateLoadFailure(CustomSourceAccessDenied("https://blocked.example"), awaitingApproval = false))
    }

    @Test
    fun sameSourceUpdateKeepsTheGrantAndADifferentSourceStartsUnset() {
        val grant = migrateSourceNetwork("public", setOf("https://cdn.example"), denied = setOf("https://blocked.example"))
        val same = sameCustomSource("https://source.example/a.js", "音源", "https://source.example/a.js", "音源", replacing = true)
        assertEquals(grant, retainedSourceNetwork(grant, same))
        val changed = sameCustomSource("https://source.example/a.js", "音源", "https://other.example/b.js", "音源", replacing = true)
        assertEquals(SourceNetworkGrant(), retainedSourceNetwork(grant, changed))
        val renamedFile = sameCustomSource(null, "音源", null, "另一个", replacing = false)
        assertEquals(SourceNetworkGrant(), retainedSourceNetwork(grant, renamedFile))
    }

    @Test
    fun pendingAddressesAreDedupedAndAGrantResumesTheBlockedCalls() {
        val access = SourceAccess(memoryPreferences())
        access.adopt(id, SourceNetworkGrant(SourceNetworkMode.Strict))
        access.scoped(SourceResumeKind.Playback, "song") {
            runCatching { access.authorize(id, URI("https://cdn.example/a"), enabled = true) }
        }
        access.scoped(SourceResumeKind.Download, "song") {
            runCatching { access.authorize(id, URI("https://cdn.example/a"), enabled = true) }
            runCatching { access.authorize(id, URI("https://api.example/b"), enabled = true) }
        }
        assertEquals(listOf("https://cdn.example", "https://api.example"), access.pending.value.getValue(id))
        val resumed = access.grantOrigins(id, listOf("https://cdn.example/a", "https://api.example/b"))
        assertEquals(setOf(SourceResumeKind.Playback, SourceResumeKind.Download), resumed.map(SourceResume::kind).toSet())
        assertTrue(access.pending.value[id].isNullOrEmpty())
        assertTrue(access.permits(id, URI("https://cdn.example/file"), enabled = true))
    }

    @Test
    fun strictModeDoesNotResumeAnUnapprovedOriginUntilThatOriginIsGranted() {
        val access = SourceAccess(memoryPreferences())
        access.adopt(id, SourceNetworkGrant(SourceNetworkMode.Strict))
        val context = PlaybackRequestContext("resource-1", "slot-1", "request-1")
        val request = SourceRequestScope(
            SourceResumeKind.Playback, "track-a", id, MusicProvider.QQ,
            AudioQuality.HiRes, "flac24bit", resourceIdentity = "resource-hash", requestContext = context,
        )
        access.scoped(request) {
            runCatching { access.authorize(id, URI("https://cdn.example/file"), enabled = true) }
        }

        assertTrue(access.useStrict(id).isEmpty())
        assertEquals(listOf("https://cdn.example"), access.pendingOrigins(id))
        val resumed = access.grantOrigins(id, listOf("https://cdn.example/file")).single()
        assertEquals(SourceResumeKind.Playback, resumed.kind)
        assertEquals("track-a", resumed.trackId)
        assertEquals(id, resumed.sourceId)
        assertEquals(MusicProvider.QQ, resumed.customProvider)
        assertEquals("flac24bit", resumed.requestedToken)
        assertEquals("resource-hash", resumed.resourceIdentity)
        assertEquals(context, resumed.requestContext)
        assertTrue(access.pendingOrigins(id).isEmpty())
    }

    @Test
    fun strictNetworkChoiceOnlyResumesTheRequestWaitingForModeSelection() {
        val access = SourceAccess(memoryPreferences())
        access.adopt(id, SourceNetworkGrant())
        val context = PlaybackRequestContext("resource-1", "slot-1", "request-1")
        val request = SourceRequestScope(SourceResumeKind.Playback, "track-a", id,
            MusicProvider.QQ, AudioQuality.HiRes, "flac24bit", requestContext = context)
        access.scoped(request) { access.closed(id, enabled = true) }

        val resumed = access.useStrict(id)
        assertEquals(1, resumed.size)
        assertEquals(SourceResumeKind.Playback, resumed.single().kind)
        assertEquals(id, resumed.single().sourceId)
        assertEquals("track-a", resumed.single().trackId)
        assertEquals(MusicProvider.QQ, resumed.single().customProvider)
        assertEquals("flac24bit", resumed.single().requestedToken)
        assertEquals(context, resumed.single().requestContext)
        assertEquals("", resumed.single().networkOrigin)
    }

    @Test
    fun sourceProbeAuthorizationStaysAProbeAndCannotBecomePlaybackSelection() {
        val request = SourceRequestScope(SourceResumeKind.Probe, "track-a", id,
            MusicProvider.QQ, AudioQuality.HiRes, "flac24bit")
        val queued = queueApproval(SourceAccessQueue(), "https://cdn.example", request)
        val resumed = resumesFor(id, queued.waiting, setOf("https://cdn.example")).single()

        assertEquals(SourceResumeKind.Probe, resumed.kind)
        assertEquals(null, resumed.playbackSelection())
    }

    @Test
    fun denialDoesNotPromptAgainAndRevokeRemovesTheGrant() {
        val access = SourceAccess(memoryPreferences())
        access.adopt(id, migrateSourceNetwork("strict", setOf("https://cdn.example")))
        access.denyOrigins(id, listOf("https://cdn.example/a"))
        val denied = runCatching { access.authorize(id, URI("https://cdn.example/a"), enabled = true) }.exceptionOrNull()
        assertTrue(denied is CustomSourceAccessDenied)
        assertTrue(access.pending.value[id].isNullOrEmpty())
        access.revokeNetwork(id)
        assertEquals(SourceNetworkMode.Unset, access.grant(id).mode)
        assertFalse(access.permits(id, URI("https://api.example/b"), enabled = true))
    }

    @Test
    fun explicitPublicSurvivesReloadAndIsNotReplacedByLegacyUnset() {
        val preferences = memoryPreferences()
        val access = SourceAccess(preferences)
        access.adopt(id, migrateSourceNetwork("strict", setOf("https://cdn.example")))
        access.allowPublic(id)
        val reloaded = SourceAccess(preferences)
        assertEquals(SourceNetworkMode.Public, reloaded.grant(id).mode)
        reloaded.adopt(id, SourceNetworkGrant())
        assertEquals(SourceNetworkMode.Public, reloaded.grant(id).mode)
        assertEquals(setOf("https://cdn.example"), reloaded.grant(id).origins)
    }

    @Test
    fun concurrentAuthorizationsKeepBothOrigins() {
        val access = SourceAccess(memoryPreferences())
        access.adopt(id, SourceNetworkGrant(SourceNetworkMode.Strict))
        val ready = CountDownLatch(2)
        val started = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val first = Thread {
            ready.countDown()
            started.await()
            runCatching { access.authorize(id, URI("https://cdn.example/a"), enabled = true) }
                .exceptionOrNull()?.takeUnless { it is CustomSourceApprovalRequired }?.let(failure::set)
        }
        val second = Thread {
            ready.countDown()
            started.await()
            runCatching { access.authorize(id, URI("https://api.example/b"), enabled = true) }
                .exceptionOrNull()?.takeUnless { it is CustomSourceApprovalRequired }?.let(failure::set)
        }
        first.start()
        second.start()
        ready.await()
        started.countDown()
        first.join()
        second.join()
        assertEquals(null, failure.get())
        assertEquals(setOf("https://cdn.example", "https://api.example"), access.pending.value.getValue(id).toSet())
    }

    @Test
    fun resumeRetainsExplicitTrackSourceAndTokenIdentity() {
        val context = PlaybackRequestContext("resource-a", "slot-a", "request-a")
        val request = SourceRequestScope(
            SourceResumeKind.Playback, "track-a", id, MusicProvider.QQ,
            AudioQuality.HiRes, "flac24bit", resourceDiscovery = true,
            resourceIdentity = "media-a", requestContext = context,
        )
        val queued = queueApproval(SourceAccessQueue(), "https://cdn.example", request)
        val resume = resumesFor(id, queued.waiting, setOf("https://cdn.example")).single()
        assertEquals(id, resume.sourceId)
        assertEquals("track-a", resume.trackId)
        assertEquals(MusicProvider.QQ, resume.customProvider)
        assertEquals(AudioQuality.HiRes, resume.requestedQuality)
        assertEquals("flac24bit", resume.requestedToken)
        assertTrue(resume.resourceDiscovery)
        assertEquals("media-a", resume.resourceIdentity)
        assertEquals(context, resume.requestContext)
    }

    @Test
    fun sameTrackResumeRequestsForDifferentSourcesPlatformsAndTokensDoNotMerge() {
        val contexts = listOf("request-a", "request-b", "request-c", "request-d").map {
            PlaybackRequestContext("resource-1", "slot-1", it)
        }
        val requests = listOf(
            SourceRequestScope(SourceResumeKind.Playback, "track-a", "source-a", MusicProvider.QQ,
                AudioQuality.HiRes, "flac24bit", requestContext = contexts[0]),
            SourceRequestScope(SourceResumeKind.Playback, "track-a", "source-a", MusicProvider.Netease,
                AudioQuality.HiRes, "flac24bit", requestContext = contexts[1]),
            SourceRequestScope(SourceResumeKind.Playback, "track-a", "source-a", MusicProvider.QQ,
                AudioQuality.HiRes, "lossless-plus", requestContext = contexts[2]),
            SourceRequestScope(SourceResumeKind.Playback, "track-a", "source-b", MusicProvider.QQ,
                AudioQuality.HiRes, "flac24bit", requestContext = contexts[3]),
        )
        val resumed = requests.groupBy { requireNotNull(it.sourceId) }.flatMap { (sourceId, grouped) ->
            val queued = grouped.fold(SourceAccessQueue()) { queue, request ->
                queueApproval(queue, "https://cdn.example", request)
            }
            resumesFor(sourceId, queued.waiting, setOf("https://cdn.example"))
        }
        assertEquals(4, resumed.size)
        assertEquals(setOf(MusicProvider.QQ, MusicProvider.Netease), resumed.map { it.customProvider }.toSet())
        assertEquals(setOf("flac24bit", "lossless-plus"), resumed.mapNotNull { it.requestedToken }.toSet())
        assertEquals(setOf("source-a", "source-b"), resumed.map { it.sourceId }.toSet())
        assertEquals(contexts.toSet(), resumed.mapNotNull { it.requestContext }.toSet())
    }

    @Test
    fun redirectApprovalFromWorkerResumesExactPlaybackResourceAndContext() {
        val access = SourceAccess(memoryPreferences())
        access.adopt(id, migrateSourceNetwork("strict", setOf("https://origin-a.example")))
        val context = PlaybackRequestContext("resource-a", "slot-a", "request-a")
        val request = SourceRequestScope(
            kind = SourceResumeKind.Playback, trackId = "track-a", sourceId = id,
            customProvider = MusicProvider.QQ, requestedQuality = AudioQuality.HiRes,
            requestedToken = "flac24bit", resourceIdentity = "media-a", requestContext = context,
        )
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                access.authorize(id, URI("https://origin-a.example/song"), enabled = true, request = request)
                val blocked = runCatching {
                    access.authorize(id, URI("https://origin-b.example/song"), enabled = true, request = request)
                }.exceptionOrNull()
                if (blocked !is CustomSourceApprovalRequired) error("redirect origin was not held for approval")
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        worker.start()
        worker.join(2_000)

        assertFalse(worker.isAlive)
        assertEquals(null, failure.get())
        assertEquals(listOf("https://origin-b.example"), access.pendingOrigins(id))
        val resume = access.grantOrigins(id, listOf("https://origin-b.example/song")).single()
        assertEquals(SourceResumeKind.Playback, resume.kind)
        assertEquals(id, resume.sourceId)
        assertEquals("track-a", resume.trackId)
        assertEquals(MusicProvider.QQ, resume.customProvider)
        assertEquals(AudioQuality.HiRes, resume.requestedQuality)
        assertEquals("flac24bit", resume.requestedToken)
        assertEquals("media-a", resume.resourceIdentity)
        assertEquals(context, resume.requestContext)
    }

    @Test
    fun nestedExplicitScopeOverridesThreadLocalAndRestoresOuterIdentity() {
        val access = SourceAccess(memoryPreferences())
        val outer = SourceRequestScope(SourceResumeKind.Playback, "outer", "source-a", MusicProvider.QQ, requestedToken = "pin")
        val inner = outer.copy(trackId = "inner", sourceId = "source-b", requestedToken = "found")
        access.scoped(outer) {
            access.scoped(inner) { assertEquals(inner, access.requestScope.get()) }
            assertEquals(outer, access.requestScope.get())
        }
        assertEquals(null, access.requestScope.get())
    }

    @Test
    fun httpRequiresIndependentExplicitConsentAndSurvivesReload() {
        val prefs = memoryPreferences()
        prefs.edit().putString("network-grants", """[{"id":"$id","network":"public"}]""").commit()
        val access = SourceAccess(prefs)
        access.adopt("other", SourceNetworkGrant(SourceNetworkMode.Public))
        val uri = URI("http://cdn.example/file")
        val identity = access.grant(id).offlineIdentity()
        assertEquals("SourceNetworkGrant(mode=Public, origins=[], denied=[])", identity)
        assertFalse(access.permits(id, uri, true))
        val error = org.junit.Assert.assertThrows(SourceHttpBlocked::class.java) { access.authorize(id, uri, true) }
        assertTrue(playbackFailureMessage(error).contains("已阻止 HTTP"))
        assertFalse(isolateLoadFailure(error, false))
        assertTrue(access.pendingOrigins(id).isEmpty())
        access.setHttpAllowed(id, true)
        assertTrue(access.permits(id, uri, true))
        assertFalse(access.permits("other", uri, true))
        assertFalse(access.permits(id, uri, false))
        val restored = SourceAccess(prefs)
        assertEquals(identity, restored.grant(id).offlineIdentity())
        assertTrue(restored.permits(id, uri, true))
        var closed = false
        restored.setHttpAllowed(id, false) {
            assertFalse(restored.permits(id, uri, true))
            closed = true
        }
        assertTrue(closed)
        assertFalse(SourceAccess(prefs).permits(id, uri, true))
        assertTrue(restored.permits(id, URI("https://cdn.example/file"), true))
        restored.setHttpAllowed(id, true)
        restored.revokeNetwork(id)
        restored.allowPublic(id)
        assertFalse(restored.permits(id, uri, true))
    }

    @Test
    fun mediaGrantIsNeverAScriptPermissionEvenDuringPlaybackOrDownload() {
        val prefs = memoryPreferences()
        val uri = URI("http://edge.example.org/song")
        val access = SourceAccess(prefs)
        access.adopt(id, SourceNetworkGrant(SourceNetworkMode.Public))
        assertFalse(access.permits(id, uri, true, media = true))
        val offline = access.grant(id).offlineIdentity()
        access.setDynamicMedia(id, true)
        val active = SourceAccess(prefs)
        assertEquals(offline, active.grant(id).offlineIdentity())
        for (kind in listOf(SourceResumeKind.Playback, SourceResumeKind.Download)) {
            active.scoped(kind, "song") {
                active.authorize(id, uri, true, media = true)
                assertFalse(active.permits(id, uri, true))
            }
        }
        assertFalse(active.permits(id, uri, false, media = true))
        org.junit.Assert.assertThrows(SourceHttpBlocked::class.java) {
            active.authorize(id, uri, true, media = true, downgrade = true)
        }
        assertFalse(active.permits(id, URI("$uri?%74oken=secret"), true, media = true))
        assertTrue(active.grant(id).addresses.isEmpty())
        assertTrue(active.pendingOrigins(id).isEmpty())
        active.setDynamicMedia(id, false)
        assertFalse(SourceAccess(prefs).permits(id, uri, true, media = true))
        active.setDynamicMedia(id, true)
        active.useStrict(id)
        assertFalse(active.permits(id, uri, true, media = true))
        active.allowPublic(id, dynamicMedia = true)
        assertTrue(active.permits(id, uri, true, media = true))
        active.setHttpAllowed(id, false)
        active.allowPublic(id, dynamicMedia = true)
        assertFalse(active.permits(id, uri, true, media = true))
        active.revokeNetwork(id)
        assertFalse(SourceAccess(prefs).grant(id).dynamicMedia)
    }

    @Test
    fun strictHttpRedirectNeedsItsOwnOriginAndCannotGrantScriptInstallation() {
        val prefs = memoryPreferences()
        val access = SourceAccess(prefs)
        val https = URI("https://cdn.example/song")
        val http = URI("http://cdn.example/song")
        access.adopt(id, migrateSourceNetwork("strict", setOf(lxOrigin(https))))
        fun redirect() = lxRedirect(302, "GET", http.toString(), https) { access.authorize(id, it, true) }
        org.junit.Assert.assertThrows(SourceHttpBlocked::class.java) { redirect() }
        access.setHttpAllowed(id, true)
        org.junit.Assert.assertThrows(CustomSourceApprovalRequired::class.java) { redirect() }
        assertEquals(listOf("http://cdn.example"), access.pendingOrigins(id))
        access.grantOrigins(id, access.pendingOrigins(id))
        assertEquals(http, redirect()?.uri)
        assertTrue(SourceAccess(prefs).permits(id, http, true))
        assertFalse(access.permits(id, URI("http://cdn.example:8080/song"), true))
        access.setHttpAllowed(id, false)
        assertFalse(access.permits(id, http, true))
        assertTrue(access.pendingOrigins(id).isEmpty())
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { lxHttpsUrl(http.toString()) }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { lxNetworkUrl("http://account@cdn.example/song") }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { lxNetworkUrl("http://127.0.0.1/song") }
    }

    @Test fun runtimeScriptConsentIsScopedToTheWorkerAndOnlyPermanentDecisionsSurviveRestart() {
        val prefs = memoryPreferences()
        val access = SourceAccess(prefs)
        access.adopt(id, SourceNetworkGrant(SourceNetworkMode.Strict))
        val origin = "https://new.example.org:8443"
        val read = okhttp3.Request.Builder().url("$origin/x?q=private").build()
        val uri = read.url.toUri()
        decideRuntimeRead(origin, AccessChoice.Once) { action ->
            access.reviewRead(id, "LX", action, read).use {
                assertTrue(access.permits(id, uri, true))
                assertFalse(access.permits(id, uri, true, media = true))
                assertFalse(access.permits(id, URI("https://new.example.org/x"), true))
            }
            assertFalse(access.permits(id, uri, true))
        }
        assertFalse(SourceAccess(prefs).permits(id, uri, true))
        decideRuntimeRead(origin, AccessChoice.Always) { action ->
            val before = access.grant(id)
            access.reviewRead(id, "LX", action, read)
            assertTrue(action.reviewed(id, before, access.grant(id)))
            assertFalse(action.reviewed(id, before, access.grant(id).copy()))
        }
        assertTrue(SourceAccess(prefs).permits(id, uri, true))
        val denied = "https://no.example.org"
        decideRuntimeRead(denied, AccessChoice.Deny) { action ->
            org.junit.Assert.assertThrows(CustomSourceAccessDenied::class.java) {
                access.reviewRead(id, "LX", action, read.newBuilder().url(denied).build())
            }
        }
        assertTrue(denied in SourceAccess(prefs).grant(id).denied)
        assertTrue(access.pendingOrigins(id).isEmpty())
    }

    private fun memoryPreferences(): SharedPreferences {
        val values = mutableMapOf<String, String>()
        val editorType = SharedPreferences.Editor::class.java
        val preferenceType = SharedPreferences::class.java
        return requireNotNull(preferenceType.cast(Proxy.newProxyInstance(preferenceType.classLoader, arrayOf(preferenceType)) { proxy, method, args ->
            when (method.name) {
                "getString" -> values[args[0] as String] ?: args[1]
                "edit" -> Proxy.newProxyInstance(editorType.classLoader, arrayOf(editorType)) { editor, editorMethod, editorArgs ->
                    when (editorMethod.name) {
                        "putString" -> editor.also { values[editorArgs[0] as String] = editorArgs[1] as String }
                        "commit" -> true
                        "apply" -> null
                        "hashCode" -> System.identityHashCode(editor)
                        "equals" -> editor === editorArgs?.getOrNull(0)
                        "toString" -> "editor"
                        else -> error(editorMethod.name)
                    }
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                "toString" -> "preferences"
                else -> error(method.name)
            }
        }))
    }

    private companion object {
        const val id = "11111111-1111-1111-1111-111111111111"
    }
}
