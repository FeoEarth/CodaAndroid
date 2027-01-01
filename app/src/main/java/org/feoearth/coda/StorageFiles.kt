// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Keep atomic rename and no-follow checks on Android 6/7. File.exists() misses dangling links. */
internal object StorageFiles {
    // Local JVM tests use the host JDK with the mock Android SDK reporting zero.
    @androidx.annotation.ChecksSdkIntAtLeast(api = 26)
    fun platformNio(): Boolean = Build.VERSION.SDK_INT >= 26 || Build.VERSION.SDK_INT == 0

    fun move(source: File, target: File, allowNonAtomic: Boolean = false) {
        if (!platformNio()) {
            try {
                Os.rename(source.path, target.path)
            } catch (error: ErrnoException) {
                throw IOException(error)
            }
            return
        }
        try {
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (error: AtomicMoveNotSupportedException) {
            if (!allowNonAtomic) throw error
            Files.move(source.toPath(), target.toPath(), REPLACE_EXISTING)
        }
    }

    private fun mode(file: File): Int? = try {
        Os.lstat(file.path).st_mode
    } catch (error: ErrnoException) {
        if (error.errno == OsConstants.ENOENT) null else throw IOException(error)
    }

    fun symbolicLink(file: File): Boolean = if (!platformNio()) {
        mode(file)?.let { OsConstants.S_ISLNK(it) } ?: false
    } else Files.isSymbolicLink(file.toPath())

    fun regularFile(file: File): Boolean = if (!platformNio()) {
        mode(file)?.let { OsConstants.S_ISREG(it) } ?: false
    } else Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    fun deleteIfExists(file: File) {
        if (!platformNio()) {
            try {
                Os.remove(file.path)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.ENOENT) throw IOException(error)
            }
        } else Files.deleteIfExists(file.toPath())
    }
}
