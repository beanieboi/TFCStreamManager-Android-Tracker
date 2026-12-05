package com.tfcleipzig.tracker.calibration

import com.tfcleipzig.tracker.calibration.ExposureTracker.Exposure
import com.tfcleipzig.tracker.calibration.Guide.Command
import com.tfcleipzig.tracker.calibration.Guide.Position
import com.tfcleipzig.tracker.detection.TableEndReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideTest {
    private val start = Exposure(10_000_000, 100)
    private val dark = Guide.Candidate(Exposure(5_000_000, 100), "high", "high")
    private val mid = Guide.Candidate(start, "high", "high")
    private val bright = Guide.Candidate(Exposure(20_000_000, 100), "high", "high")
    private val positions = listOf(Position(1, 0, 0), Position(7, 3, 0))

    private fun reading(
        p: Position?,
        confidence: Float = 0.9f,
    ) = TableEndReader.Reading(p?.goals, p?.sets, p?.timeouts, null, null, null, confidence = confidence)

    /** Runs the whole guide; [read] says what each candidate reads at each position. */
    private fun run(
        guide: Guide,
        read: (Guide.Candidate, Position) -> TableEndReader.Reading,
    ): Command.Done {
        var command: Command? = guide.begin()
        var current: Guide.Candidate? = null
        while (command !is Command.Done) {
            command =
                when (command) {
                    is Command.SetStones -> guide.stonesSet()
                    is Command.Try -> {
                        current = command.candidate
                        guide.feed(read(current, guide.position))
                    }
                    null -> guide.feed(read(current!!, guide.position))
                    else -> error("unexpected $command")
                }
        }
        return command
    }

    @Test
    fun picksTheCandidateThatReadsRight() {
        val guide = Guide(positions, listOf(dark, mid, bright), start)
        val done = run(guide) { c, p -> if (c == bright) reading(p) else reading(null) }
        assertEquals(bright, done.best.candidate)
        assertEquals(6, done.best.right)
    }

    @Test
    fun wrongReadingsCostMoreThanMisses() {
        val guide = Guide(positions, listOf(dark, mid), start)
        val done =
            run(guide) { c, p ->
                when (c) {
                    // Right a bit more often, but sometimes wrong.
                    dark -> if (p.goals == 7) reading(Position(6, 3, 0)) else reading(p)
                    else -> if (p.goals == 7) reading(null) else reading(p)
                }
            }
        assertEquals(mid, done.best.candidate)
    }

    @Test
    fun tiesGoToConfidenceThenToTheStart() {
        val guide = Guide(positions, listOf(dark, mid, bright), start)
        val done = run(guide) { c, p -> reading(p, if (c == mid) 0.8f else 0.8f) }
        assertEquals(mid, done.best.candidate)
    }

    @Test
    fun settlingFramesDontCount() {
        val guide = Guide(listOf(Position(1, 0, 0)), listOf(mid), start, settleFrames = 4, sampleFrames = 6)
        guide.begin()
        guide.stonesSet()
        // The first four (wrong) frames are the camera catching up.
        repeat(4) { assertNull(guide.feed(reading(Position(2, 0, 0)))) }
        repeat(5) { assertNull(guide.feed(reading(Position(1, 0, 0)))) }
        val done = guide.feed(reading(Position(1, 0, 0)))
        assertTrue(done is Command.Done)
        assertEquals(6, (done as Command.Done).best.right)
        assertEquals(0, done.best.wrong)
    }

    @Test
    fun skipMovesOn() {
        val guide = Guide(positions, listOf(mid), start)
        guide.begin()
        val next = guide.skip()
        assertEquals(Command.SetStones(Position(7, 3, 0)), next)
    }

    @Test
    fun candidatesCoverExposureAndProcessing() {
        val cs = Guide.candidates(start, listOf("off", "fast", "high"), listOf("fast", "high"))
        assertEquals(Guide.EXPOSURE_FACTORS.size * Guide.PROCESSING.size, cs.size)
        assertTrue(cs.any { it.exposure == start && it.noise == "fast" && it.edge == "fast" })
    }
}
