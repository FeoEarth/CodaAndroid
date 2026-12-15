// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.flow.MutableStateFlow

internal enum class MixState(val label: String) {
    Waiting("等待音频数据"), Analyzing("正在分析"), Partial("缓存不完整"),
    Planned("混音计划已生成"), Preparing("正在准备待机播放器"),
    Armed("等待过渡"), Mixing("正在混音"), Complete("混音完成"), Fallback("已回退"),
    Paused("已暂停"), Protected("保护性跳过")
}

internal enum class MixReason(val label: String) {
    NoNext("没有可过渡的下一首"), SameTrack("相同歌曲"), Short("短音频"), Preview("试听资源"),
    Output("多声道或特殊格式"), Manual("变速、切源或电台播放"), Data("音频数据不足"),
    Offline("在线分析已关闭"), Partial("缓存不完整"), Identity("资源身份不匹配"),
    Decoder("解码失败"), Confidence("分析置信度不足"), Grid("没有合适的对拍窗口"),
    Duration("时长与分析不符"), Late("已错过计划切入点"), Buffer("待机缓冲不足"),
    Interrupted("播放中断"), Power("设备资源受限"), Format("格式不兼容"), Error("播放器异常")
}

internal data class MixStatus(val percent: Int, val incomingTitle: String?)

internal object MixMonitor {
    val progress = MutableStateFlow<MixStatus?>(null)
    val debug = MutableStateFlow("等待播放")
    val summary = MutableStateFlow("")
    @Volatile var enabled = false
}

/** Main-looper counters. Replanning and cache wakeups must not multiply opportunities. */
internal class MixDiagnostics {
    private var pair: Pair<String?, String?>? = null
    private var eligible = 0
    private var plans = 0
    private var triggered = 0
    private var completed = 0
    private var analyses = 0
    private var succeeded = 0
    private var hits = 0
    private var planned = false
    private var started = false
    private var prepareMs = 0L
    private val details = ArrayDeque<String>()
    private var last = ""
    private var lastFallback = ""
    private var reason: MixReason? = null
    var state = MixState.Waiting
        private set

    fun show(next: MixState, detail: String = "") {
        state = next
        MixMonitor.debug.value = listOf(next.label, detail).filter { it.isNotBlank() }.joinToString(" · ")
    }

    fun opportunity(current: String?, next: String?) {
        if (pair == current to next) return
        pair = current to next
        planned = false
        started = false
        reason = null
        details.clear()
        lastFallback = ""
        eligible++
        record("automix.eligible", eligible)
    }

    fun result(result: MixRead) {
        if (!result.attempted) return
        analyses++
        if (result.hit) hits++
        val analysis = result.analysis
        if (analysis != null) succeeded++
        val label = analysis?.describe() ?: result.reason?.label.orEmpty()
        if (details.size == 2) details.removeFirst()
        details.addLast("$label · ${result.costMs} ms" + if (result.hit) " · 命中" else "")
        record("automix.analysis", analyses, result.costMs)
        record("automix.success", succeeded)
        record("automix.cacheHit", hits)
    }

    fun plan() {
        if (!planned) record("automix.plan", ++plans)
        planned = true
    }

    fun prepared(ms: Long) {
        prepareMs = ms
        record("automix.prepare", 1, ms)
    }

    fun start() {
        if (!started) record("automix.trigger", ++triggered)
        started = true
    }

    fun finish(description: String) {
        last = "混音完成 · $description"
        show(MixState.Complete, description)
        record("automix.complete", ++completed)
        pair = null
    }

    fun fallback(why: MixReason, to: String = "无缝播放") {
        val step = "${why.label} → $to"
        lastFallback = when {
            reason == null -> "已回退 · $step"
            reason == why -> lastFallback
            else -> "已回退 · ${reason?.label} · $step"
        }
        last = ""
        show(MixState.Fallback, "${why.label} → $to")
        if (reason != why) record("automix.fallback.${why.name}", 1) else publish()
        reason = why
    }

    private fun record(event: String, count: Int, ms: Long? = null) {
        CodaLogger.event(LogModule.PLAYBACK, event, value = count.toLong(), elapsedMs = ms,
            trace = PlaybackTimeline.traceFor(pair?.first))
        publish()
    }

    private fun publish() {
        MixMonitor.summary.value = listOf(
            "分析成功 $succeeded/$analyses · 结果命中 $hits/$analyses",
            "计划 $plans/$eligible · 触发 $triggered/$eligible · 完成 $completed/$triggered",
            "最近准备 $prepareMs ms", details.joinToString("\n"), lastFallback, last
        ).filter { it.isNotEmpty() }.joinToString("\n")
    }
}

internal fun MixAnalysis.describe() = "%.1f BPM · %.0f%% · %s".format(java.util.Locale.ROOT,
    bpm, confidence * 100, if (excerpt) "局部分析" else "完整分析") +
    " · ${segments} 段 · ${beats.size} 拍 · 空段 $zeroSegments" +
    " · 非零特征 ${statistics.nonzero}/${statistics.total}"
