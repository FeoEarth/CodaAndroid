// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowChoreographer
import java.util.concurrent.TimeUnit

/** A fresh activity and frame clock for each production Compose test, including dialogs and menus. */
abstract class CodaSettingsComposeFixture {
    private lateinit var observed: Recomposer
    protected val changeBatches get() = observed.changeCount
    protected fun render(wide: Boolean, content: @Composable () -> Unit, check: ComposeView.() -> Unit) {
        // Popup tracks its anchor on every frame. Drive vsync from the paused looper.
        val wasPaused = ShadowChoreographer.isPaused()
        ShadowChoreographer.setPaused(true)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        // Robolectric resets Choreographer between cases. Do not reuse a previous AndroidUiDispatcher.
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                delay(16)
                return onFrame(SystemClock.elapsedRealtimeNanos())
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate + clock)
        val recomposer = Recomposer(scope.coroutineContext).also { observed = it }
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        try {
            val host = controller.get()
            val view = ComposeView(host)
            view.setParentCompositionContext(recomposer)
            host.setContentView(view, ViewGroup.LayoutParams(if (wide) 900 else 320, 720))
            view.setContent {
                CodaTheme {
                    CompositionLocalProvider(LocalSettingsCardColor provides settingsCardColor(wide)) { content() }
                }
            }
            view.check()
        } finally {
            recomposer.cancel()
            scope.cancel()
            controller.pause().stop().destroy()
            ShadowChoreographer.setPaused(wasPaused)
        }
    }

    protected fun SemanticsNode.walk(): List<SemanticsNode> = listOf(this) + children.flatMap { it.walk() }

    protected fun ComposeView.nodes() = (getChildAt(0) as? RootForTest)?.semanticsOwner?.rootSemanticsNode?.walk().orEmpty()

    protected val SemanticsNode.labels get() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    protected fun ComposeView.awaitLabel(text: String, ready: () -> Boolean = { true }): SemanticsNode {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        do {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
            // Paused vsync skips traversal. A newly pushed LazyColumn composes its rows during measurement.
            (getChildAt(0) as? RootForTest)?.measureAndLayoutForTest()
            if (ready()) nodes().firstOrNull { node -> node.labels.any { it.contains(text) } }?.let { return it }
            Thread.sleep(5)
        } while (System.nanoTime() < end)
        error("Missing $text in ${width}x$height ${nodes().flatMap { it.labels }}")
    }

    protected fun ComposeView.scrollTo(index: Int) {
        val scroll = nodes().firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollToIndex)?.action }
        assertTrue(scroll(index))
        shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
    }

    protected fun SemanticsNode.press() {
        assertTrue(config[SemanticsActions.OnClick].action?.invoke() == true)
    }

    protected fun ComposeView.choose(setting: String, value: String) =
        withOverlay(setting) { nodes -> nodes().first { it.labels.contains(value) }.press() }

    protected fun ComposeView.withOverlay(setting: String, check: (() -> List<SemanticsNode>) -> Unit) {
        val partial = awaitLabel(setting)
        val line = nodes().firstOrNull { setting in it.labels } ?: partial
        val previous = ViewRootForTest.onViewCreatedCallback
        var popup: ViewRootForTest? = null
        fun settle() {
            repeat(12) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            }
        }
        try {
            ViewRootForTest.onViewCreatedCallback = { popup = it; previous?.invoke(it) }
            line.press()
            check {
                settle()
                // A newly pushed LazyColumn creates its rows during measurement even in a dialog.
                val root = checkNotNull(popup)
                root.measureAndLayoutForTest()
                root.semanticsOwner.rootSemanticsNode.walk()
            }
            settle()
        } finally {
            ViewRootForTest.onViewCreatedCallback = previous
        }
    }
}
