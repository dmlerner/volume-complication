package com.wristvolume

import com.wristvolume.TileGeometry as G
import org.junit.Assert.*
import org.junit.Test

class TileGeometryTest {
    private val radius = G.REF_DP / 2
    private val inner = radius - G.ARC

    @Test fun mediaButtonsAreBig() {
        // 6zy0: they were 30 / 36 / 30 dp; Wear's minimum touch target is 48 dp.
        assertTrue(G.MEDIA >= 48f)
        assertTrue(G.PLAY > G.MEDIA)
        assertTrue(G.mediaRow.all { it.r * 2 >= 48f })
    }

    @Test fun numberAndMediaRowsStayInsideTheRing() {
        (G.numberRow + G.mediaRow).forEach { assertTrue("${it.name} touches the ring", it.dist + it.r <= inner - 1f) }
    }

    @Test fun bottomRowSitsInTheRingGapOnScreen() {
        G.bottomRow.forEach {
            assertTrue("${it.name} off screen", it.dist + it.r <= radius - 2f)
            assertTrue("${it.name} hits the ring end", it.outerDegFromDown <= G.RING_END_DEG - 1f)
        }
    }

    @Test fun buttonsDoNotOverlap() {
        val all = G.buttons()
        for (i in all.indices) for (j in i + 1 until all.size) {
            val a = all[i]; val b = all[j]
            assertTrue("${a.name} overlaps ${b.name}", Math.hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble()) >= a.r + b.r + 4f)
        }
    }

    @Test fun rowsStackTopToBottom() {
        assertTrue(G.HINT_TOP + G.HINT_H <= G.MEDIA_TOP)
        assertTrue(G.MEDIA_TOP + G.PLAY + 8f <= G.BOTTOM_TOP)
    }

    @Test fun scalesWithTheScreen() {
        assertEquals(1f, G.scale(240), 0f)
        assertEquals(213 / 240f, G.scale(213), 1e-6f)
        assertEquals(1f, G.scale(0), 0f)
    }
}
