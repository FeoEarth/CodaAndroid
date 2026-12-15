package org.feoearth.coda

internal enum class GlassMode(val title: String) {
    Auto("自动"), On("开启"), Off("关闭"),
}

internal enum class GlassTier(val title: String) {
    Translucent("半透明材质"), Haze("Haze 兼容玻璃"), Blur("Backdrop 基础模糊"),
    Reduced("Backdrop 节能玻璃"), Full("Backdrop 完整玻璃");

    val usesBackdrop get() = this >= Blur
    val usesLens get() = this >= Reduced

    fun atMost(cap: GlassTier) = minOf(this, cap)
}

internal fun glassPlatformTier(api: Int, hardware: Boolean, blur: Boolean, shader: Boolean): GlassTier = when {
    !hardware -> GlassTier.Translucent
    api < 31 || !blur -> GlassTier.Haze
    api < 33 || !shader -> GlassTier.Blur
    else -> GlassTier.Full
}

/** A late frame's dominant measured cause; only render-pipeline pressure can lower glass quality. */
internal enum class GlassFrameCause { OnTime, RenderPressure, CpuBlocking, Other }

internal fun classifyGlassFrame(duration: Long, budget: Long, renderWork: Long, cpuBlocking: Long): GlassFrameCause {
    if (budget <= 0L || duration <= 0L || duration <= budget * 1.10) return GlassFrameCause.OnTime
    return when {
        renderWork >= budget * .72 -> GlassFrameCause.RenderPressure
        cpuBlocking >= budget * .55 -> GlassFrameCause.CpuBlocking
        else -> GlassFrameCause.Other
    }
}

/** Apply the same sustained-pressure policy to activity and overlay rendering. */
internal class GlassPerformance(initial: GlassTier) {
    var preferred = initial
        private set
    var stable = initial
        private set
    private var since = 0L
    private var last = 0L
    private var frames = 0
    private var late = 0
    private var pressureLate = 0
    private var headroom = 0
    private var poorWindows = 0
    private var goodWindows = 0
    private var cooldownUntil = 0L

    fun restart(tier: GlassTier) {
        preferred = tier
        stable = tier
        cooldownUntil = 0L
        interrupt()
    }

    fun interrupt() {
        clearWindow()
        last = 0L
        poorWindows = 0
        goodWindows = 0
    }

    fun frame(
        time: Long,
        duration: Long,
        budget: Long,
        renderWork: Long,
        cpuBlocking: Long,
        cap: GlassTier,
        mode: GlassMode,
        firstDraw: Boolean = false,
    ) {
        if (mode == GlassMode.Off || budget <= 0 || duration <= 0 || preferred > cap) return
        // Window creation includes one-off allocation and shader setup. Inline menus
        // have no first-draw flag, so their frames still enter the normal windows below.
        if (firstDraw) return
        val cause = classifyGlassFrame(duration, budget, renderWork, cpuBlocking)
        val lateFrame = cause != GlassFrameCause.OnTime
        val renderPressured = cause == GlassFrameCause.RenderPressure

        if (last != 0L && (time - last > 500L || frames > 0 && time - since > 5_000L)) interrupt()
        last = time
        if (frames == 0) since = time
        frames++
        if (lateFrame) {
            late++
            if (renderPressured) pressureLate++
        }
        if (duration <= budget * .78) headroom++
        if (time - since < 2_000L || frames < 60) return

        val poor = if (mode == GlassMode.On) late * 100 >= frames * 60 && pressureLate * 100 >= frames * 48
            else late * 100 >= frames * 27 && pressureLate * 100 >= frames * 16
        val good = late * 100 <= frames * 5 && headroom * 100 >= frames * 82
        clearWindow()

        // Never bank poor windows during the shared cooldown. Good windows remain observable so
        // recovery can proceed once its cooldown expires, without repeatedly lowering on old data.
        if (time < cooldownUntil) {
            poorWindows = 0
            goodWindows = if (good) goodWindows + 1 else 0
            if (mode == GlassMode.Auto && goodWindows >= 2) stable = preferred
            return
        }
        poorWindows = if (poor) poorWindows + 1 else 0
        goodWindows = if (good) goodWindows + 1 else 0

        if (mode == GlassMode.Auto && goodWindows >= 2) stable = preferred
        when {
            poorWindows >= 3 && preferred > GlassTier.Translucent -> lowerOneTier(time)
            goodWindows >= 5 && preferred < cap -> raiseOneTier(time)
        }
    }

    private fun lowerOneTier(time: Long) {
        if (time < cooldownUntil || preferred <= GlassTier.Translucent) return
        preferred = GlassTier.entries[preferred.ordinal - 1]
        cooldownUntil = time + 25_000L
        interrupt()
    }

    private fun raiseOneTier(time: Long) {
        if (time < cooldownUntil) return
        preferred = GlassTier.entries[preferred.ordinal + 1]
        cooldownUntil = time + 70_000L
        interrupt()
    }

    private fun clearWindow() {
        frames = 0
        late = 0
        pressureLate = 0
        headroom = 0
    }
}
