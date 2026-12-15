package org.feoearth.coda

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

class PerformanceEquivalenceTest {

    @Test
    fun hashingAndHexMatchReferenceAcrossThreads() {
        val inputs = listOf(
            ByteArray(0),
            byteArrayOf(0, 1, 0x7f, 0x80.toByte(), 0xff.toByte()),
            "Coda Android 性能验证 corpus 🎵".toByteArray(Charsets.UTF_8),
            ByteArray(4097) { (it * 31 + 7).toByte() },
        )
        for (bytes in inputs) {
            val expectedSha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val expectedMd5Lower = MessageDigest.getInstance("MD5").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val expectedMd5Upper = expectedMd5Lower.uppercase(Locale.ROOT)
            val expectedSha1 = MessageDigest.getInstance("SHA-1").digest(bytes)

            assertEquals(expectedSha256, Hashing.sha256Hex(bytes))
            assertEquals(expectedMd5Lower, Hashing.md5Hex(bytes))
            assertEquals(expectedMd5Upper, Hashing.md5UpperHex(bytes))
            assertArrayEquals(expectedSha1, Hashing.sha1Bytes(bytes))
        }

        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 64).map { idx ->
                pool.submit(Callable {
                    val payload = "concurrent-payload-$idx-${"x".repeat(idx * 13)}".toByteArray()
                    val ref = MessageDigest.getInstance("SHA-256").digest(payload)
                        .joinToString("") { "%02x".format(it) }
                    assertEquals(ref, Hashing.sha256Hex(payload))
                })
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun lyricTextIdentityFastKeyMatchesUnicodeNfkdReference() {
        val diacriticMarks = Regex("\\p{M}+")
        fun referenceKey(text: String): String {
            val simplified = LyricTextIdentity.simplified(text)
            return buildString {
                Normalizer.normalize(simplified, Normalizer.Form.NFKD)
                    .replace(diacriticMarks, "")
                    .lowercase(Locale.ROOT)
                    .codePoints()
                    .filter { Character.isLetterOrDigit(it) }
                    .forEach { appendCodePoint(it) }
            }
        }

        val samples = listOf(
            "",
            "Hello, World! 2026 (Remastered)",
            "還記得你說家是唯一的城堡 隨着稻香河流繼續奔跑",
            "Café naïve Beyoncé — Déjà vu!",
            "Ｆｕｌｌｗｉｄｔｈ　ＡＳＣＩＩ　１２３４５",
            "澤野弘之 / 初音ミク & 米津玄師",
            "𠀀𠀁𠀂 Supplementary Ideographs 🎵",
            "   --- /// () [] 【】 《》   ",
        )
        for (sample in samples) {
            assertEquals("Mismatch for '$sample'", referenceKey(sample), LyricTextIdentity.key(sample))
        }
    }

    @Test
    fun floatToHalfBitsMatchesJdkFloat16Reference() {
        val jdkMethod = runCatching {
            java.lang.Float::class.java.getMethod("floatToFloat16", java.lang.Float.TYPE)
        }.getOrNull() ?: return

        val specialValues = floatArrayOf(
            0f, -0f, 1f, -1f, 0.5f, 0.33333334f, 0.0031308f,
            Float.MIN_VALUE, 1e-8f, 6.1035156e-5f, 65504f, 65519f, 65520f, 100000f,
            Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN,
        )
        for (v in specialValues) {
            val expected = (jdkMethod.invoke(null, v) as Short).toInt() and 0xffff
            val actual = FluidPixelPipeline.floatToHalfBits(v).toInt() and 0xffff
            if (v.isNaN()) {
                assertTrue((actual and 0x7c00) == 0x7c00 && (actual and 0x03ff) != 0)
            } else {
                assertEquals("Mismatch for $v", expected, actual)
            }
        }
        // Dense sweep across [0.0, 1.0] (10,001 points)
        for (i in 0..10_000) {
            val v = i / 10_000f
            val expected = (jdkMethod.invoke(null, v) as Short).toInt() and 0xffff
            val actual = FluidPixelPipeline.floatToHalfBits(v).toInt() and 0xffff
            assertEquals("Mismatch at $v", expected, actual)
        }
    }

    @Test
    fun fluidPixelPipelineMatchesReferenceGaussianAndFeathering() {
        val w = 72
        val h = 56
        val input = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val a = if (i % 19 == 0) 180 else 255
            val r = (x * 3 + y * 2) and 255
            val g = (255 - x * 2 + y * 5) and 255
            val b = (x * 7 xor y * 11) and 255
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }

        // Reference implementation identical to original FluidTexture.prepare
        val gaussian = FloatArray(85) { exp(-((it - 42f) / 14f).pow(2) / 2f) }.let { values ->
            val sum = values.sum()
            FloatArray(values.size) { values[it] / sum }
        }
        val linear = FloatArray(256) {
            val s = it / 255f
            if (s <= .04045f) s / 12.92f else ((s + .055f) / 1.055f).pow(2.4f)
        }
        fun refSrgb(x: Float) = if (x <= .0031308f) 12.92f * x else 1.055f * x.pow(1f / 2.4f) - .055f
        fun refByte(v: Float) = (v.coerceIn(0f, 1f) * 255f).roundToInt()
        fun refBlur(src: FloatArray, dst: FloatArray, horizontal: Boolean) {
            for (y in 0 until h) for (x in 0 until w) {
                val index = (y * w + x) * 3
                var r = 0f
                var g = 0f
                var b = 0f
                for (i in gaussian.indices) {
                    val step = i - gaussian.size / 2
                    val sx = if (horizontal) (x + step).coerceIn(0, w - 1) else x
                    val sy = if (horizontal) y else (y + step).coerceIn(0, h - 1)
                    val at = (sy * w + sx) * 3
                    val weight = gaussian[i]
                    r += src[at] * weight
                    g += src[at + 1] * weight
                    b += src[at + 2] * weight
                }
                dst[index] = r
                dst[index + 1] = g
                dst[index + 2] = b
            }
        }

        val refLayer = FloatArray(w * h * 3)
        val refScratch = FloatArray(refLayer.size)
        for (i in input.indices) {
            val px = input[i]
            val alpha = (px ushr 24) / 255f
            refLayer[i * 3] = linear[(px shr 16) and 255] * alpha
            refLayer[i * 3 + 1] = linear[(px shr 8) and 255] * alpha
            refLayer[i * 3 + 2] = linear[px and 255] * alpha
        }
        refBlur(refLayer, refScratch, horizontal = true)
        refBlur(refScratch, refLayer, horizontal = false)
        val refColors = IntArray(w * h)
        val refEdge = IntArray(w * h)
        val refMotif = IntArray(w * h)
        for (i in input.indices) {
            val r = refSrgb(refLayer[i * 3])
            val g = refSrgb(refLayer[i * 3 + 1])
            val b = refSrgb(refLayer[i * 3 + 2])
            val color = (refByte(r) shl 16) or (refByte(g) shl 8) or refByte(b)
            refColors[i] = (255 shl 24) or color
            val x = (i % w + .5f) / w
            val y = (i / w + .5f) / h
            val mx = minOf(x, 1f - x)
            val my = minOf(y, 1f - y)
            refEdge[i] = (refByte(fluidSmooth(0f, .24f, minOf(mx, my))) shl 24) or color
            refMotif[i] = (refByte(fluidSmooth(0f, .18f, mx) * fluidSmooth(0f, .18f, my)) shl 24) or color
        }

        val fastPixels = input.copyOf()
        val halfBuf = ByteBuffer.allocate(w * h * 8).order(ByteOrder.nativeOrder())
        FluidPixelPipeline.blurToSrgbAndHalf(fastPixels, w, h, halfBuf)
        val (fastEdge, fastMotif) = FluidPixelPipeline.buildFeatheredLayers(fastPixels, w, h)

        for (i in fastPixels.indices) {
            for (shift in intArrayOf(24, 16, 8, 0)) {
                val c1 = (refColors[i] ushr shift) and 255
                val c2 = (fastPixels[i] ushr shift) and 255
                assertTrue("Color channel diff at $i shift $shift: $c1 vs $c2", abs(c1 - c2) <= 1)

                val e1 = (refEdge[i] ushr shift) and 255
                val e2 = (fastEdge[i] ushr shift) and 255
                assertTrue("Edge channel diff at $i shift $shift: $e1 vs $e2", abs(e1 - e2) <= 1)

                val m1 = (refMotif[i] ushr shift) and 255
                val m2 = (fastMotif[i] ushr shift) and 255
                assertTrue("Motif channel diff at $i shift $shift: $m1 vs $m2", abs(m1 - m2) <= 1)
            }
        }
    }

    @Test
    fun offlineMetadataStoreIndexHandlesHitsMissesAndExternalDeletion() {
        val dir = Files.createTempDirectory("coda-meta-eq").toFile()
        try {
            val store = OfflineMetadataStore(dir)
            val urlHit = "https://p1.music.126.net/cover_a.jpg?param=384y384"
            val urlMiss = "https://p1.music.126.net/cover_missing.jpg"
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 9, 9, 9)

            assertNull(store.artworkFile(urlMiss))
            assertNull(store.artworkFile(urlHit))

            val saved = store.saveArtwork(urlHit, png)
            assertNotNull(saved)
            assertEquals(saved, store.artworkFile(urlHit))

            // Simulate external cache eviction / deletion on disk; lock-free index must self-heal.
            assertTrue(saved!!.delete())
            assertNull(store.artworkFile(urlHit))

            // Re-initialized store over existing files must rebuild its in-memory index accurately.
            val savedAgain = store.saveArtwork(urlHit, png)
            assertNotNull(savedAgain)
            val reloadedStore = OfflineMetadataStore(dir)
            assertEquals(savedAgain, reloadedStore.artworkFile(urlHit))
            assertNull(reloadedStore.artworkFile(urlMiss))

            reloadedStore.garbageCollect(emptyList())
            assertNull(reloadedStore.artworkFile(urlHit))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun coverUrlAndTimeTextMatchReferenceSemantics() {
        assertEquals(
            "https://p2.music.126.net/abc.jpg?param=128y128",
            coverUrl("http://p2.music.126.net/abc.jpg", 128),
        )
        assertEquals(
            "https://p2.music.126.net/abc.jpg?param=128y128",
            coverUrl("HTTP://P2.MUSIC.126.NET/abc.jpg", 128),
        )
        // Host suffix spoofing must NOT be rewritten
        val spoofed = "http://p2.music.126.net.example.com/abc.jpg"
        assertEquals(spoofed, coverUrl(spoofed, 128))
        val qq = "https://y.gtimg.cn/music/photo_new/T002R300x300M000001.jpg"
        assertEquals(qq, coverUrl(qq, 384))

        for (sec in listOf(0L, 1L, 9L, 10L, 59L, 60L, 61L, 599L, 600L, 601L, 3599L, 3661L)) {
            val ms = sec * 1_000L + 450L
            val expected = String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60)
            assertEquals(expected, timeText(ms))
        }
    }

    @Test
    fun spectrumAnalyzerRealFftMatchesComplexFftReference() {
        val size = 1024
        val rate = 44100
        val analyzer = SpectrumAnalyzer(size)
        analyzer.reset(rate)

        // Independent reference complex-FFT analyzer for exact comparison
        val refRe = FloatArray(size)
        val refIm = FloatArray(size)
        val refWin = FloatArray(size) { (.5 - .5 * kotlin.math.cos(2.0 * kotlin.math.PI * it / size)).toFloat() }
        val refCos = FloatArray(size / 2) { kotlin.math.cos(-2.0 * kotlin.math.PI * it / size).toFloat() }
        val refSin = FloatArray(size / 2) { kotlin.math.sin(-2.0 * kotlin.math.PI * it / size).toFloat() }
        val refMag = FloatArray(size / 2)
        val refComp = FloatArray(size / 2)
        val refLast = FloatArray(size / 2)
        val bandSpecs = arrayOf(
            intArrayOf(60, 250, -44, -20), intArrayOf(250, 800, -46, -26),
            intArrayOf(800, 2500, -62, -36), intArrayOf(2500, 8000, -72, -50),
            intArrayOf(40, 120, -44, -18), intArrayOf(120, 300, -44, -20), intArrayOf(300, 800, -46, -26),
            intArrayOf(800, 2000, -60, -34), intArrayOf(2000, 5000, -68, -44), intArrayOf(5000, 12000, -76, -54),
        )
        val widthHz = rate.toFloat() / size
        val bFirst = IntArray(bandSpecs.size) { (bandSpecs[it][0] / widthHz).toInt().coerceAtLeast(1) }
        val bEnd = IntArray(bandSpecs.size) { (bandSpecs[it][1] / widthHz).toInt().coerceAtMost(size / 2 - 1) }
        val bLow = FloatArray(bandSpecs.size) { bandSpecs[it][2].toFloat() }
        val bUp = FloatArray(bandSpecs.size) { bandSpecs[it][3].toFloat() }
        val bLvl = FloatArray(bandSpecs.size)
        val refOnset = Array(4) { SpectrumOnsetDetector() }

        val bits = Integer.numberOfTrailingZeros(size)
        for (hopIdx in 0 until 20) {
            val samples = FloatArray(size) { i ->
                val phase = (hopIdx * 512 + i).toDouble()
                (kotlin.math.sin(phase * 0.03) * 0.45 +
                    kotlin.math.sin(phase * 0.17) * 0.25 +
                    kotlin.math.sin(phase * 0.61) * 0.15).toFloat()
            }
            val actual = analyzer.analyze(samples, 512)

            for (i in 0 until size) {
                val rev = Integer.reverse(i) ushr (Int.SIZE_BITS - bits)
                refRe[rev] = samples[i] * refWin[i]
                refIm[rev] = 0f
            }
            var w = 2
            while (w <= size) {
                val half = w / 2
                val step = size / w
                for (st in 0 until size step w) {
                    for (off in 0 until half) {
                        val l = st + off; val r = l + half
                        val c = refCos[off * step]; val s = refSin[off * step]
                        val re = refRe[r] * c - refIm[r] * s
                        val im = refRe[r] * s + refIm[r] * c
                        refRe[r] = refRe[l] - re; refIm[r] = refIm[l] - im
                        refRe[l] = refRe[l] + re; refIm[l] = refIm[l] + im
                    }
                }
                w *= 2
            }
            for (bin in 1 until size / 2) {
                val mag = kotlin.math.sqrt(refRe[bin] * refRe[bin] + refIm[bin] * refIm[bin]) / size
                refMag[bin] = mag
                refComp[bin] = kotlin.math.ln1p(mag * 1000f)
            }
            val dt = 512f / rate
            val attack = fluidResponse(dt, .03f)
            val release = fluidResponse(dt, .16f)
            val rise = fluidResponse(dt, .15f)
            val fall = fluidResponse(dt, .5f)
            var refBass = 0f
            var refMelody = 0f
            for (i in bandSpecs.indices) {
                var mean = 0f; var flux = 0f
                for (bin in bFirst[i]..bEnd[i]) {
                    mean += refMag[bin]
                    if (i < 4) flux += (refComp[bin] - refLast[bin]).coerceAtLeast(0f)
                }
                val bins = bEnd[i] - bFirst[i] + 1
                val db = 20f * kotlin.math.log10((mean / bins).coerceAtLeast(1e-9f))
                if (i < 4) {
                    val peak = refOnset[i].advance(flux / bins, db > -70f, dt)
                    if (i == 0) refBass = peak
                    if (i == 1 || i == 2) refMelody = maxOf(refMelody, peak)
                }
                if (db > -95f) {
                    bUp[i] += if (db > bUp[i]) (db - bUp[i]) * rise else -dt
                    bLow[i] += if (db < bLow[i]) (db - bLow[i]) * fall else dt
                    if (bUp[i] - bLow[i] > 42f) bLow[i] = bUp[i] - 42f
                    if (bUp[i] - bLow[i] < 6f) {
                        val c = (bUp[i] + bLow[i]) * .5f
                        bUp[i] = c + 3f; bLow[i] = c - 3f
                    }
                }
                val target = if (bUp[i] > -70f) ((db - bLow[i]) / (bUp[i] - bLow[i])).coerceIn(0f, 1f) else 0f
                bLvl[i] += (target - bLvl[i]) * if (target > bLvl[i]) attack else release
            }
            refComp.copyInto(refLast)

            for (b in 0 until PLAYBACK_BANDS) {
                assertEquals("hop=$hopIdx band=$b", bLvl[b + 4], actual[b], 1e-4f)
            }
            assertEquals("hop=$hopIdx bass", refBass, analyzer.bass, 1e-4f)
            assertEquals("hop=$hopIdx melody", refMelody, analyzer.melody, 1e-4f)
        }
    }

    @Test
    fun fluidShaderUniformsMatchOriginalAgslMath() {
        val motion = FluidMotion()
        val levels = floatArrayOf(0.8f, 0.6f, 0.5f, 0.4f, 0.3f, 0.25f)
        repeat(40) { motion.advance(0.016f, levels, bass = 0.7f, onset = 0.5f, flowing = true) }

        val w = 1080f
        val h = 2400f
        val curW = 320f; val curH = 320f
        val prevW = 280f; val prevH = 320f
        val u = FluidShaderUniforms()
        u.compute(w, h, curW, curH, prevW, prevH, blend = 0.45f, motion = motion, dark = 0.85f, contrast = true)

        val t = motion.time.toFloat()
        val lowSwell = motion.bands[0] * 0.6f + motion.bands[1] * 0.4f
        val expectedFold = 0.065f + motion.energy * 0.02f + lowSwell * 0.08f +
            motion.pulse * 0.06f + motion.melody * 0.04f + motion.melodyPulse * 0.028f
        assertEquals(expectedFold, u.fold, 1e-6f)
        assertEquals(motion.detail * 0.008f, u.detailScale, 1e-6f)
        assertEquals(0.98f + (0.73f - 0.98f) * 0.85f, u.darkScale, 1e-6f)
        assertEquals(0f, u.colorAllowance, 1e-6f) // contrast=true => (1 - 1) == 0

        // Verify lens center and local transform match original AGSL equations
        val shortSide = minOf(w, h)
        val aspectX = w / shortSide; val aspectY = h / shortSide
        for (i in 0 until PLAYBACK_BANDS) {
            val level = motion.bands[i]
            val base = i shl 2
            assertEquals(level, u.lensA[base + 2], 1e-6f)
            if (level >= 0.001f) {
                val hx = FluidShaderUniforms.LensHomeX[i]
                val hy = FluidShaderUniforms.LensHomeY[i]
                val ox = hx - 0.5f; val oy = hy - 0.5f
                val olen = kotlin.math.hypot(ox, oy)
                val phase = i * 1.7f
                val refCx = hx + kotlin.math.sin(t * 0.07f + phase) * 0.07f + (ox / olen) * level * 0.12f
                val refCy = hy + kotlin.math.cos(t * 0.06f + phase * 1.3f) * 0.07f + (oy / olen) * level * 0.12f
                assertEquals(refCx, u.lensA[base], 1e-5f)
                assertEquals(refCy, u.lensA[base + 1], 1e-5f)
                val refRadius = FluidShaderUniforms.LensRadius[i] * (0.9f + level * 0.15f)
                assertEquals(1f / (refRadius * refRadius), u.lensA[base + 3], 1e-5f)
                assertEquals(1f / (1f + level * 0.60f), u.lensB[base + 2], 1e-6f)
                assertEquals(1f + level * 0.20f, u.lensB[base + 3], 1e-6f)
            }
        }
        assertEquals(1f / aspectX, u.invAspectX, 1e-6f)
        assertEquals(1f / aspectY, u.invAspectY, 1e-6f)
    }

    @Test
    fun karaokeEvaluatePhaseMatchesImmutablePhase() {
        val timing = KaraokeGlyphTiming(
            start = 0, end = 1, startsAt = 1.0, endsAt = 2.4,
            whitespace = false, toneStart = 1.0, toneEnd = 2.4, toneIndex = 0, toneCount = 1,
        )
        val mutable = MutableKaraokeGlyphPhase()
        for (reduced in listOf(false, true)) {
            for (step in 0..40) {
                val time = 0.5 + step * 0.08
                val expected = timing.phase(time, reduced)
                timing.evaluatePhase(time, reduced, mutable)
                assertEquals(expected.reveal, mutable.reveal, 1e-6f)
                assertEquals(expected.lift, mutable.lift, 1e-6f)
                assertEquals(expected.emphasis, mutable.emphasis, 1e-6f)
                assertEquals(expected.glow, mutable.glow, 1e-6f)
            }
        }
    }

    @Test
    fun lyricsHandRolledParsersPreserveAllEdgeCases() {
        val lrc = "\uFEFF[offset:100]\n[00:01.2][00:10.50]Hello World\n[00:02.000]<00:02.000>Hi <00:02.500>there\n[00:03.00]作词：方文山\n"
        val lrcRows = Lyrics.parseLrcRows(lrc)
        assertEquals(4, lrcRows.size)
        assertEquals(1300L, lrcRows[0].time)
        assertEquals("Hello World", lrcRows[0].text)
        assertEquals(2100L, lrcRows[1].time)
        assertEquals(2, lrcRows[1].syllables.size)
        assertEquals("Hi ", lrcRows[1].syllables[0].text)
        assertEquals(500L, lrcRows[1].syllables[0].duration)
        assertEquals(10600L, lrcRows[3].time)

        val yrc = "\uFEFF[1000,2000](1000,500,0)你(1500,500,0)好\n[3000,1500]<0,400,0>世<400,600,0>界\n"
        val timed = Lyrics.parseTimedRows(yrc)
        assertEquals(2, timed.size)
        assertEquals("你好", timed[0].text)
        assertEquals(1000L, timed[0].syllables[0].time)
        assertEquals(500L, timed[0].syllables[0].duration)
        assertEquals("世界", timed[1].text)
        assertEquals(3000L, timed[1].syllables[0].time)
        assertEquals(3400L, timed[1].syllables[1].time)
    }

    @Test
    fun wave3InterludeRomanizationAndPausedClockMatchReference() {
        val refInterlude = Regex("""^[.…．。]{3,}$|^…{1,2}$""")
        for (sample in listOf("", " ", ".", "..", "...", "…", "……", " . . . ", "。。。", "．．．", "a...", "...b", "你好")) {
            val expected = refInterlude.matches(sample.trim().filterNot(Char::isWhitespace))
            assertEquals("sample='$sample'", expected, isInterludeText(sample))
        }

        assertFalse(LyricRomanization.isJapanese(listOf("夜曲", "稻香", "Hello World")))
        assertTrue(LyricRomanization.isJapanese(listOf("ありがとう", "さようなら", "おはよう")))
        assertTrue(LyricRomanization.isJapanese(listOf("こんにちは", "Hello", "World", "Test", "Line")))
        assertFalse(LyricRomanization.isJapanese(listOf("こんにちは", "A", "B", "C", "D", "E")))

        val paused = LyricPlaybackClock(revision = 2, rate = 0.0, anchor = 12.5, sampledAt = 1_000L, duration = 200.0)
        val resampledSame = paused.resample(12.5, rate = 0.0, duration = 200.0, atNanos = 5_000_000L, discontinuity = false)
        assertTrue("Paused identical resample should return same instance", resampledSame === paused)
        val resampledSeek = paused.resample(12.5, rate = 0.0, duration = 200.0, atNanos = 5_000_000L, discontinuity = true)
        assertEquals(3, resampledSeek.revision)
    }

    @Test
    fun secondAuditBareCrLyricsAndPlatformSearchCacheConsistency() {
        // Bare '\r' line endings must split identically to String.lineSequence()
        val crLrc = "[00:01.00]Line One\r[00:02.00]Line Two\r\n[00:03.00]Line Three"
        val lrcRows = Lyrics.parseLrcRows(crLrc)
        assertEquals(listOf("Line One", "Line Two", "Line Three"), lrcRows.map(LyricLine::text))

        val crYrc = "[1000,500](1000,500,0)甲\r[2000,500](2000,500,0)乙"
        val yrcRows = Lyrics.parseTimedRows(crYrc)
        assertEquals(listOf("甲", "乙"), yrcRows.map(LyricLine::text))

        // DownloadedLibrary search index must include downloadPlatform when same Track exists under different scopes
        val sharedTrack = Track(
            id = "netease:999999",
            title = "Shared Title",
            artist = "Shared Artist",
            album = "Shared Album",
            artwork = null,
            duration = 180_000L,
        )
        val recNetease = OfflineAudioRecord(
            assetId = "asset-ne",
            scope = "netease-1",
            track = sharedTrack,
            relativePath = "ne/a.flac",
            meta = OfflineAudioQualityMeta(AudioQuality.Lossless, bytes = 1000L),
            collections = setOf(OfflineStore.MANUAL_OWNER),
            downloadedAt = 1L,
        )
        val recQQ = recNetease.copy(assetId = "asset-qq", scope = "qq-1")
        val lib = DownloadedLibrary(listOf(recNetease, recQQ), emptyList())
        assertEquals(1, DownloadSort.Original.tracks(lib.songs, MusicProvider.Netease.label).size)
        assertEquals(1, DownloadSort.Original.tracks(lib.songs, MusicProvider.QQ.label).size)
    }
}
