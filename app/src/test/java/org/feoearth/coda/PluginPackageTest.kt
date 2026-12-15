// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginPackageTest {
    @get:Rule val tmp = TemporaryFolder()
    private val packages by lazy { PluginPackages(tmp.root) }
    private val source = "https://example.org/index.json"
    private val location = "https://example.org/files/demo"
    private val manifest = """{"coda":1,"id":"demo","version":"1.2.0","main":"index.js","name":{"en":"Demo","zh-Hans":"示例"},
        "host":">=0.1.6 <1","permissions":["net"],"hosts":["*.example.org"],
        "sources":[{"id":"demo.1","name":"Example","requires":["search@1"]}]}"""
    private val base = mapOf("plugin.json" to manifest.toByteArray(), "index.js" to "void 0".toByteArray())

    private fun zip(files: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            files.forEach { (key, value) ->
                zip.putNextEntry(ZipEntry(key))
                zip.write(value)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun stage(files: Map<String, ByteArray>): StagedPlugin =
        (packages.inspect(zip(files).inputStream(), "index.json") as PluginImport.Bundle).staged

    private fun index(hash: String? = null, url: String = source, version: String = "1.2.0") = PluginIndex(
        url, "Demo", listOf(PluginIndexEntry("demo", "Demo", version, null, null, location, hash, url)), 1L,
    )

    private fun sha(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it) }

    @Test fun manifestRequiresSupportedCapabilitiesPermissionsAndVersions() {
        requirePluginHost(">=0.1.8 <0.1.9")
        val valid = PluginManifest.parse(JSONObject(manifest))
        assertTrue(valid.allowsHost("EXAMPLE.ORG"))
        assertTrue(valid.allowsHost("cdn.example.org"))
        assertFalse(valid.allowsHost("badexample.org"))
        assertTrue(isNewerPluginVersion("1.10.0-beta", "1.9"))
        assertFalse(isNewerPluginVersion("1.10", "1.10.0-alpha"))
        assertEquals(valid, PluginManifest.parse(valid.toJson()))
        val bad = listOf(
            manifest.replace("search@1", "search@2"), manifest.replace("\"net\"", "\"shell\""),
            manifest.replace("demo.1", "invalid/"), manifest.replace("1.2.0", "1.2.3.4"),
            manifest.replace("index.js", ".hidden/index.js"), manifest.replace("\"demo\"", "\"Bad\""),
            manifest.replace("*.example.org", "https://example.org/api"),
            manifest.replace(">=0.1.6", ">=0.1.9"), manifest.replace(">=0.1.6", ">=oops"),
            manifest.replace("index.js", "dir/../index.js"),
            manifest.replace("index.js", "index.json"), manifest.replace("1.2.0", "-1"),
            manifest.replace("\"coda\":1", "\"coda\":2"),
        )
        bad.forEach { json -> assertThrows(Exception::class.java) { PluginManifest.parse(JSONObject(json)) } }
        val duplicate = JSONObject(manifest)
        duplicate.getJSONArray("sources").apply { put(get(0)) }
        assertThrows(Exception::class.java) { PluginManifest.parse(duplicate) }
    }

    @Test fun intakeDispatchesByBytesAndBindsEachSubscription() {
        val lx = "/** @name test */\nconst value = 1"
        val store = PluginPackages(tmp.root) { url, _ ->
            when (url) {
                source -> index().json().toString().byteInputStream()
                location -> zip(base).inputStream()
                else -> lx.byteInputStream()
            }
        }
        val remote = (store.inspectUrl(source) as PluginImport.Subscription).index
        val local = (store.inspect(remote.json().toString().byteInputStream(), "index.js") as PluginImport.Subscription).index
        assertTrue(local.url.startsWith("local:"))
        assertEquals(lx, (store.inspect(lx.byteInputStream(), "file.codaplugin") as PluginImport.Lx).script)
        assertEquals(lx, (store.inspectUrl("https://example.org/package") as PluginImport.Lx).script)
        assertThrows(IOException::class.java) { store.inspectUrl("http://example.org") }
        assertThrows(Exception::class.java) { store.inspect("<!doctype html>".byteInputStream(), "demo.js") }
        assertThrows(Exception::class.java) { store.inspect(manifest.byteInputStream(), "plugin.json") }
        assertEquals("demo", (store.inspectUrl(location) as PluginImport.Bundle).staged.manifest.id)
        store.subscribe(remote)
        store.subscribe(local)
        val restored = PluginPackages(tmp.root)
        assertEquals(setOf(remote, local), restored.indexes().toSet())
        assertEquals(source, store.stage(remote.entries.single()).indexUrl)
        assertEquals(local.url, store.stage(local.entries.single()).indexUrl)
        restored.remove(source)
        assertEquals(listOf(local), PluginPackages(tmp.root).indexes())
    }

    @Test fun sameNamedLocalIndexesAndFailedRefreshDoNotReplaceOtherSubscriptions() {
        val store = PluginPackages(tmp.root) { _, _ -> """{"plugins":["bad"]}""".byteInputStream() }
        val first = index()
        val alternate = index(version = "2")
        store.subscribe(first)
        for (document in listOf(first, alternate)) {
            val item = store.inspect(document.json().toString().byteInputStream(), "index.json") as PluginImport.Subscription
            store.subscribe(item.index)
        }
        assertThrows(Exception::class.java) { store.refresh(first.url) }
        val restored = PluginPackages(tmp.root).indexes()
        assertEquals(3, restored.size)
        assertTrue(first in restored)
        assertEquals(2, restored.count { it.url.startsWith("local:") })
    }

    @Test fun updateUrlMatchesIdAndRequiresHttps() {
        val installed = PluginManifest.parse(JSONObject(manifest).put("updateURL", source))
        var offer = JSONObject().put("version", "1.3").put("url", location)
        val store = PluginPackages(tmp.root) { url, _ ->
            assertEquals(source, url)
            offer.toString().byteInputStream()
        }
        val entry = requireNotNull(store.offer(installed))
        assertEquals("demo", entry.id)
        assertEquals("1.3", entry.version)
        assertNull(entry.indexUrl)
        offer.put("version", "1.2")
        assertNull(store.offer(installed))
        offer = offer.put("version", "2").put("id", "foreign")
        assertThrows(Exception::class.java) { store.offer(installed) }
        offer.put("id", "demo").put("url", "http://example.org")
        assertThrows(Exception::class.java) { store.offer(installed) }
    }

    @Test fun mismatchRefreshesOnlySelectedIndexOnceAndNeverDropsTheHash() {
        val zip = zip(base)
        val stale = index("0".repeat(64))
        val calls = mutableListOf<Pair<String, Boolean>>()
        var fresh = index(sha(zip))
        val store = PluginPackages(tmp.root) { url, retry ->
            calls.add(url to retry)
            if (url == source) fresh.json().toString().byteInputStream() else zip.inputStream()
        }
        store.subscribe(stale)
        store.subscribe(index(url = "https://other.org/index", version = "9"))
        val staged = store.stage(stale.entries.single())
        assertEquals(source, staged.indexUrl)
        assertEquals(listOf(location to false, source to true, location to true), calls)
        assertEquals(sha(zip), PluginPackages(tmp.root).indexes().single { it.url == source }.entries.single().sha256)
        calls.clear()
        fresh = stale
        assertThrows(IOException::class.java) { store.stage(stale.entries.single()) }
        assertEquals(3, calls.size)
        calls.clear()
        fresh = index(null)
        assertThrows(IOException::class.java) { store.stage(stale.entries.single()) }
        assertEquals(2, calls.size)
        assertThrows(Exception::class.java) { store.stage(index(version = "9").entries.single()) }
        assertThrows(Exception::class.java) { store.stage(index().entries.single().copy(id = "other")) }
    }

    @Test fun staleCdnRetryStagesAnUpdateWithoutChangingTheInstalledPlugin() {
        val old = stage(base)
        packages.promote(old, null)
        val next = zip(base + ("plugin.json" to manifest.replace("1.2.0", "1.2.1").toByteArray()))
        val current = index(sha(next), version = "1.2.1")
        val requests = mutableListOf<Pair<String, Boolean>>()
        val store = PluginPackages(tmp.root) { url, fresh ->
            requests.add(url to fresh)
            when {
                url == source -> current.json().toString().byteInputStream()
                fresh -> next.inputStream()
                else -> zip(base).inputStream()
            }
        }
        store.subscribe(current)
        val update = store.stage(current.entries.single())
        assertEquals(listOf(location to false, source to true, location to true), requests)
        assertEquals("1.2.1", update.manifest.version)
        assertEquals(location, update.origin)
        assertEquals(source, update.indexUrl)
        assertEquals(old.manifest, store.verify("demo", old.digest, null))
        store.discard(update)
        assertTrue(tmp.root.resolve("staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun failedRetryNeverReplacesCatalogOrDowngradesTheSelection() {
        val current = index("a".repeat(64), version = "2.0")
        var fresh = index("b".repeat(64), version = "2.0")
        val store = PluginPackages(tmp.root) { url, _ ->
            if (url == source) fresh.json().toString().byteInputStream() else zip(base).inputStream()
        }
        store.subscribe(current)
        for (retry in listOf(fresh, index(sha(zip(base))), index(null))) {
            fresh = retry
            val error = assertThrows(PackageReadFailure::class.java) { store.stage(current.entries.single()) }
            assertEquals("package-hash", error.code)
            assertEquals("demo", error.pluginId)
            assertEquals(current, store.indexes().single())
            assertTrue(tmp.root.resolve("staging").listFiles().orEmpty().isEmpty())
        }
        assertThrows(PackageReadFailure::class.java) { store.refresh(source) }
        assertEquals(current, store.indexes().single())
    }

    @Test fun truncatedDownloadRetriesOnlyOnceAndRejectsAnHtmlSuccessPageBeforeStaging() {
        val archive = zip(base)
        val calls = mutableListOf<Boolean>()
        var bytes = archive
        val store = PluginPackages(tmp.root) { _, fresh ->
            calls += fresh
            if (!fresh) PackageInput(archive.inputStream(), null, archive.size + 1L) else bytes.inputStream()
        }
        val entry = index(sha(archive)).entries.single()
        store.discard(store.stage(entry))
        assertEquals(listOf(false, true), calls)
        calls.clear()
        bytes = "<html>not a plugin</html>".toByteArray()
        val error = assertThrows(PackageReadFailure::class.java) { store.stage(entry) }
        assertEquals(listOf(false, true), calls)
        assertEquals("package-kind", error.code)
        assertEquals("demo", error.pluginId)
        assertEquals("1.2.0", error.pluginVersion)
        assertTrue(tmp.root.resolve("staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun cancelledBodyCannotRetryOrCommitAnIndex() {
        val archive = zip(base)
        val transfer = PackageTransfer()
        val entry = index(sha(archive)).entries.single()
        val store = PluginPackages(tmp.root) { _, fresh ->
            assertFalse(fresh)
            object : java.io.ByteArrayInputStream(archive) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    val n = super.read(bytes, offset, length)
                    if (n < 0) transfer.cancel()
                    return n
                }
            }
        }
        assertThrows(java.util.concurrent.CancellationException::class.java) { store.stage(entry, transfer) }
        assertTrue(store.indexes().isEmpty())
        assertTrue(tmp.root.resolve("staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun directUrlRetriesIncompleteBodiesAndKeepsOriginalOrigin() {
        val calls = mutableListOf<Boolean>()
        val store = PluginPackages(tmp.root) { url, fresh ->
            assertEquals(location, url)
            calls += fresh
            if (fresh) zip(base).inputStream() else ByteArray(0).inputStream()
        }
        val staged = (store.inspectUrl(location) as PluginImport.Bundle).staged
        assertEquals(listOf(false, true), calls)
        assertEquals(location, staged.origin)
        assertNull(staged.indexUrl)
        store.discard(staged)
    }

    @Test fun invalidIndexArchiveAndIdentityAreDistinctFromTransportFailures() {
        val archive = zip(base)
        val store = PluginPackages(tmp.root) { _, _ -> archive.inputStream() }
        assertEquals("package-index", assertThrows(PackageReadFailure::class.java) {
            store.inspect("""{"plugins":[null]}""".byteInputStream(), "index.json")
        }.code)
        assertEquals("package-archive", assertThrows(PackageReadFailure::class.java) {
            store.inspect(archive.copyOf(archive.size - 12).inputStream(), "demo.codaplugin")
        }.code)
        assertEquals("package-identity", assertThrows(PackageReadFailure::class.java) {
            store.stage(index(sha(archive), version = "5").entries.single())
        }.code)
        assertTrue(tmp.root.resolve("staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun checkedContentPromotionAndRollbackRetainOnlyCommittedDigest() {
        val original = stage(base)
        val folder = packages.promote(original, null)
        val changed = stage(base + ("asset.png" to byteArrayOf(3)))
        assertNotEquals(original.digest, changed.digest)
        val replacement = packages.promote(changed, null)
        assertTrue(replacement.exists() && folder.exists())
        packages.prune("demo", setOf(original.digest))
        assertFalse(replacement.exists())
        assertEquals(original.manifest, PluginPackages(tmp.root).verify("demo", original.digest, null))
        File(folder, "index.js").appendText("modified")
        assertThrows(Exception::class.java) { packages.verify("demo", original.digest, null) }
        val pending = stage(base)
        File(pending.directory, "index.js").appendText("tamper")
        assertThrows(Exception::class.java) { packages.promote(pending, null) }
        packages.prune("demo", emptySet())
        assertFalse(folder.exists())
    }

    @Test fun recoveryRemovesUncommittedFilesWithoutFollowingLinks() {
        val installed = packages.promote(stage(base), null)
        val abandoned = stage(base).directory
        val outside = tmp.newFolder("unrelated")
        val secret = File(outside, "keep").apply { writeText("retained") }
        java.nio.file.Files.createSymbolicLink(File(abandoned, "link").toPath(), outside.toPath())
        packages.recover(setOf("demo"))
        assertTrue(installed.exists())
        assertFalse(abandoned.exists())
        assertTrue(secret.isFile)
        packages.recover(emptySet())
        assertFalse(installed.exists())
    }

    @Test fun rejectsUnsafeOrConflictingEntriesAndTruncation() {
        listOf("../bad", "/bad", "a/../bad", "a\\bad", "./index.js", "index.js/sub", "INDEX.JS", "a//b", "C:/file")
            .forEach { assertThrows(it, Exception::class.java) { stage(base + (it to byteArrayOf(7))) } }
        val archive = zip(base)
        assertThrows(Exception::class.java) { packages.inspect(archive.copyOf(archive.size - 12).inputStream(), "a.zip") }
        assertThrows(Exception::class.java) { stage(base - "index.js") }
        assertThrows(Exception::class.java) { stage(base + ("coda.sig.json" to "{}".toByteArray())) }
        assertTrue(File(tmp.root, "staging").listFiles().orEmpty().isEmpty())
        val wrapped = stage(base.mapKeys { "folder/${it.key}" } + ("folder/.hidden" to byteArrayOf(7)))
        assertEquals(stage(base).digest, wrapped.digest)
        assertFalse(File(wrapped.directory, ".hidden").exists())
    }

    @Test fun rejectsUnixLinksHeaderConflictsAndWrongCrc() {
        val original = zip(base)
        val view = java.nio.ByteBuffer.wrap(original).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val central = view.getInt(original.size - 6)
        assertEquals(0x02014b50, view.getInt(central))
        for (offset in listOf(central + 41, central + 16, 30, central + 8)) {
            val bytes = original.copyOf()
            bytes[offset] = if (offset == central + 41) 0xa0.toByte() else (bytes[offset].toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { packages.inspect(bytes.inputStream(), "file") }
        }
    }

    @Test fun boundsActualExpandedDataAndDownloadedBytes() {
        val compressed = ByteArrayOutputStream()
        ZipOutputStream(compressed).use { zip ->
            zip.putNextEntry(ZipEntry("huge"))
            val block = ByteArray(1024 * 64)
            repeat(1025) { zip.write(block) }
        }
        assertThrows(Exception::class.java) { packages.inspect(compressed.toByteArray().inputStream(), "x") }
        assertThrows(Exception::class.java) { ByteArray(41).inputStream().copyPluginData(null, 40) }
        assertThrows(Exception::class.java) { pluginDocument("[".repeat(4096) + "]".repeat(4096)) }
    }

    @Test fun ed25519BindsUtf8HexDigestAndEnforcesTrustOnFirstUse() {
        val initial = stage(base)
        val generator = KeyPairGenerator.getInstance("Ed25519")
        fun signed(key: KeyPair): Map<String, ByteArray> {
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(key.private)
            signer.update(initial.digest.toByteArray())
            val encoder = Base64.getEncoder()
            val metadata = JSONObject().put("publicKey", encoder.encodeToString(key.public.encoded.takeLast(32).toByteArray()))
                .put("signature", encoder.encodeToString(signer.sign()))
            return base + ("coda.sig.json" to metadata.toString().toByteArray())
        }
        val files = signed(generator.generateKeyPair())
        val first = stage(files)
        assertEquals(initial.digest, first.digest)
        val pinned = requireNotNull(first.signedBy)
        packages.promote(first, null)
        assertEquals(first.manifest, packages.verify("demo", first.digest, pinned))
        assertThrows(Exception::class.java) { packages.promote(stage(signed(generator.generateKeyPair())), pinned) }
        assertThrows(Exception::class.java) { packages.promote(initial, pinned) }
        assertThrows(Exception::class.java) { stage(files + ("index.js" to "evil".toByteArray())) }
    }

    @Test fun originalPluginSdkAndFiveUnmodifiedReleasePackages() {
        val path = System.getenv("CODA_PLUGIN_FIXTURES")
        assumeTrue(!path.isNullOrBlank())
        val fixtures = File(requireNotNull(path))
        val sample = File(fixtures, "Coda/PluginSDK/sample")
        val sampleFiles = sample.walkTopDown().filter(File::isFile).associate {
            it.relativeTo(sample).invariantSeparatorsPath to it.readBytes()
        }
        assertEquals("f133069b860fffe4a275d2f9f1530dadc0203b317e632fb6a9ee1c3496e6905a", stage(sampleFiles).digest)
        val expected = mapOf(
            "bodian" to "cebc7423cfbd1274d53ee79add8bef47106690d17280e1f1faebc18505d6b6ec",
            "kugou" to "4bf54fb47cf5b2c764a834a0b829e62202be90b1434d8f625b6849e9fe467cd2",
            "netease" to "864ea8786056de8c67ec91a20b7ad5299ec7fd3554000db8ebdbc80a92fbc134",
            "qishui" to "4649201cbf15e9acc7a4b94f610f787a92291bdd9fe6b6fb988651de0ad21953",
            "qq" to "e3727ac5801b446d05e3de1656ed7287156e16acc08c8ba4492a02f56dd4cacb",
        )
        val address = "https://cdn.jsdelivr.net/gh/GJY1026/coda-plugins@main/index.json"
        val indexBytes = File(fixtures, "index.json").readBytes()
        assertEquals("ee3143edc1d932eb63376564a7a2e0a15ffb1ee35c0694d2c5184da1780796f7", sha(indexBytes))
        val store = PluginPackages(tmp.root) { url, _ ->
            if (url == address) indexBytes.inputStream()
            else File(fixtures, "packages/plugins/" + url.substringAfterLast('/')).inputStream()
        }
        val index = (store.inspectUrl(address) as PluginImport.Subscription).index
        assertEquals(expected.keys, index.entries.map { it.id }.toSet())
        index.entries.forEach { entry ->
            val staged = store.stage(entry)
            assertEquals(expected[entry.id], staged.digest)
            assertEquals("1.0.1", staged.manifest.version)
            assertEquals(entry.id, staged.manifest.sources.single().id)
            assertNull(staged.signedBy)
            store.promote(staged, null)
            assertEquals(staged.manifest, store.verify(entry.id, staged.digest, null))
        }
    }
}
