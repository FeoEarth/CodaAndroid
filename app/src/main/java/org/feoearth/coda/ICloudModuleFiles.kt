// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

internal enum class ModuleChange { None, Replace, Remove }

internal data class ModuleStatus(
    val asset: ICloudAsset, val installed: Boolean, val occupied: Long,
    val partial: Long, val change: ModuleChange = ModuleChange.None,
)

/** Only APK-authenticated descriptors arrive here. All state, including the rollback floor,
 * lives outside of app backups. The floor survives removal of the optional binary. */
internal class ICloudModuleFiles(
    private val directory: File, val asset: ICloudAsset, private val version: String = ICloudRelease.VERSION,
) {
    private val binary = File(directory, "libcodaicloud.so")
    private val next = File(directory, "staged.so")
    private val remove = File(directory, "uninstall")
    private val floor = File(directory, "minimum-version")
    val partial = File(directory, asset.compressedSha256 + ".part")

    private fun initialize() {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Module storage unavailable")
        verifyModule(!Files.isSymbolicLink(directory.toPath()))
        if (floor.exists()) {
            verifyModule(regular(floor) && floor.length() in 1..24)
            verifyModule(revision(floor.readText()) <= revision(version))
        }
    }

    // The app only ships stable three-component releases. Never compare versions as strings.
    private fun revision(value: String): Long {
        val fields = value.split('.')
        verifyModule(fields.size == 3)
        return fields.fold(0L) { acc, part ->
            val number = part.toLongOrNull() ?: throw ModuleIntegrityFailure()
            verifyModule(number in 0..999999 && number.toString() == part)
            acc * 1_000_000 + number
        }
    }

    private fun regular(file: File) = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)

    private fun checkDigest(file: File, size: Long, expected: String) {
        verifyModule(regular(file) && file.length() == size)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        verifyModule(Hex.lower(digest.digest()) == expected)
    }

    private fun verifyLibrary(file: File) {
        checkDigest(file, asset.size, asset.sha256)
        verifyModule(!file.canWrite())
        ICloudElf.verify(file, asset.abi)
    }

    private fun replace(target: File, write: (FileOutputStream) -> Unit) {
        val tmp = File.createTempFile("install-", ".tmp", directory)
        try {
            FileOutputStream(tmp).use {
                // Set read-only while we still hold the original writer, including on Android 14+.
                if (!tmp.setReadOnly()) throw IOException("Cannot protect module")
                write(it)
                it.fd.sync()
            }
            if (target == binary || target == next) verifyLibrary(tmp)
            Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun rememberVersion() {
        if (!floor.exists() || floor.readText() != version) replace(floor) { it.write(version.toByteArray()) }
    }

    fun prepareDownload() {
        initialize()
        verifyModule(!Files.isSymbolicLink(partial.toPath()) && (!partial.exists() || regular(partial)))
        verifyModule(!remove.exists())
        cleanupFragments()
    }

    private fun cleanupFragments() {
        directory.listFiles()?.filter { it.name.endsWith(".tmp") || it.name.endsWith(".part") && it != partial }
            ?.forEach { it.delete() }
    }

    fun install(mapped: Boolean) {
        initialize()
        try {
            checkDigest(partial, asset.compressedSize, asset.compressedSha256)
            // Advance the floor before exposing a newer image, even if the process dies mid-swap.
            rememberVersion()
            replace(if (mapped) next else binary) { output ->
                GZIPInputStream(partial.inputStream().buffered()).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        verifyModule(total <= asset.size)
                        output.write(buffer, 0, count)
                    }
                    verifyModule(total == asset.size)
                }
            }
        } catch (invalid: ModuleIntegrityFailure) {
            partial.delete()
            throw invalid
        }
        partial.delete()
    }

    /** Called under the process loader lock. Never unlink or replace an already mapped file. */
    fun reconcile(mapped: Boolean): ModuleChange {
        initialize()
        if (remove.exists()) {
            if (mapped) return ModuleChange.Remove
            deletePayload()
        } else if (next.exists()) {
            if (mapped) return ModuleChange.Replace
            try {
                verifyLibrary(next)
                Files.move(next.toPath(), binary.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: ModuleIntegrityFailure) {
                // A different APK may have superseded a staged image.
                Files.deleteIfExists(next.toPath())
            }
        }
        return ModuleChange.None
    }

    fun status(mapped: Boolean): ModuleStatus {
        val change = reconcile(mapped)
        val installed = binary.exists() && try {
            verifyLibrary(binary)
            true
        } catch (_: IOException) { false }
        val occupied = directory.listFiles()?.filter { it != floor && regular(it) }?.sumOf { it.length() } ?: 0L
        return ModuleStatus(asset, installed, occupied, partial.length().coerceAtMost(asset.compressedSize), change)
    }

    fun forLoad(): File {
        reconcile(mapped = false)
        if (!binary.exists()) iCloudFailure("module_missing")
        verifyLibrary(binary)
        rememberVersion()
        return binary
    }

    fun remove(mapped: Boolean) {
        initialize()
        if (mapped) {
            replace(remove) { it.write(1) }
            Files.deleteIfExists(next.toPath())
            Files.deleteIfExists(partial.toPath())
        } else deletePayload()
    }

    private fun deletePayload() {
        cleanupFragments()
        for (entry in listOf(binary, next, partial, remove)) Files.deleteIfExists(entry.toPath())
    }
}
