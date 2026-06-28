package cn.rakumo.pricealert

import org.junit.Assert.assertEquals
import org.junit.Test

class WaveApexTrackerTest {
    @Test
    fun confirmsHighThenIgnoresSmallBounceWhileFalling() {
        val tracker = WaveApexTracker()

        listOf(10.0, 20.0, 15.0, 13.0, 14.0, 12.0).forEachIndexed { index, price ->
            tracker.add(
                point = PricePoint(timestampMs = index.toLong(), price = price),
                reversalPercent = 20.0,
                maxAgeMs = 10_000,
            )
        }

        val apexes = tracker.confirmedApexes()
        assertEquals(1, apexes.size)
        assertEquals("confirmed high apex", apexes[0].label)
        assertEquals(20.0, apexes[0].price, 0.0001)
    }

    @Test
    fun confirmsLowOnlyAfterLargeEnoughRebound() {
        val tracker = WaveApexTracker()

        listOf(10.0, 20.0, 15.0, 13.0, 14.0, 12.0, 15.0).forEachIndexed { index, price ->
            tracker.add(
                point = PricePoint(timestampMs = index.toLong(), price = price),
                reversalPercent = 20.0,
                maxAgeMs = 10_000,
            )
        }

        val apexes = tracker.confirmedApexes()
        assertEquals(2, apexes.size)
        assertEquals("confirmed low apex", apexes[0].label)
        assertEquals(12.0, apexes[0].price, 0.0001)
        assertEquals("confirmed high apex", apexes[1].label)
        assertEquals(20.0, apexes[1].price, 0.0001)
    }

    @Test
    fun newestFirstApexListSupportsWalkingBackward() {
        val tracker = WaveApexTracker()

        listOf(3000.0, 3060.0, 3020.0, 3100.0, 3070.0, 3090.0).forEachIndexed { index, price ->
            tracker.add(
                point = PricePoint(timestampMs = index.toLong(), price = price),
                reversalPercent = 0.5,
                maxAgeMs = 10_000,
            )
        }

        val apexes = tracker.confirmedApexes()
        assertEquals(4, apexes.size)
        assertEquals("confirmed low apex", apexes[0].label)
        assertEquals(3070.0, apexes[0].price, 0.0001)
        assertEquals("confirmed high apex", apexes[1].label)
        assertEquals(3100.0, apexes[1].price, 0.0001)
        assertEquals("confirmed low apex", apexes[2].label)
        assertEquals(3020.0, apexes[2].price, 0.0001)
        assertEquals("confirmed high apex", apexes[3].label)
        assertEquals(3060.0, apexes[3].price, 0.0001)
    }

    @Test
    fun prunesApexesOlderThanConfiguredWindow() {
        val tracker = WaveApexTracker()

        listOf(
            0L to 100.0,
            1_000L to 110.0,
            2_000L to 104.0,
            20_000L to 112.0,
            21_000L to 106.0,
        ).forEach { (time, price) ->
            tracker.add(
                point = PricePoint(timestampMs = time, price = price),
                reversalPercent = 5.0,
                maxAgeMs = 10_000,
            )
        }

        val apexes = tracker.confirmedApexes()
        assertEquals(1, apexes.size)
        assertEquals(112.0, apexes[0].price, 0.0001)
    }
}
