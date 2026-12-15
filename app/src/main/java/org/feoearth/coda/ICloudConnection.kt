// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ICloudStage { Idle, Login, Verify, Folder }

internal class ICloudAttempt {
    @Volatile var cancelled = false
}

internal class ICloudConnection(
    context: Context, private val scope: CoroutineScope, private val onRestore: () -> Unit = {},
    private val onChoose: (String) -> Unit,
) {
    private val app = context.applicationContext
    val supported = Build.VERSION.SDK_INT >= ICloudRelease.MIN_API
    val module by lazy {
        ICloudModuleControl(app, scope) {
            refresh()
            if (connected) onRestore()
            else if (stage == ICloudStage.Idle && ICloudModule.ready) {
                attempt = ICloudAttempt()
                stage = ICloudStage.Login
            }
        }
    }
    var connected by mutableStateOf(app.iCloudFolder() != null)
        private set
    var stage by mutableStateOf(ICloudStage.Idle)
        private set
    var folder by mutableStateOf("/")
        private set
    var children by mutableStateOf<List<String>>(emptyList())
        private set
    var working by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var attempt: ICloudAttempt? = null
    private var operation: Job? = null

    fun refresh() {
        connected = app.iCloudFolder() != null
        if (stage == ICloudStage.Idle) error = null
    }

    fun start() {
        if (stage != ICloudStage.Idle || working) return
        refresh()
        when {
            !supported -> error = "当前 Android 版本不支持 iCloud 连接"
            connected -> error = "请先断开当前 iCloud 连接"
            else -> module.begin()
        }
    }

    fun login(user: String, password: String, china: Boolean) {
        if (stage != ICloudStage.Login || user.isBlank() || password.isEmpty()) return
        perform { token ->
            withContext(Dispatchers.IO) { ICloudSession.begin(app, token, user.trim(), password, china) }
            showFolder(token, "/")
        }
    }

    fun verify(code: String) {
        if (stage != ICloudStage.Verify || code.length != 6 || code.any { it !in '0'..'9' }) return
        perform { token ->
            withContext(Dispatchers.IO) { ICloudSession.verify(app, token, code) }
            showFolder(token, "/")
        }
    }

    fun browse(path: String) {
        if (stage != ICloudStage.Folder || !iCloudPath(path)) return
        perform { showFolder(it, path) }
    }

    private suspend fun showFolder(token: ICloudAttempt, path: String) {
        if (stage != ICloudStage.Folder) {
            // Never show paths from the previous account while a fresh root listing is loading.
            folder = "/"
            children = emptyList()
            stage = ICloudStage.Folder
        }
        val names = withContext(Dispatchers.IO) { ICloudSession.folders(app, token, path) }
        folder = path
        children = names
    }

    fun choose() {
        if (stage != ICloudStage.Folder || error != null) return
        val selected = folder
        perform { token ->
            withContext(Dispatchers.IO) { ICloudSession.choose(app, token, selected) }
            reset()
            onChoose(selected)
        }
    }

    private fun perform(action: suspend (ICloudAttempt) -> Unit) {
        val token = attempt ?: return
        if (working) return
        working = true
        error = null
        operation = scope.launch {
            try {
                action(token)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) { ICloudSession.abandon(app, token) }
                throw cancelled
            } catch (failure: ICloudException) {
                if (token !== attempt) return@launch
                when (failure.kind) {
                    "two_factor" -> stage = ICloudStage.Verify
                    "expired", "changed" -> stage = ICloudStage.Login
                    "auth" -> if (stage != ICloudStage.Verify) stage = ICloudStage.Login
                }
                // Invalid codes can be retried without resubmitting the password.
                error = if (failure.kind == "two_factor") null else failure.message
            } catch (_: Exception) {
                if (token === attempt) error = "暂时无法连接 iCloud，请稍后重试"
            } finally {
                if (token === attempt) {
                    working = false
                    operation = null
                }
            }
        }
    }

    private fun reset() {
        attempt = null
        operation = null
        stage = ICloudStage.Idle
        folder = "/"
        children = emptyList()
        working = false
        error = null
    }

    fun cancel() {
        val token = attempt ?: return
        token.cancelled = true
        operation?.cancel()
        reset()
        scope.launch(Dispatchers.IO) { ICloudSession.abandon(app, token) }
    }
}
