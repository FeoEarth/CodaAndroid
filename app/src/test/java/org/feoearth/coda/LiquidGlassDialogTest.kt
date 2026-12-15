package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidGlassDialogTest {
    private fun action(label: String, role: LiquidDialogActionRole) =
        LiquidDialogAction(label = label, role = role, onClick = {})

    @Test
    fun dialogKeepsOverlaySourceActiveAfterMenuCloses() {
        val visibility = CodaOverlayVisibility()
        assertFalse(visibility.isOpen)

        visibility.opened()
        visibility.opened()
        visibility.closed()
        assertTrue(visibility.isOpen)

        visibility.closed()
        assertFalse(visibility.isOpen)
        visibility.opened()
        assertTrue(visibility.isOpen)
    }

    @Test
    fun actionLayout_stacksOnlyWhenNeeded() {
        assertFalse(shouldStackDialogActions(listOf(action("好", LiquidDialogActionRole.Primary))))
        assertFalse(
            shouldStackDialogActions(
                listOf(
                    action("取消", LiquidDialogActionRole.Cancel),
                    action("移除下载", LiquidDialogActionRole.Destructive),
                )
            )
        )
        assertTrue(
            shouldStackDialogActions(
                listOf(
                    action("取消", LiquidDialogActionRole.Cancel),
                    action("永久删除全部离线缓存", LiquidDialogActionRole.Destructive),
                )
            )
        )
        assertTrue(
            shouldStackDialogActions(
                listOf(
                    action("取消", LiquidDialogActionRole.Cancel),
                    action("保存", LiquidDialogActionRole.Primary),
                    action("删除", LiquidDialogActionRole.Destructive),
                )
            )
        )
    }

    @Test
    fun actionOrder_placesCancelLeftHorizontallyAndBottomVertically() {
        val actions = listOf(
            action("删除", LiquidDialogActionRole.Destructive),
            action("取消", LiquidDialogActionRole.Cancel),
        )
        val horizontal = orderedDialogActions(actions, stacked = false)
        assertEquals(listOf("取消", "删除"), horizontal.map { it.label })

        val vertical = orderedDialogActions(actions, stacked = true)
        assertEquals(listOf("删除", "取消"), vertical.map { it.label })
    }

    @Test
    fun palette_distinguishesRolesAndHonorsReduceTransparency() {
        for (dark in listOf(false, true)) {
            val normal = liquidDialogColors(dark = dark, reduceTransparency = false)
            assertNotEquals(normal.primaryFill, normal.destructiveFill)
            assertNotEquals(normal.primaryFill, normal.cancelFill)
            assertNotEquals(normal.destructiveFill, normal.cancelFill)
            assertEquals(if (dark) 0.56f else 0.23f, normal.scrim.alpha, 0.005f)

            val reduced = liquidDialogColors(dark = dark, reduceTransparency = true)
            assertEquals(1f, reduced.fallbackSurface.alpha, 0.001f)
        }
    }

    @Test
    fun effectSpec_degradesCleanlyAcrossTiersAndReduceTransparency() {
        val fullLight = liquidDialogEffectSpec(GlassTier.Full, dark = false, reduceTransparency = false)
        assertTrue(fullLight.usesBackdrop)
        assertTrue(fullLight.usesLens)
        assertTrue(fullLight.lensDepthEffect)
        assertEquals(16f, fullLight.blurRadiusDp, 0.01f)
        assertEquals(0.20f, fullLight.brightness, 0.001f)
        assertEquals(1.50f, fullLight.saturation, 0.001f)
        assertEquals(48f, fullLight.lensAmountMaxDp, 0.01f)

        val fullDark = liquidDialogEffectSpec(GlassTier.Full, dark = true, reduceTransparency = false)
        assertEquals(8f, fullDark.blurRadiusDp, 0.01f)
        assertEquals(0f, fullDark.brightness, 0.001f)

        val reducedLight = liquidDialogEffectSpec(GlassTier.Reduced, dark = false, reduceTransparency = false)
        assertTrue(reducedLight.usesBackdrop)
        assertTrue(reducedLight.usesLens)
        assertFalse(reducedLight.lensDepthEffect)
        assertEquals(16f * 0.78f, reducedLight.blurRadiusDp, 0.01f)
        assertEquals(24f, reducedLight.lensAmountMaxDp, 0.01f)

        val blurOnly = liquidDialogEffectSpec(GlassTier.Blur, dark = false, reduceTransparency = false)
        assertTrue(blurOnly.usesBackdrop)
        assertFalse(blurOnly.usesLens)

        val haze = liquidDialogEffectSpec(GlassTier.Haze, dark = false, reduceTransparency = false)
        assertFalse(haze.usesBackdrop)
        assertFalse(haze.usesLens)

        val reduceTransparencyOverride = liquidDialogEffectSpec(GlassTier.Full, dark = false, reduceTransparency = true)
        assertFalse(reduceTransparencyOverride.usesBackdrop)
        assertFalse(reduceTransparencyOverride.usesLens)
        assertFalse(reduceTransparencyOverride.lensDepthEffect)
    }
}
