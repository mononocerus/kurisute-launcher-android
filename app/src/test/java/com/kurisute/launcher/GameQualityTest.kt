package com.kurisute.launcher

import org.junit.Assert.assertTrue
import org.junit.Test

class GameQualityTest {
    private fun script(tier: Int, native: Boolean) =
        GameScriptBuilder.buildCombinedInjectSource(60, tier, native, false)

    @Test fun qualityModesAreExclusive() {
        for (tier in 0..2) {
            for (native in listOf(false, true)) {
                val js = script(tier, native)
                assertTrue(js.contains("if (${tier > 0 && !native} && !window.__kurisuteQuality)"))
                assertTrue(js.contains("var target = ${tier == 2} ? Math.min(origDpr * 1.5, 1620 / baseCssH)"))
            }
        }
    }
}
