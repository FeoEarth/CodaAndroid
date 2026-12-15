// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ICloudModuleFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val pins = File(System.getProperty("coda.projectDir"), "app/src/main/assets/icloud")
    private val data = File(pins, "manifest.json").readBytes()
    private val signature = File(pins, "manifest.sig").readBytes()
    private val key = File(pins, "signing.pem").readBytes()
    private fun asset(abi: String = "arm64-v8a", api: Int = 28) =
        ICloudRelease.authenticate(data, signature, key, abi, api)

    @Test fun authenticatedReleaseOnly() {
        assertTrue(asset().compressedSize <= 3_000_000)
        for (abi in listOf("x86", "x86_64", "armeabi-v7a", "arm64-v8a")) assertEquals(abi, asset(abi).abi)
        for (api in 26..27) assertThrows(IOException::class.java) { asset(api = api) }
        assertThrows(IOException::class.java) { asset("../arm64-v8a") }
        for (part in listOf(data, signature, key)) {
            val original = part[part.size / 2]
            part[part.size / 2] = (original.toInt() xor 1).toByte()
            assertThrows(IOException::class.java) { asset() }
            part[part.size / 2] = original
        }
    }

    @Test fun partialAndRollbackProtection() {
        val dir = temp.newFolder()
        val store = ICloudModuleFiles(dir, asset())
        store.prepareDownload()
        store.partial.writeBytes(ByteArray(asset().compressedSize.toInt()))
        assertThrows(ModuleIntegrityFailure::class.java) { store.install(false) }
        assertFalse(store.partial.exists())
        val other = temp.newFile()
        Files.createSymbolicLink(store.partial.toPath(), other.toPath())
        assertThrows(ModuleIntegrityFailure::class.java) { store.prepareDownload() }
        store.partial.delete()
        File(dir, "minimum-version").writeText("1.10.0")
        assertThrows(ModuleIntegrityFailure::class.java) { store.prepareDownload() }
        assertThrows(ModuleIntegrityFailure::class.java) { store.forLoad() }
    }

    @Test fun publishedFilesInstallRecoverAndDeferMappedChanges() {
        val release = System.getenv("CODA_ICLOUD_RELEASE_DIR") ?: return
        for (abi in listOf("x86", "x86_64", "armeabi-v7a", "arm64-v8a")) {
            val dir = temp.newFolder()
            val asset = asset(abi)
            val packed = File(release, asset.file)
            val store = ICloudModuleFiles(dir, asset)
            store.prepareDownload()
            packed.copyTo(store.partial)
            store.install(false)
            val installed = store.forLoad()
            assertFalse(installed.canWrite())
            assertEquals(asset.size, store.status(false).occupied)
            val previous = Files.getAttribute(installed.toPath(), "unix:ino")
            packed.copyTo(store.partial)
            store.partial.appendBytes(byteArrayOf(0))
            assertThrows(ModuleIntegrityFailure::class.java) { store.install(true) }
            assertTrue(store.status(true).installed)
            packed.copyTo(store.partial)
            store.install(true)
            assertEquals(ModuleChange.Replace, store.status(true).change)
            assertEquals(previous, Files.getAttribute(installed.toPath(), "unix:ino"))
            assertNotEquals(previous, Files.getAttribute(store.forLoad().toPath(), "unix:ino"))
            assertTrue(installed.setWritable(true))
            assertThrows(ModuleIntegrityFailure::class.java) { store.forLoad() }
            val bytes = installed.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            installed.writeBytes(bytes)
            installed.setReadOnly()
            assertThrows(ModuleIntegrityFailure::class.java) { store.forLoad() }
            packed.copyTo(store.partial)
            store.install(false)
            store.remove(true)
            assertTrue(installed.exists())
            assertEquals(ModuleChange.Remove, store.status(true).change)
            assertEquals(0L, store.status(false).occupied)
            assertFalse(installed.exists())
            assertTrue(File(dir, "minimum-version").exists())
        }
    }
}
