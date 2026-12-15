package org.feoearth.coda

import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.DefaultContentMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamingAudioCacheSerializationTest {
    @Test
    fun audioSpecificationCodecsSurviveCacheMetadataRoundTrip() {
        val original = AudioSpecification(
            mime = "audio/mp4a-latm",
            sampleRate = 48_000,
            channels = 2,
            codecs = "mp4a.40.2",
        )

        val mutations = AudioSpecificationCacheCodec.write(original, ContentMetadataMutations())
        val persisted = DefaultContentMetadata.EMPTY.copyWithMutationsApplied(mutations)
        val restored = AudioSpecificationCacheCodec.read(persisted)

        assertEquals(original, restored)
    }

    @Test
    fun missingCodecsMetadataRemainsCompatibleWithExistingCacheEntries() {
        val legacyMetadata = DefaultContentMetadata.EMPTY.copyWithMutationsApplied(
            ContentMetadataMutations()
                .set("coda.mime", "audio/flac")
                .set("coda.sample-rate", 96_000L)
                .set("coda.bits-per-sample", 24L)
                .set("coda.channels", 2L),
        )

        val restored = AudioSpecificationCacheCodec.read(legacyMetadata)

        assertEquals("audio/flac", restored?.mime)
        assertEquals(96_000, restored?.sampleRate)
        assertEquals(24, restored?.bitsPerSample)
        assertEquals(2, restored?.channels)
        assertNull(restored?.codecs)
    }
}
