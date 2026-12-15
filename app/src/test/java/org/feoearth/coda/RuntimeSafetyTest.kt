// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RuntimeSafetyTest : CodaSettingsComposeFixture() {
    private val app get() = RuntimeEnvironment.getApplication()
    private val store get() = ModeStore(app.noBackupFilesDir)

    private fun restart() {
        RuntimeSafety.finishStartup()
        RuntimeSafety.install(app)
    }

    @After fun reset() {
        store.write(ModeChoice(RuntimeMode.Normal, ModeReason.Default))
        restart()
        RuntimeSafety.finishStartup()
        CodaLogger.setMode(LogMode.OFF)
    }

    @Test @Config(sdk = [26, 35])
    fun modeIsLatchedWithoutOverwritingPreferencesAndLogsRemainExportable() {
        val preferences = app.getSharedPreferences("coda", Context.MODE_PRIVATE)
        preferences.edit().putBoolean(MIX_ENABLED, true)
            .putString("playback-source-mode", "third-party").commit()
        val original = preferences.all.toMap()
        val sourcePrefs = app.getSharedPreferences("audio-sources", Context.MODE_PRIVATE)
        val id = java.util.UUID.randomUUID().toString()
        val folder = java.io.File(app.filesDir, "audio-sources").apply { mkdirs() }
        val script = java.io.File(folder, "$id.js").apply { writeText("// local test fixture") }
        val entry = JSONObject().put("id", id).put("enabled", true).put("name", "test")
        sourcePrefs.edit().putString("items", org.json.JSONArray().put(entry).toString()).commit()
        val sources = sourcePrefs.all.toMap()
        CodaLogger.initializeStorage(app.getDir("test-reports", Context.MODE_PRIVATE), LogConfig())
        restart()
        assertEquals(RuntimeMode.Normal, RuntimeSafety.mode)
        for (mode in listOf(RuntimeMode.Graphics, RuntimeMode.Full, RuntimeMode.Normal)) {
            val old = RuntimeSafety.mode
            val choice = ModeChoice(mode, ModeReason.Diagnostics)
            assertTrue(RuntimeSafety.schedule(app, choice))
            assertEquals(old, RuntimeSafety.mode)
            assertEquals(choice, store.read())
            restart()
            assertEquals(mode, RuntimeSafety.mode)
            assertEquals(mode.extensions, RuntimeSafety.mode.extensions && preferences.getBoolean(MIX_ENABLED, false))
            val sourceMode = PlaybackPreferenceStore.sourceMode(preferences)
            assertEquals(if (mode.extensions) PlaybackSourceMode.ThirdParty else PlaybackSourceMode.Official, sourceMode)
            if (!mode.extensions) {
                assertTrue(runCatching { LxBinder(app).connect {} }.isFailure)
                val lx = LxSource.obtain(app)
                assertTrue(lx.sources.value.single().enabled)
                lx.warm()
                assertEquals("// local test fixture", script.readText())
                assertEquals(sources, sourcePrefs.all)
            }
            assertEquals(original, preferences.all)
            RuntimeSafety.logStartup()
            runBlocking {
                for (format in listOf(LogFormat.TXT, LogFormat.JSONL)) {
                    val out = ByteArrayOutputStream()
                    assertTrue(CodaLogger.export(format, out) > 0)
                    val text = out.toString("UTF-8")
                    val header = text.lineSequence().first()
                    assertTrue(header, header.contains(mode.name))
                    assertTrue(header.contains("Diagnostics"))
                    assertTrue(text.contains("mode.${mode.name.lowercase()}.diagnostics"))
                    if (format == LogFormat.JSONL) {
                        val fields = JSONObject(header)
                        assertEquals(mode.simpleGraphics, fields.getString("paused").contains("Backdrop"))
                        assertEquals(!mode.extensions, fields.getString("paused").contains("AutoMix"))
                    }
                }
            }
        }
    }

    @Test @Config(sdk = [26])
    fun lateFirstActivityIsProtectedEvenAfterAHealthyServiceStart() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        var forwarded = 0
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> forwarded++ }
            restart()
            shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)
            val afterService = Thread.getDefaultUncaughtExceptionHandler()
            RuntimeSafety.firstActivity(app)
            val handler = requireNotNull(Thread.getDefaultUncaughtExceptionHandler())
            assertNotSame(afterService, handler)
            handler.uncaughtException(Thread.currentThread(), IllegalStateException("startup"))
            assertEquals(1, forwarded)
            restart()
            assertEquals(1, RuntimeSafety.report()["startupFailures"])
            assertFalse(RuntimeSafety.pendingRecovery)
            RuntimeSafety.firstActivity(app)
            RuntimeSafety.firstFrame()
            shadowOf(Looper.getMainLooper()).idleFor(11, TimeUnit.SECONDS)
            restart()
            assertEquals(0, RuntimeSafety.report()["startupFailures"])
        } finally {
            RuntimeSafety.finishStartup()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    @Test fun graphicsSafeModeDoesNotCreateEffectsAndCanScheduleExit() {
        store.write(ModeChoice(RuntimeMode.Graphics, ModeReason.Recovery))
        restart()
        render(false, content = {
            ProvideGlassController {
                ProvideFluidBackgroundSettings {
                    assertTrue(LocalReducedMotion.current)
                    assertNull(LocalGlassController.current)
                    assertNull(LocalFluidBackgroundSettings.current)
                    assertNull(rememberPlayerRenderer(true) { true })
                    assertNull(rememberGlassScene().recording)
                    assertNull(rememberGlassScene().haze)
                    RuntimeModeSettings()
                }
            }
        }) {
            awaitLabel("图形安全模式")
            choose("下次启动", "正常模式")
            awaitLabel("打开系统应用信息")
            assertEquals(RuntimeMode.Normal, RuntimeSafety.next.mode)
            assertEquals(RuntimeMode.Graphics, RuntimeSafety.mode)
        }
    }

    @Test @Config(application = CodaApplication::class, sdk = [26])
    fun twoEarlyJavaCrashesShowNativeRecoveryBeforeStartingMainUiEvenWithRecordingOff() {
        CodaLogger.setMode(LogMode.OFF)
        RuntimeSafety.finishStartup()
        repeat(2) {
            val health = StartupHealth.open(app)
            health.crashed()
        }
        RuntimeSafety.install(app)
        assertTrue(RuntimeSafety.pendingRecovery)
        assertEquals(RuntimeMode.Full, RuntimeSafety.mode)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            fun View.buttons(): List<Button> = when (this) {
                is Button -> listOf(this)
                is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).buttons() }
                else -> emptyList()
            }
            val buttons = controller.get().window.decorView.buttons()
            assertEquals(3, buttons.size)
            assertTrue(buttons.any { it.text.contains("重试原模式") })
            assertEquals(ModeReason.Default, store.read().reason)
            assertTrue(buttons.single { it.text.contains("完整安全模式") }.performClick())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (RuntimeSafety.pendingRecovery && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                Thread.sleep(5)
            }
            assertFalse(RuntimeSafety.pendingRecovery)
            assertEquals(ModeChoice(RuntimeMode.Full, ModeReason.Recovery), store.read())
            assertEquals(RuntimeMode.Full, RuntimeSafety.mode)
            assertTrue(controller.get().window.decorView.buttons().isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(160, TimeUnit.MILLISECONDS)
        } finally {
            controller.pause().stop().destroy()
        }
        restart()
        assertEquals(RuntimeMode.Full, RuntimeSafety.mode)
        assertFalse(RuntimeSafety.pendingRecovery)
    }

    @Test fun fullModeCanEditSavedAppearanceAndMixWithoutCreatingTheEngines() {
        store.write(ModeChoice(RuntimeMode.Full, ModeReason.Recovery))
        restart()
        val prefs = Library(app).preferences
        prefs.edit().putBoolean(MIX_ENABLED, false).commit()
        GlassPreferences(app).select(GlassMode.Auto)
        FluidBackgroundSettings(app).selectMotionCover(false)
        render(false, content = {
            ProvideGlassController {
                ProvideFluidBackgroundSettings {
                    assertNull(LocalGlassController.current)
                    assertNull(LocalFluidBackgroundSettings.current)
                    assertNull(rememberPlayerRenderer(true) { true })
                    androidx.compose.foundation.layout.Column { PlayerAppearanceSettings() }
                }
            }
        }) {
            awaitLabel(PAUSED_SETTING)
            awaitLabel("动态封面").press()
            choose("Liquid Glass", "关闭")
            choose("播放器动态背景", "低功耗")
            awaitLabel("减少透明度").press()
            awaitLabel("桌面小组件")
            assertTrue(FluidBackgroundSettings(app).motionCover)
            assertEquals(GlassMode.Off, GlassPreferences(app).mode)
            assertTrue(GlassPreferences(app).reduceTransparency)
            assertEquals(FluidBackgroundMode.Low, FluidBackgroundSettings(app).mode)
        }
        render(false, content = {
            androidx.compose.foundation.layout.Column { AutoMixSettings(); PlaybackLoudnessSetting() }
        }) {
            awaitLabel(PAUSED_SETTING)
            nodes().first { "AutoMix" in it.labels && it.labels.any { title -> PAUSED_SETTING in title } }.press()
            awaitLabel("混音方式")
            assertTrue(prefs.getBoolean(MIX_ENABLED, false))
            assertFalse(RuntimeSafety.mode.extensions)
        }
        assertTrue(RuntimeSafety.schedule(app, ModeChoice(RuntimeMode.Normal, ModeReason.Diagnostics)))
        assertEquals(RuntimeMode.Full, RuntimeSafety.mode)
        restart()
        assertEquals(RuntimeMode.Normal, RuntimeSafety.mode)
        assertTrue(FluidBackgroundSettings(app).motionCover)
        assertTrue(Library(app).preferences.getBoolean(MIX_ENABLED, false))
    }

    @Test @Config(sdk = [26])
    fun delayedPostFrameFailureIsCountedAndRedrawCannotExtendSupervisionIndefinitely() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
            restart()
            RuntimeSafety.firstActivity(app)
            RuntimeSafety.firstFrame()
            shadowOf(Looper.getMainLooper()).idleFor(13, TimeUnit.SECONDS)
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException())
            restart()
            assertEquals(1, RuntimeSafety.report()["startupFailures"])
            RuntimeSafety.firstActivity(app)
            RuntimeSafety.firstFrame()
            shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
            RuntimeSafety.firstFrame()
            shadowOf(Looper.getMainLooper()).idleFor(9, TimeUnit.SECONDS)
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException())
            restart()
            assertEquals(0, RuntimeSafety.report()["startupFailures"])
        } finally {
            RuntimeSafety.finishStartup()
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
