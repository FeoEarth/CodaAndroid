// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import androidx.compose.runtime.*
import kotlinx.coroutines.*

internal enum class ModulePrompt { Download, Remove }

/** Settings owns the user's intent. A background sync may report a missing module but cannot start a transfer. */
internal class ICloudModuleControl(
    private val app: Context, private val scope: CoroutineScope, private val onReady: () -> Unit,
) {
    var status by mutableStateOf<ModuleStatus?>(null)
        private set
    var prompt by mutableStateOf<ModulePrompt?>(null)
        private set
    var received by mutableLongStateOf(0L)
        private set
    var busy by mutableStateOf(false)
        private set
    var failure by mutableStateOf<Int?>(null)
        private set
    private var operation: Job? = null
    private var generation = 0L
    private var connecting = false

    fun refresh() {
        if (busy || prompt != null) return
        perform { inspect() }
    }

    fun begin() {
        if (busy || prompt != null) return
        connecting = true
        perform {
            val local = inspect()
            if (local.change == ModuleChange.Remove) iCloudFailure("module_restart")
            if (local.installed) enter() else prompt = ModulePrompt.Download
        }
    }

    fun request(action: ModulePrompt) {
        if (busy || status == null || prompt != null) return
        connecting = app.iCloudFolder() != null
        failure = null
        prompt = action
    }

    private suspend fun inspect(): ModuleStatus = withContext(Dispatchers.IO) {
        ICloudModule.status(app)
    }.also { status = it; received = it.partial }

    private suspend fun enter() {
        withContext(Dispatchers.IO) { ICloudModule.load(app) }
        prompt = null
        onReady()
    }

    fun confirm() {
        val action = prompt ?: return
        perform { ticket ->
            when (action) {
                ModulePrompt.Download -> {
                    status = withContext(Dispatchers.IO) {
                        ICloudModule.install(app) { count ->
                            scope.launch { if (generation == ticket && busy) received = count }
                        }
                    }
                    prompt = null
                    if (connecting && status?.change == ModuleChange.None) enter()
                }
                ModulePrompt.Remove -> {
                    status = withContext(Dispatchers.IO) { ICloudModule.remove(app) }
                    prompt = null
                }
            }
        }
    }

    fun cancel() {
        generation++
        operation?.cancel()
        operation = null
        busy = false
        prompt = null
        failure = null
    }

    private fun perform(block: suspend (Long) -> Unit) {
        if (busy || Build.VERSION.SDK_INT < ICloudRelease.MIN_API) return
        val ticket = ++generation
        busy = true
        failure = null
        operation = scope.launch {
            try {
                block(ticket)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (ticket != generation) return@launch
                val reason = when {
                    error is ModuleIntegrityFailure -> R.string.icloud_module_invalid
                    error is ICloudException && error.kind == "module_restart" -> R.string.icloud_module_restart
                    error is ICloudException && error.kind == "unsupported" -> R.string.icloud_module_unsupported
                    error is ICloudException -> R.string.icloud_module_load_error
                    prompt == ModulePrompt.Download -> R.string.icloud_module_download_error
                    else -> R.string.icloud_module_storage_error
                }
                failure = reason
                CodaLogger.event(LogModule.SYNC, if (error is ModuleIntegrityFailure)
                    "icloud.module.integrity" else "icloud.module.unavailable", LogLevel.WARN)
            } finally {
                if (ticket == generation) {
                    busy = false
                    operation = null
                }
            }
        }
    }
}
