package com.tfcleipzig.tracker.debug

import com.tfcleipzig.tracker.debug.Collector.Command
import com.tfcleipzig.tracker.detection.TableEndReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectorTest {
    private fun reading(
        g: Int?,
        s: Int?,
        t: Int?,
    ) = TableEndReader.Reading(g, s, t, null, null, null)

    @Test
    fun coversEveryCombinationOnce() {
        val c = Collector(seed = 1)
        assertEquals(8 * 4 * 3, c.positions.size)
        assertEquals(
            c.positions.size,
            c.positions
                .map { Triple(it.goals, it.sets, it.timeouts) }
                .toSet()
                .size,
        )
        assertTrue(Collector.Style.entries.all { s -> c.positions.any { it.style == s } })
    }

    @Test
    fun recordsFramesThenAsksForTheNext() {
        val c = Collector(seed = 1, frames = 3, settleFrames = 1)
        val first = c.position
        c.begin()
        assertEquals(Command.Record(first), c.stonesSet())
        val p = first
        // The settling frame doesn't count.
        assertNull(c.feed(reading(null, null, null)))
        assertNull(c.feed(reading(p.goals, p.sets, p.timeouts)))
        assertNull(c.feed(reading(null, null, null)))
        val next = c.feed(reading(p.goals + 1, p.sets, p.timeouts))
        assertEquals(Command.SetStones(c.position), next)
        assertEquals(1, c.right)
        assertEquals(1, c.unread)
        assertEquals(1, c.wrong)
    }

    @Test
    fun readingsWhileSettingStonesAreIgnored() {
        val c = Collector(seed = 1)
        c.begin()
        repeat(20) { assertNull(c.feed(reading(1, 1, 1))) }
        assertEquals(0, c.right + c.unread + c.wrong)
    }

    @Test
    fun skipMovesOn() {
        val c = Collector(seed = 1)
        c.begin()
        val second = c.positions[1]
        assertEquals(Command.SetStones(second), c.skip())
    }
}
