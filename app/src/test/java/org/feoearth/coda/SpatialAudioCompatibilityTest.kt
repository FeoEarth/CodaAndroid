package org.feoearth.coda

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialAudioCompatibilityTest {
    private fun output(
        channels: Int = 2,
        routeSignature: String = "",
        available: Boolean = true,
        enabled: Boolean = true,
        immersiveLevel: Int = 1,
        stereo: Boolean = true,
        multichannel: Boolean = channels >= 6,
        eightChannel: Boolean = false,
    ) = AudioOutputCapabilities(
        channels = channels,
        routeSignature = routeSignature,
        spatializerAvailable = available,
        spatializerEnabled = enabled,
        spatializerImmersiveAudioLevel = immersiveLevel,
        spatializerSupportsStereo = stereo,
        spatializerSupportsMultichannel = multichannel,
        spatializerSupportsEightChannel = eightChannel,
    )

    private fun compatible(
        output: AudioOutputCapabilities,
        specification: AudioSpecification?,
        apiLevel: Int = Build.VERSION_CODES.S_V2,
        formatCanBeSpatialized: Boolean = true,
        decoderSupported: Boolean = true,
    ) = isSpatialAudioCompatible(
        output = output,
        specification = specification,
        apiLevel = apiLevel,
        formatCanBeSpatialized = formatCanBeSpatialized,
        decoderSupported = decoderSupported,
    )

    @Test
    fun spatializerApiIsGatedBelowAndroid12AndEnabledAtApi32() {
        val output = output(channels = 2)
        val stereo = AudioSpecification("audio/flac", sampleRate = 48_000, bitsPerSample = 24, channels = 2)

        assertFalse(compatible(output, stereo, apiLevel = Build.VERSION_CODES.O))
        assertFalse(compatible(output, stereo, apiLevel = Build.VERSION_CODES.S))
        assertTrue(compatible(output, stereo, apiLevel = Build.VERSION_CODES.S_V2))
    }

    @Test
    fun spatializerMustBeAvailableEnabledAndHaveAnImmersiveMode() {
        val stereo = AudioSpecification("audio/flac", sampleRate = 48_000, channels = 2)

        assertFalse(compatible(output(available = false), stereo))
        assertFalse(compatible(output(enabled = false), stereo))
        assertFalse(compatible(output(immersiveLevel = 0), stereo))
        assertTrue(compatible(output(), stereo))
    }

    @Test
    fun spatialFormatAndSupportedDecoderAreBothRequired() {
        val stereo = AudioSpecification("audio/flac", sampleRate = 48_000, channels = 2)

        assertFalse(compatible(output(), stereo, formatCanBeSpatialized = false))
        assertFalse(compatible(output(), stereo, decoderSupported = false))
        assertFalse(compatible(output(), null))
        assertTrue(compatible(output(), stereo))
    }

    @Test
    fun spatializerCanRenderMultichannelResourcesOnStereoRoutesWhenFormatIsSupported() {
        val sixChannelSpatial = AudioSpecification("audio/flac", sampleRate = 48_000, channels = 6)
        val stereoSpatial = sixChannelSpatial.copy(channels = 2)
        val surroundRoute = output(channels = 8, multichannel = true)
        val stereoRoute = output(channels = 2, multichannel = false)

        assertTrue(compatible(surroundRoute, sixChannelSpatial))
        assertTrue(compatible(stereoRoute, sixChannelSpatial))
        assertFalse(compatible(stereoRoute, sixChannelSpatial, formatCanBeSpatialized = false))
        assertTrue(compatible(stereoRoute, stereoSpatial))
    }

    @Test
    fun switchingBetweenSameChannelRoutesStillChangesTheCapabilitySnapshot() {
        val speaker = output(channels = 2, routeSignature = "speaker:1")
        val headset = output(channels = 2, routeSignature = "headset:2", enabled = false)

        assertEquals(speaker.channels, headset.channels)
        assertFalse(speaker == headset)
        assertTrue(compatible(speaker, AudioSpecification("audio/flac", 48_000, channels = 2)))
        assertFalse(compatible(headset, AudioSpecification("audio/flac", 48_000, channels = 2)))
    }

    @Test
    fun multichannelMetadataAloneDoesNotClassifyAnOrdinaryResourceAsSpatial() {
        val multichannel = AudioSpecification("audio/flac", sampleRate = 48_000, channels = 6)
        val capableOutput = output(channels = 8, multichannel = true)

        assertTrue(compatible(capableOutput, multichannel))
        assertFalse(isSpatialResourceCompatible(
            quality = AudioQuality.HiRes,
            output = capableOutput,
            specification = multichannel,
            apiLevel = Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = true,
            decoderSupported = true,
        ))
        assertTrue(isSpatialResourceCompatible(
            quality = AudioQuality.Spatial,
            output = capableOutput,
            specification = multichannel,
            apiLevel = Build.VERSION_CODES.S_V2,
            formatCanBeSpatialized = true,
            decoderSupported = true,
        ))
    }

    @Test
    fun spatialStreamModesRequireSpatializerAndMatchingOutputProfile() {
        assertTrue(output(channels = 8, eightChannel = true).spatialTypes.containsAll(listOf("c512", "c51", "ste2", "ste")))
        assertEquals(listOf("ste2", "ste", "aac2", "aac"), output(channels = 2, multichannel = false).spatialTypes)
        assertTrue(output(channels = 8, enabled = false).spatialTypes.isEmpty())
        assertTrue(output(channels = 8, multichannel = false).spatialTypes.none { it == "c512" || it == "c51" })
    }

    @Test
    fun stereoRouteExposesMultichannelSpatialModesWhenPlatformProbeSupportsThem() {
        val stereoRouteWithMultichannelSupport = output(channels = 2, multichannel = true)

        assertTrue(stereoRouteWithMultichannelSupport.spatialTypes.contains("c51"))
        assertFalse(stereoRouteWithMultichannelSupport.spatialTypes.contains("c512"))
        assertTrue(compatible(
            stereoRouteWithMultichannelSupport,
            AudioSpecification("audio/flac", sampleRate = 48_000, channels = 6),
            formatCanBeSpatialized = true,
        ))
    }

    @Test
    fun eightChannelSpatialModeRequiresItsOwnCapabilityProbe() {
        val sixChannelOnly = output(channels = 2, multichannel = true)
        val eightChannelProbe = output(channels = 2, multichannel = true, eightChannel = true)

        assertFalse(sixChannelOnly.spatialTypes.contains("c512"))
        assertTrue(eightChannelProbe.spatialTypes.contains("c512"))
        assertTrue(eightChannelProbe.spatialTypes.contains("c51"))
    }

    @Test
    fun routeSnapshotKeepsItsOwnFormatProbeAcrossRoutingChanges() {
        val specification = AudioSpecification("audio/flac", sampleRate = 48_000, channels = 6)
        PlaybackOutput.update(
            devices = emptyList(),
            spatializerAvailable = true,
            spatializerEnabled = true,
            immersiveAudioLevel = 1,
            stereoSpatializationSupported = true,
            multichannelSpatializationSupported = true,
            formatProbe = { true },
        )
        val firstRoute = PlaybackOutput.snapshot()
        PlaybackOutput.update(
            devices = emptyList(),
            spatializerAvailable = true,
            spatializerEnabled = true,
            immersiveAudioLevel = 1,
            stereoSpatializationSupported = true,
            multichannelSpatializationSupported = false,
            formatProbe = { false },
        )

        assertTrue(firstRoute.canBeSpatialized(specification))
        assertFalse(PlaybackOutput.snapshot().canBeSpatialized(specification))
        PlaybackOutput.update(emptyList())
    }

    @Test
    fun routeUpdatePublishesEightChannelModeOnlyAfterItsDedicatedProbe() {
        try {
            PlaybackOutput.update(
                devices = emptyList(),
                spatializerAvailable = true,
                spatializerEnabled = true,
                immersiveAudioLevel = 1,
                multichannelSpatializationSupported = true,
            )
            assertTrue(PlaybackOutput.current.spatialTypes.contains("c51"))
            assertFalse(PlaybackOutput.current.spatialTypes.contains("c512"))

            PlaybackOutput.update(
                devices = emptyList(),
                spatializerAvailable = true,
                spatializerEnabled = true,
                immersiveAudioLevel = 1,
                multichannelSpatializationSupported = true,
                eightChannelSpatializationSupported = true,
            )
            assertTrue(PlaybackOutput.current.spatialTypes.containsAll(listOf("c51", "c512")))
        } finally {
            PlaybackOutput.update(emptyList())
        }
    }

    @Test
    fun formatProbeFallsBackForExceptionsButDoesNotSwallowErrors() {
        val specification = AudioSpecification("audio/flac", sampleRate = 48_000, channels = 2)
        val recoverable = PlaybackOutputSnapshot(output(), { throw IllegalStateException("platform probe failed") }, 1L)
        assertFalse(recoverable.canBeSpatialized(specification))

        val fatal = PlaybackOutputSnapshot(output(), { throw AssertionError("fatal probe failure") }, 2L)
        var snapshotErrorPropagated = false
        try {
            fatal.canBeSpatialized(specification)
        } catch (error: AssertionError) {
            snapshotErrorPropagated = error.message == "fatal probe failure"
        }
        assertTrue(snapshotErrorPropagated)

        try {
            PlaybackOutput.update(emptyList(), formatProbe = { throw IllegalStateException("platform probe failed") })
            assertFalse(PlaybackOutput.canBeSpatialized(specification))
            PlaybackOutput.update(emptyList(), formatProbe = { throw AssertionError("fatal probe failure") })
            var outputErrorPropagated = false
            try {
                PlaybackOutput.canBeSpatialized(specification)
            } catch (error: AssertionError) {
                outputErrorPropagated = error.message == "fatal probe failure"
            }
            assertTrue(outputErrorPropagated)
        } finally {
            PlaybackOutput.update(emptyList())
        }
    }

    @Test
    fun decoderCapabilityFallsBackForExceptionsButDoesNotSwallowErrors() {
        assertFalse(audioDecoderCapabilityOrFalse { throw IllegalStateException("codec query failed") })
        var propagated = false
        try {
            audioDecoderCapabilityOrFalse { throw AssertionError("fatal codec failure") }
        } catch (error: AssertionError) {
            propagated = error.message == "fatal codec failure"
        }
        assertTrue(propagated)
    }
}
