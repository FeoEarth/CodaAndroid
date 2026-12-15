// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Opt in with -e codaPlayerBenchmark true on a dedicated test install with onboarding
 * complete and a paused track in the mini player. Uses the app's real activity, window,
 * renderer and configured glass tier. Never seeds an account, queue or preferences.
 */
class PlayerFrameBenchmark {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private data class Frame(val total: Long, val layout: Long, val gpu: Long, val budget: Long, val lostReports: Int)

    @Test fun playerWindowFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codaPlayerBenchmark") == "true")
        val app = instrumentation.targetContext
        val intent = requireNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        val activity = instrumentation.startActivitySync(intent) as MainActivity
        val thread = HandlerThread("player-metrics").apply { start() }
        val handler = Handler(thread.looper)
        val window = activity.window
        val decor = window.decorView
        fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
        fun control(label: String): SemanticsNode? = decor.root()?.semanticsOwner?.rootSemanticsNode?.action(label)
        fun await(label: String) {
            val until = SystemClock.uptimeMillis() + 8_000L
            while (SystemClock.uptimeMillis() < until) {
                var found = false
                main { found = control(label) != null }
                if (found) return
                SystemClock.sleep(80)
            }
            error("Missing player control $label")
        }
        fun click(label: String) = main {
            check(control(label)?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
        }
        fun measure(name: String, action: () -> Unit) {
            val frames = CopyOnWriteArrayList<Frame>()
            val budget = (1e9 / decor.display.refreshRate).toLong()
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
                val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                val gpu = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.GPU_DURATION) else -1L
                val deadline = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else -1L
                if (total > 0) frames.add(Frame(total, metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                    gpu, deadline.takeIf { it > 0 } ?: budget, lost))
            }
            main { window.addOnFrameMetricsAvailableListener(listener, handler) }
            try {
                action()
                SystemClock.sleep(900)
            } finally {
                main { window.removeOnFrameMetricsAvailableListener(listener) }
            }
            assertTrue("Missing frame metrics for $name", frames.isNotEmpty())
            val data = frames.toList()
            fun percentile(values: List<Long>, p: Int): Double? =
                values.sorted().takeIf { it.isNotEmpty() }?.let { it[it.size * p / 100] / 1e6 }
            val times = data.map { it.total }
            val gpu = data.map { it.gpu }.filter { it > 0 }
            val missed = data.count { it.total > it.budget }
            val report = "$name frames=${data.size} p50_ms=${percentile(times, 50)} p95_ms=${percentile(times, 95)} " +
                "gpu_p95_ms=${percentile(gpu, 95)} layout_frames=${data.count { it.layout > 0 }} " +
                "layout_p95_ms=${percentile(data.map { it.layout }, 95)} over_deadline_pct=${100.0 * missed / data.size} " +
                "lost_metric_reports=${data.sumOf { it.lostReports }}"
            instrumentation.sendStatus(2, Bundle().apply { putString("stream", "$report\n") })
        }
        val open = "打开正在播放"
        val close = "收起播放器"
        try {
            await(open)
            measure("first") { click(open) }
            await(close)
            measure("close") { click(close) }
            await(open)
            measure("reverse") {
                click(open)
                SystemClock.sleep(110)
                main { activity.onBackPressedDispatcher.onBackPressed() }
            }
            await(open)
            click(open)
            await(close)
            measure("drag-cancel") {
                var start = androidx.compose.ui.geometry.Offset.Zero
                main { start = requireNotNull(control(close)).boundsInWindow.center }
                val down = SystemClock.uptimeMillis()
                fun touch(action: Int, y: Float) = main {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, start.x, y, 0)
                    try { decor.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN, start.y)
                repeat(38) { i ->
                    SystemClock.sleep(12)
                    touch(MotionEvent.ACTION_MOVE, start.y + (19 - kotlin.math.abs(i - 19)) * decor.height / 28f)
                }
                touch(MotionEvent.ACTION_CANCEL, start.y)
            }
            await(close)
            click(close)
            await(open)
        } finally {
            thread.quitSafely()
            main { activity.finish() }
        }
    }

    private fun View.root(): RootForTest? = when (this) {
        is RootForTest -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).root() }
        else -> null
    }

    private fun SemanticsNode.action(label: String): SemanticsNode? =
        if (config.getOrNull(SemanticsActions.OnClick)?.label == label &&
            !config.contains(SemanticsProperties.Disabled)) this
        else children.firstNotNullOfOrNull { it.action(label) }
}
