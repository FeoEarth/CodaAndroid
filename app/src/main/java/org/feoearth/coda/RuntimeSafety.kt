// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException

internal const val PAUSED_SETTING = "安全模式下已暂停"

internal enum class RuntimeMode(val title: String) {
    Normal("正常模式"), Graphics("图形安全模式"), Full("完整安全模式");

    val simpleGraphics get() = this != Normal
    val extensions get() = this != Full
    val paused: List<String> get() = buildList {
        if (simpleGraphics) addAll(listOf("Liquid Glass", "Backdrop", "Haze", "动态封面", "播放器动态背景", "复杂转场", "高级歌词特效"))
        if (!extensions) addAll(listOf("AutoMix", "响度均衡", "平台插件", "第三方音源脚本", "预加载", "启动时预连播放服务", "自动扫描", "后台下载", "账号定时刷新", "自动检查更新", "蓝牙歌词", "播放记录上报"))
    }
}

internal enum class ModeReason { Default, Diagnostics, Recovery, Retry, AwaitingChoice }
internal data class ModeChoice(val mode: RuntimeMode, val reason: ModeReason)

/** Independent of user preferences, account storage, backups and the diagnostics retention policy. */
internal class ModeStore(directory: File) {
    private val file = AtomicFile(File(directory, "runtime-mode"))
    fun read(): ModeChoice = try {
        val fields = file.readFully().decodeToString().split('/')
        ModeChoice(RuntimeMode.valueOf(fields[0]), ModeReason.valueOf(fields[1]))
    } catch (_: FileNotFoundException) {
        ModeChoice(RuntimeMode.Normal, ModeReason.Default)
    }

    fun write(choice: ModeChoice) {
        val out = file.startWrite()
        try {
            out.write("${choice.mode.name}/${choice.reason.name}".encodeToByteArray())
            file.finishWrite(out)
        } catch (error: Exception) {
            file.failWrite(out)
            throw error
        }
        check(read() == choice)
    }
}

/** Bind once, before any long-lived service or UI is created. Never hot-swap running players. */
internal object RuntimeSafety {
    @Volatile private var active = ModeChoice(RuntimeMode.Normal, ModeReason.Default)
    @Volatile var next = active
        private set
    val mode get() = active.mode
    val reason get() = active.reason
    val pendingRecovery get() = reason == ModeReason.AwaitingChoice
    private var health: StartupHealth? = null
    private var startupError: Exception? = null
    private var timer: Handler? = null
    private var uiStarted = false
    private var frameSeen = false
    private val complete = Runnable { finishStartup() }

    private fun startAttempt(app: Application): StartupHealth? = try {
        StartupHealth.open(app).also { it.installHandler() }
    } catch (error: Exception) {
        startupError = error
        null
    }

    fun install(app: Application) {
        startupError = null
        uiStarted = false
        frameSeen = false
        timer?.removeCallbacks(complete)
        timer = null
        health = startAttempt(app)
        next = try { ModeStore(app.noBackupFilesDir).read() } catch (error: Exception) {
            startupError = error
            ModeChoice(RuntimeMode.Full, ModeReason.AwaitingChoice)
        }
        active = if (health?.needsChoice == true) ModeChoice(RuntimeMode.Full, ModeReason.AwaitingChoice) else next
        if (!pendingRecovery) {
            health?.watchMode(mode)
            armTimeout()
        }
    }

    // Includes service-only launches. A launch that never produced a first frame must not
    // leave its crash handler armed for the lifetime of a playback service.
    private fun armTimeout() {
        timer = Handler(Looper.getMainLooper()).apply { postDelayed(complete, 30_000L) }
    }

    // A widget, browser or worker can have started this process long before the
    // first Activity. Cover that first UI launch too, without reloading the mode.
    fun firstActivity(app: Application) {
        if (uiStarted) return
        uiStarted = true
        if (timer == null) {
            health = startAttempt(app)
            health?.watchMode(mode)
            armTimeout()
        } else {
            timer?.apply { removeCallbacks(complete); postDelayed(complete, 30_000L) }
        }
    }

    fun firstFrame() {
        if (frameSeen || pendingRecovery) return
        frameSeen = true
        // Watch the first deferred graphics and plugin loads too. Leave the existing
        // 30 s upper bound in place even for a slow first frame or Activity recreation.
        timer?.postDelayed(complete, 20_000L)
    }

    fun finishStartup() {
        timer?.removeCallbacks(complete)
        timer = null
        health?.finish()
    }

    @Synchronized
    fun schedule(context: Context, choice: ModeChoice): Boolean = try {
        ModeStore(context.noBackupFilesDir).write(choice)
        next = choice
        CodaLogger.event(LogModule.APP, "mode.request.${choice.mode.name.lowercase()}.${choice.reason.name.lowercase()}")
        true
    } catch (error: Exception) {
        CodaLogger.event(LogModule.APP, "mode.write.failed", LogLevel.ERROR, error = error)
        false
    }

    @Synchronized
    fun resumeStartup(choice: ModeChoice): Boolean {
        if (!pendingRecovery) return false
        health?.begin(System.currentTimeMillis(), Process.myPid(), choosing = false)
        active = choice
        health?.watchMode(mode)
        armTimeout()
        logStartup()
        return true
    }

    fun report() = linkedMapOf(
        "runtimeMode" to mode.name,
        "modeReason" to reason.name,
        "nextMode" to next.mode.name,
        "paused" to mode.paused.joinToString(",").ifEmpty { "none" },
        "startupExit" to (health?.previous?.name ?: "Unknown"),
        "startupFailures" to (health?.failures ?: 0),
        "startupStateError" to (startupError != null),
    )

    fun logStartup() {
        val choice = active
        CodaLogger.event(LogModule.APP, "mode.${choice.mode.name.lowercase()}.${choice.reason.name.lowercase()}")
        if (choice.mode.simpleGraphics) CodaLogger.event(LogModule.APP, "paused.glass.backdrop.haze.artwork.transitions.lyrics")
        if (!choice.mode.extensions) CodaLogger.event(LogModule.APP, "paused.automix.scripts.prefetch.preconnect.scan.downloads.refresh")
        if (!choice.mode.extensions) CodaLogger.event(LogModule.APP, "paused.updates.bluetoothlyrics.reporting")
        health?.let {
            if (it.previous != StartupExit.Clean) CodaLogger.event(LogModule.APP,
                "startup.exit.${it.previous.name.lowercase()}", if (it.previous.failure) LogLevel.ERROR else LogLevel.INFO,
                value = it.failures.toLong())
        }
        startupError?.let { CodaLogger.event(LogModule.APP, "startup.state.failed", LogLevel.ERROR, error = it) }
    }
}
