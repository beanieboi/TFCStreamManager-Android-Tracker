package com.tfcleipzig.tracker.debug

import com.tfcleipzig.tracker.debug.Collector.Command
import com.tfcleipzig.tracker.detection.TableEndReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollectorTest {
    private fun reading(
        g: Int?,
        s: Int?,
        t: Int?,
    ) = TableEndReader.Reading(g, s, t, null, null, null)

    @Test
    fun planCoversEveryBarStateAndTheHardOnesInEveryStyle() {
        val p = Collector(seed = 1).positions
        assertEquals(26, p.size)
        assertEquals((0..7).toSet(), p.map { it.goals }.toSet())
        assertEquals(12, p.map { it.sets to it.timeouts }.toSet().size)
        val styles = Collector.Style.entries.toSet()
        for (st in Collector.HARD_SET_BAR) {
            assertEquals("$st", styles, p.filter { it.sets to it.timeouts == st }.map { it.style }.toSet())
        }
        for (g in listOf(0, 1, 5, 6)) assertEquals("goals $g", styles, p.filter { it.goals == g }.map { it.style }.toSet())
        assertEquals("no duplicates", p.size, p.toSet().size)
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
