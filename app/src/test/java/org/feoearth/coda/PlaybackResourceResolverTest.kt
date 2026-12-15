package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PlaybackResourceResolverTest {
    @Test
    fun deferredLeaseReleasesAreCoalescedAndDrainWorkAddedDuringRelease() {
        val scheduled = mutableListOf<() -> Unit>()
        val released = mutableListOf<List<String>>()
        lateinit var queue: CoalescedDeferredReleaseQueue<String>
        queue = CoalescedDeferredReleaseQueue(
            dispatch = { scheduled += it },
            release = { batch ->
                released += batch
                if ("first" in batch) queue.enqueue(listOf("during-drain"))
            },
        )

        queue.enqueue(listOf("first", "duplicate"))
        queue.enqueue(listOf("duplicate", "second"))
        assertEquals(1, scheduled.size)

        scheduled.removeAt(0).invoke()

        assertEquals(listOf(listOf("first", "duplicate", "second"), listOf("during-drain")), released)
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun playbackConfirmationRequiresTheSameResourceInstanceAndRequestId() {
        val context = PlaybackRequestContext("resource-1", "slot-1", "request-1")
        val observed = ResolvedPlayback(
            origin = PlaybackOrigin(Track("123", "Title", "Artist"), requestContext = context),
            audio = OfficialAudio(java.net.URI("https://example.org/audio"), AudioQuality.Lossless),
        )

        assertTrue(playbackConfirmationMatchesCurrentRequest(observed, observed, "request-1"))
        assertFalse(playbackConfirmationMatchesCurrentRequest(observed.copy(), observed, "request-1"))
        assertFalse(playbackConfirmationMatchesCurrentRequest(observed, observed, "request-2"))
        assertTrue(playbackConfirmationMatchesCurrentRequest(observed, observed, null))
        assertFalse(playbackConfirmationMatchesCurrentRequest(null, observed, "request-1"))
    }

    @Test
    fun thirdPartyPlaybackUsesCustomOfflineScopeWithoutOfficialAccount() {
        assertEquals(
            listOf(OfflineScope.CUSTOM_SOURCE),
            offlinePlaybackScopes(PlaybackIntent.Normal, null, PlaybackSourceMode.ThirdParty, null),
        )
        assertEquals(
            listOf(OfflineScope.CUSTOM_SOURCE),
            offlinePlaybackScopes(PlaybackIntent.Normal, null, PlaybackSourceMode.Automatic, null),
        )
        assertTrue(offlinePlaybackScopes(PlaybackIntent.Normal, null, PlaybackSourceMode.Official, null).isEmpty())
    }

    @Test
    fun downloadQueueUsesItsPersistedScopeAcrossModesWithoutCrossingAccounts() {
        val track = Track("123", "Title", "Artist", duration = 180_000L)
        val slot = QueueSlot(
            id = "123e4567-e89b-12d3-a456-426614174000",
            track = track,
            intent = PlaybackIntent.Download,
            offlineScope = OfflineScope.CUSTOM_SOURCE,
        )
        val restored = requireNotNull(PlaybackQueueCodec.decode(
            PlaybackQueueCodec.encode(QueueArrangement(listOf(slot), listOf(0), shuffled = false)),
        )).slots.single()

        assertEquals(slot, restored)
        assertEquals(
            listOf(OfflineScope.CUSTOM_SOURCE),
            offlinePlaybackScopes(restored.intent, restored.offlineScope, PlaybackSourceMode.ThirdParty, null),
        )
        assertEquals(
            listOf(OfflineScope.CUSTOM_SOURCE),
            offlinePlaybackScopes(restored.intent, restored.offlineScope, PlaybackSourceMode.Official, "123"),
        )
        assertTrue(shouldResolveOfflinePlayback(
            restored.intent, PlaybackAttempt.Official, supplied = false, recovery = null,
            origin = PlaybackOrigin(restored.track), sourceMode = PlaybackSourceMode.Official, privateCloud = false,
        ))
        assertEquals(
            listOf("123"),
            offlinePlaybackScopes(PlaybackIntent.Download, "123", PlaybackSourceMode.ThirdParty, "123"),
        )
        assertTrue(offlinePlaybackScopes(restored.intent, null, PlaybackSourceMode.ThirdParty, null).isEmpty())
        assertTrue(offlinePlaybackScopes(
            PlaybackIntent.Download, "another-account", PlaybackSourceMode.Official, "123",
        ).isEmpty())
    }

    @Test
    fun downloadScopeMatchesPersistentAccountNamespaceNotStreamingCacheNamespace() {
        val account = PlaybackAccount("42", "credential-revision")
        val storedScope = requireNotNull(OfflineScope.forAccount(MusicProvider.QQ, account.id))
        val cacheScope = requireNotNull(officialAudioCacheScope(MusicProvider.QQ, account))

        assertTrue(OfflineScope.isPlugin(storedScope))
        assertFalse(storedScope == cacheScope)
        assertEquals(
            listOf(storedScope),
            offlinePlaybackScopes(PlaybackIntent.Download, storedScope, PlaybackSourceMode.Official, storedScope),
        )
        assertEquals(listOf(storedScope),
            offlinePlaybackScopes(PlaybackIntent.Download, storedScope, PlaybackSourceMode.Official, null))
        assertTrue(offlinePlaybackScopes(PlaybackIntent.Normal, storedScope, PlaybackSourceMode.Official, null).isEmpty())
        assertEquals(MusicProvider.QQ, OfflineScope.providerOf(storedScope))
    }

    @Test
    fun persistedThirdPartyDownloadQueueLeaseAssemblyReturnsVerifiedFileUri() {
        val root = Files.createTempDirectory("coda-third-party-offline-playback").toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("123", "Title", "Artist", duration = 180_000L)
            val audioBytes = ByteArray(16_384) { (it % 127).toByte() }
            val meta = OfflineAudioQualityMeta(
                quality = AudioQuality.HiRes,
                bitrate = 1_800_000,
                mime = "audio/flac",
                sampleRate = 96_000,
                bitDepth = 24,
                channels = 2,
                durationMs = track.duration,
                sourceId = "source-qq",
                sourcePlatform = MusicProvider.QQ,
                matchedTrackId = "qq:matched-42",
                sourceRevision = "source-grant-revision-1",
                requestedToken = "flac24bit",
                resourceIdentity = "verified-resource-42",
                fileId = "stable-file-42",
            )
            val staging = store.stagingFile("source-qq-123").apply { writeBytes(audioBytes) }
            val downloaded = store.commit(OfflineScope.CUSTOM_SOURCE, track, staging, meta)
            val slot = QueueSlot(
                id = "123e4567-e89b-12d3-a456-426614174000",
                track = downloaded.track,
                intent = PlaybackIntent.Download,
                offlineScope = downloaded.scope,
            )
            val queued = requireNotNull(PlaybackQueueCodec.decode(
                PlaybackQueueCodec.encode(QueueArrangement(listOf(slot), listOf(0), shuffled = false)),
            )).slots.single()
            val lookup = offlinePlaybackLookup(
                queued.intent, queued.offlineScope, PlaybackSourceMode.Official, officialScope = "123",
                attempt = PlaybackAttempt.Official, supplied = false, recovery = null,
                origin = PlaybackOrigin(queued.track), privateCloud = false,
            )
            assertTrue(lookup.allowed)
            val candidateScopes = lookup.scopes
            assertEquals(listOf(OfflineScope.CUSTOM_SOURCE), candidateScopes)

            val lease = requireNotNull(store.acquireLease(candidateScopes.single(), queued.track.id))
            val probed = OfficialAudio(
                url = lease.file.toURI(),
                quality = AudioQuality.HiRes,
                bytes = audioBytes.size.toLong(),
                verification = AudioVerification.Verified,
                specification = AudioSpecification("audio/flac", 96_000, 24, 2),
                durationMs = track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            val enabledSource = CustomAudioSource(
                id = "source-qq", name = "Third party", importedFrom = null, enabled = true,
                capabilities = mapOf("tx" to listOf("flac24bit")),
            )
            val playback = requireNotNull(resolveOfflineLease(
                lease,
                probed,
                PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.Official),
                PlaybackOrigin(queued.track),
                listOf(enabledSource),
                { "source-grant-revision-1" },
            ))

            assertEquals("file", playback.audio.url.scheme)
            assertEquals(audioBytes.toList(), java.io.File(playback.audio.url).readBytes().toList())
            assertTrue(playback.origin.local)
            assertTrue(playback.offline)
            assertEquals("source-qq", playback.origin.scriptId)
            assertEquals(MusicProvider.QQ, playback.origin.customProvider)
            assertEquals("qq:matched-42", playback.origin.matchedTrackId)
            assertEquals("tx", playback.audio.sourcePlatform)
            assertEquals("source-grant-revision-1", playback.audio.sourceRevision)
            assertEquals("verified-resource-42", playback.facts().resourceIdentity)
            assertEquals(MusicProvider.QQ, playback.facts().platform)
            assertNull(playback.accountRevision)
            assertEquals(
                "lx/source-qq/source-grant-revision-1/qq",
                customAudioCacheScope(playback.audio.sourceId, playback.audio.sourceRevision, playback.facts().platform),
            )
            store.releaseLease(lease.token)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun downloadedCustomAttemptLeaseBoundarySkipsOnlineAndReturnsPersistentFileUri() {
        val root = Files.createTempDirectory("coda-custom-download-entry-boundary").toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("123", "Title", "Artist", duration = 180_000L)
            val bytes = ByteArray(16_384) { (it % 109).toByte() }
            val sourceRevision = "source-grant-revision-2"
            val resourceIdentity = "custom-resource-exact-42"
            val meta = OfflineAudioQualityMeta(
                quality = AudioQuality.HiRes,
                mime = "audio/flac",
                sampleRate = 96_000,
                bitDepth = 24,
                channels = 2,
                bytes = bytes.size.toLong(),
                durationMs = track.duration,
                sourceId = "source-qq",
                sourcePlatform = MusicProvider.QQ,
                matchedTrackId = "qq:matched-42",
                sourceRevision = sourceRevision,
                requestedToken = "flac24bit",
                resourceIdentity = resourceIdentity,
            )
            val staging = store.stagingFile("custom-download-123").apply { writeBytes(bytes) }
            val downloaded = store.commit(OfflineScope.CUSTOM_SOURCE, track, staging, meta)
            val queued = requireNotNull(PlaybackQueueCodec.decode(PlaybackQueueCodec.encode(
                QueueArrangement(
                    listOf(QueueSlot("123e4567-e89b-12d3-a456-426614174000", downloaded.track,
                        intent = PlaybackIntent.Download, offlineScope = downloaded.scope)),
                    listOf(0), shuffled = false,
                ),
            ))).slots.single()
            val exactOrigin = PlaybackOrigin(
                track = queued.track,
                attempt = PlaybackAttempt.Custom,
                scriptId = "source-qq",
                customProvider = MusicProvider.QQ,
                matchedTrackId = "qq:matched-42",
                requestedToken = "flac24bit",
                resourceIdentity = resourceIdentity,
            )
            val lookup = offlinePlaybackLookup(
                queued.intent, queued.offlineScope, PlaybackSourceMode.Official, officialScope = "123",
                attempt = PlaybackAttempt.Custom, supplied = false, recovery = null,
                origin = exactOrigin, privateCloud = false,
            )
            assertTrue(lookup.allowed)
            assertEquals(listOf(OfflineScope.CUSTOM_SOURCE), lookup.scopes)

            val lease = requireNotNull(store.acquireLease(lookup.scopes.single(), queued.track.id))
            val probed = OfficialAudio(
                url = lease.file.toURI(),
                quality = AudioQuality.HiRes,
                bytes = bytes.size.toLong(),
                verification = AudioVerification.Verified,
                specification = AudioSpecification("audio/flac", 96_000, 24, 2),
                durationMs = track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            val enabledSource = CustomAudioSource(
                id = "source-qq", name = "Third party", importedFrom = null, enabled = true,
                capabilities = mapOf("tx" to listOf("flac24bit")),
            )
            val offline = requireNotNull(resolveOfflineLease(
                lease,
                probed,
                PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.Official),
                exactOrigin,
                listOf(enabledSource),
                { id -> if (id == "source-qq") sourceRevision else null },
            ))
            var onlineCalls = 0
            val selected = selectDownloadedPlayback(offline) {
                onlineCalls += 1
                throw AssertionError("a downloaded queue item must not enter online resolution")
            }

            assertEquals(0, onlineCalls)
            assertSame(offline, selected)
            assertEquals(lease.file.toURI(), selected.audio.url)
            assertEquals(bytes.toList(), java.io.File(selected.audio.url).readBytes().toList())
            assertTrue(selected.origin.local)
            assertEquals("source-qq", selected.origin.scriptId)
            assertEquals(resourceIdentity, selected.facts().resourceIdentity)
            store.releaseLease(lease.token)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun customAttemptAndExactRecoveryUseOnlyTheMatchingOfflineSourcePlatformAndResource() {
        val root = Files.createTempDirectory("coda-exact-custom-offline-playback").toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("123", "Title", "Artist", duration = 180_000L)
            val bytes = ByteArray(16_384) { (it % 113).toByte() }
            val meta = OfflineAudioQualityMeta(
                quality = AudioQuality.HiRes,
                mime = "audio/flac",
                sampleRate = 96_000,
                bitDepth = 24,
                channels = 2,
                bytes = bytes.size.toLong(),
                durationMs = track.duration,
                sourceId = "source-qq",
                sourcePlatform = MusicProvider.QQ,
                matchedTrackId = "qq:matched-42",
                sourceRevision = "source-grant-revision-1",
                requestedToken = "flac24bit",
                resourceIdentity = "verified-resource-42",
                fileId = "stable-file-42",
            )
            val staging = store.stagingFile("exact-source-123").apply { writeBytes(bytes) }
            store.commit(OfflineScope.CUSTOM_SOURCE, track, staging, meta)
            val lease = requireNotNull(store.acquireLease(OfflineScope.CUSTOM_SOURCE, track.id))
            val probed = OfficialAudio(
                url = lease.file.toURI(),
                quality = AudioQuality.HiRes,
                bytes = bytes.size.toLong(),
                verification = AudioVerification.Verified,
                specification = AudioSpecification("audio/flac", 96_000, 24, 2),
                durationMs = track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual,
            )
            val enabledSource = CustomAudioSource(
                id = "source-qq", name = "Third party", importedFrom = null, enabled = true,
                capabilities = mapOf("tx" to listOf("flac24bit")),
            )
            val preference = PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.Automatic)
            val exactOrigin = PlaybackOrigin(
                track = track,
                attempt = PlaybackAttempt.Custom,
                scriptId = "source-qq",
                customProvider = MusicProvider.QQ,
                matchedTrackId = "qq:matched-42",
                resourceIdentity = "verified-resource-42",
            )
            val recovery = StreamRecovery(customTarget = exactOrigin)
            val unpinnedCustomOrigin = PlaybackOrigin(track, attempt = PlaybackAttempt.Custom)
            val customLookup = offlinePlaybackLookup(
                PlaybackIntent.Normal, null, PlaybackSourceMode.Automatic, officialScope = "123",
                attempt = PlaybackAttempt.Custom, supplied = false, recovery = null,
                origin = unpinnedCustomOrigin, privateCloud = false,
            )
            val recoveryLookup = offlinePlaybackLookup(
                PlaybackIntent.Normal, null, PlaybackSourceMode.Automatic, officialScope = "123",
                attempt = PlaybackAttempt.Refresh, supplied = false, recovery = recovery,
                origin = exactOrigin, privateCloud = false,
            )
            assertTrue(customLookup.allowed)
            assertTrue(recoveryLookup.allowed)
            assertEquals(listOf(OfflineScope.CUSTOM_SOURCE), customLookup.scopes)
            val customScopes = recoveryLookup.scopes
            assertEquals(listOf(OfflineScope.CUSTOM_SOURCE), customScopes)
            assertTrue(lease.record.scope in customScopes)

            assertTrue(shouldResolveOfflinePlayback(
                PlaybackIntent.Normal, PlaybackAttempt.Custom, supplied = false, recovery = null,
                origin = unpinnedCustomOrigin, sourceMode = PlaybackSourceMode.Automatic, privateCloud = false,
            ))
            assertTrue(shouldResolveOfflinePlayback(
                PlaybackIntent.Normal, PlaybackAttempt.Refresh, supplied = false, recovery = recovery,
                origin = exactOrigin, sourceMode = PlaybackSourceMode.Automatic, privateCloud = false,
            ))
            assertFalse(shouldResolveOfflinePlayback(
                PlaybackIntent.Normal, PlaybackAttempt.Custom, supplied = true, recovery = null,
                origin = exactOrigin, sourceMode = PlaybackSourceMode.Automatic, privateCloud = false,
            ))
            assertFalse(shouldResolveOfflinePlayback(
                PlaybackIntent.Normal, PlaybackAttempt.Custom, supplied = false, recovery = null,
                origin = unpinnedCustomOrigin, sourceMode = PlaybackSourceMode.Official, privateCloud = false,
            ))
            assertTrue(offlinePlaybackLookup(
                PlaybackIntent.Normal, null, PlaybackSourceMode.Official, officialScope = "123",
                attempt = PlaybackAttempt.Custom, supplied = false, recovery = null,
                origin = exactOrigin, privateCloud = false,
            ).scopes.isEmpty())

            val revision: (String) -> String? = { id -> if (id == "source-qq") "source-grant-revision-1" else null }
            assertNotNull(resolveOfflineLease(
                lease, probed, preference, unpinnedCustomOrigin, listOf(enabledSource), revision,
            ))
            assertNotNull(resolveOfflineLease(lease, probed, preference, exactOrigin, listOf(enabledSource), revision))
            assertNull(resolveOfflineLease(
                lease, probed, preference, exactOrigin.copy(scriptId = "other-source"), listOf(enabledSource), revision,
            ))
            assertNull(resolveOfflineLease(
                lease, probed, preference, exactOrigin.copy(customProvider = MusicProvider.Netease), listOf(enabledSource), revision,
            ))
            assertNull(resolveOfflineLease(
                lease, probed, preference, exactOrigin.copy(resourceIdentity = "different-resource"), listOf(enabledSource), revision,
            ))
            assertNull(resolveOfflineLease(
                lease, probed, preference, exactOrigin.copy(matchedTrackId = "qq:other-recording"), listOf(enabledSource), revision,
            ))
            assertNull(resolveOfflineLease(
                lease, probed, preference, exactOrigin, listOf(enabledSource.copy(enabled = false)), revision,
            ))
            assertNull(resolveOfflineLease(
                lease, probed, preference, exactOrigin, listOf(enabledSource), { "revoked" },
            ))
            store.releaseLease(lease.token)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlineCustomSourceRequiresMatchingEnabledGrantRevisionAndActualPlatform() {
        val enabled = CustomAudioSource(
            id = "source-qq",
            name = "Third party",
            importedFrom = null,
            enabled = true,
            capabilities = mapOf("tx" to listOf("flac24bit")),
        )
        fun matches(currentRevision: String?, source: CustomAudioSource = enabled, platform: MusicProvider = MusicProvider.QQ) =
            customOfflineSourceAuthorityMatches(
                sourceId = "source-qq",
                sourceRevision = "source-grant-revision-1",
                sourcePlatform = platform,
                matchedTrackId = "qq:matched-42",
                enabledSources = listOf(source),
                currentSourceRevision = { currentRevision },
            )

        assertTrue(matches("source-grant-revision-1"))
        assertFalse("Revoking or changing a grant invalidates the saved authorization revision", matches("revoked"))
        assertFalse(matches("source-grant-revision-1", enabled.copy(enabled = false)))
        assertFalse("The matched provider must be the source's supported platform", matches(
            "source-grant-revision-1", platform = MusicProvider.Netease,
        ))
        assertFalse(matches(null))
        assertNotNull(enabled.capabilities["tx"])
    }

    @Test
    fun spatialResourceCompatibilityRequiresSpatializerFormatAndDecoderSupport() {
        val sixChannel = AudioSpecification("audio/flac", sampleRate = 48_000, bitsPerSample = 24, channels = 6)
        val spatial = OfficialAudio(java.net.URI("https://example.org/spatial"), AudioQuality.Spatial,
            specification = sixChannel, verification = AudioVerification.Verified)
        val ordinaryMultichannel = spatial.copy(quality = AudioQuality.HiRes)
        val stereoRoute = AudioOutputCapabilities(
            channels = 2,
            spatializerAvailable = true,
            spatializerEnabled = true,
            spatializerImmersiveAudioLevel = 1,
            spatializerSupportsStereo = true,
        )
        val surroundRoute = stereoRoute.copy(channels = 8, spatializerSupportsMultichannel = true)
        assertTrue(playbackResourceCompatibleWithOutput(
            spatial, stereoRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = true, decoderSupported = true,
        ))
        assertFalse(playbackResourceCompatibleWithOutput(
            spatial, stereoRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = false, decoderSupported = true,
        ))
        assertTrue(playbackResourceCompatibleWithOutput(
            spatial, surroundRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = true, decoderSupported = true,
        ))
        assertFalse(playbackResourceCompatibleWithOutput(
            spatial, surroundRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = false, decoderSupported = true,
        ))
        assertFalse(playbackResourceCompatibleWithOutput(
            spatial, surroundRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = true, decoderSupported = false,
        ))
        assertFalse(playbackResourceCompatibleWithOutput(
            spatial, surroundRoute, apiLevel = android.os.Build.VERSION_CODES.O,
            formatCanBeSpatialized = true, decoderSupported = true,
        ))
        assertTrue("six channels alone do not make a normal HiRes file spatial", playbackResourceCompatibleWithOutput(
            ordinaryMultichannel, stereoRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = false, decoderSupported = true,
        ))
    }

    @Test
    fun spatialFallbackKeepsUserPreferenceAndNeverReplacesAnExactResourceBinding() {
        val preference = PlaybackPreference(
            quality = AudioQuality.Spatial,
            highest = false,
            sourceMode = PlaybackSourceMode.Automatic,
            preferSpatialAudio = true,
        )
        val origin = PlaybackOrigin(Track("123", "Title", "Artist", duration = 180_000L))

        assertEquals(AudioQuality.HiRes, spatialFallbackQuality(preference, MusicProvider.Netease))
        assertEquals(AudioQuality.Spatial, preference.quality)
        assertTrue(preference.preferSpatialAudio)
        assertFalse(hasExactPlaybackResourceBinding(origin, null))
        assertTrue(hasExactPlaybackResourceBinding(origin.copy(requestedToken = "spatial-token"), null))
        assertTrue(hasExactPlaybackResourceBinding(origin.copy(resourceIdentity = "verified-spatial-resource"), null))
        assertTrue(hasExactPlaybackResourceBinding(origin, StreamRecovery(target = origin.copy(
            resourceIdentity = "recovery-pinned-resource",
        ))))
    }

    @Test
    fun offlineSpatialLeaseRemainsIdentityBoundButIsEvaluatedAgainstTheCurrentRoute() {
        val root = Files.createTempDirectory("coda-offline-spatial-route").toFile()
        try {
            val store = OfflineStore(root)
            val track = Track("123", "Title", "Artist", duration = 180_000L)
            val bytes = ByteArray(16_384) { (it % 97).toByte() }
            val meta = OfflineAudioQualityMeta(
                quality = AudioQuality.Spatial,
                mime = "audio/flac",
                sampleRate = 48_000,
                bitDepth = 24,
                channels = 6,
                bytes = bytes.size.toLong(),
                durationMs = track.duration,
            )
            val staging = store.stagingFile("spatial-offline").apply { writeBytes(bytes) }
            store.commit("123", track, staging, meta)
            val lease = requireNotNull(store.acquireLease("123", track.id))
            val probed = OfficialAudio(
                url = lease.file.toURI(),
                quality = AudioQuality.Spatial,
                bytes = bytes.size.toLong(),
                specification = meta.toSpecification(),
                durationMs = track.duration,
                durationEvidence = AudioHeader.DurationEvidence.Actual, verification = AudioVerification.Verified
            )
            val playback = requireNotNull(resolveOfflineLease(
                lease,
                probed,
                PlaybackPreference(AudioQuality.Spatial, highest = false),
                PlaybackOrigin(track),
                enabledSources = emptyList(),
                currentSourceRevision = { null },
            ))
            val narrowRoute = AudioOutputCapabilities(
                channels = 2,
                spatializerAvailable = true,
                spatializerEnabled = true,
                spatializerImmersiveAudioLevel = 1,
                spatializerSupportsStereo = true,
            )
            val surroundRoute = narrowRoute.copy(channels = 8, spatializerSupportsMultichannel = true)

            assertTrue(playback.offline)
            assertEquals("file", playback.audio.url.scheme)
            assertTrue(playbackResourceCompatibleWithOutput(
                playback.audio, narrowRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
                formatCanBeSpatialized = true, decoderSupported = true,
            ))
            assertTrue(playbackResourceCompatibleWithOutput(
                playback.audio, surroundRoute, apiLevel = android.os.Build.VERSION_CODES.S_V2,
                formatCanBeSpatialized = true, decoderSupported = true,
            ))
            store.releaseLease(lease.token)
        } finally {
            root.deleteRecursively()
        }
    }
}
