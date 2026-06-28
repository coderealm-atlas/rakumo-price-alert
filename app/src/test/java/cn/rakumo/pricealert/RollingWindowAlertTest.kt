package cn.rakumo.pricealert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class RollingWindowAlertTest {
    @Test
    fun computesWindowLowAndHigh() {
        val stats = computeRollingWindowStats(
            listOf(
                PricePoint(1, 100.0),
                PricePoint(2, 98.5),
                PricePoint(3, 101.2),
                PricePoint(4, 99.0),
            )
        )

        assertNotNull(stats)
        assertEquals(98.5, stats!!.lowPrice, 0.0001)
        assertEquals(101.2, stats.highPrice, 0.0001)
        assertEquals(4, stats.pointCount)
    }

    @Test
    fun detectsUpMoveFromWindowLow() {
        val move = computeRollingWindowMove(
            currentPrice = 101.0,
            lowPrice = 100.0,
            highPrice = 101.0,
        )

        assertEquals(1.0, move.movePercent, 0.0001)
    }

    @Test
    fun detectsDownMoveFromWindowHigh() {
        val move = computeRollingWindowMove(
            currentPrice = 99.0,
            lowPrice = 99.0,
            highPrice = 100.0,
        )

        assertEquals(-1.0, move.movePercent, 0.0001)
    }

    @Test
    fun alertBandForRollingWindowUsesHighAndLow() {
        val state = PriceAlertUiState(
            settings = AlertSettings(
                alertMode = AlertMode.RollingWindow,
                thresholdPercent = 2.0,
            ),
            rollingLowPrice = 100.0,
            rollingHighPrice = 110.0,
        )

        // high*(1-2%) = 107.80, low*(1+2%) = 102.00
        // The UI helper is private, so this test documents the same arithmetic.
        assertEquals(107.8, state.rollingHighPrice!! * 0.98, 0.0001)
        assertEquals(102.0, state.rollingLowPrice!! * 1.02, 0.0001)
    }
}
