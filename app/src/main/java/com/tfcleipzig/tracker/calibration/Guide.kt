package com.tfcleipzig.tracker.calibration

import com.tfcleipzig.tracker.calibration.ExposureTracker.Exposure
import com.tfcleipzig.tracker.detection.TableEndReader
import kotlin.math.abs
import kotlin.math.ln

/**
 * Guided calibration: the person at the table sets the stones to [positions], one after the other,
 * and says when they are set; at each, every [candidates] setting gets [settleFrames] stills to
 * take effect and [sampleFrames] readings, each right only if goals, sets and timeouts all match.
 * The candidate right most often over all positions wins; ties go to the higher confidence, then
 * to the exposure nearest the start. Unlike [Calibrator] it knows the truth, so it can't settle on
 * a setting that reads steadily but wrong.
 *
 * Pure logic: the caller applies the [Command]s and feeds every reading.
 */
class Guide(
    val positions: List<Position> = DEFAULT_POSITIONS,
    val candidates: List<Candidate>,
    private val start: Exposure,
    private val settleFrames: Int = 1,
    private val sampleFrames: Int = 3,
) {
    data class Position(
        val goals: Int,
        val sets: Int,
        val timeouts: Int,
    ) {
        fun matches(r: TableEndReader.Reading) = r.goals == goals && r.sets == sets && r.timeouts == timeouts
    }

    data class Candidate(
        val exposure: Exposure,
        val noise: String,
        val edge: String,
    )

    /** How one candidate did so far. */
    data class Score(
        val candidate: Candidate,
        val right: Int,
        val wrong: Int,
        val total: Int,
        val confidence: Float,
        val stoneLuma: Float?,
    )

    sealed interface Command {
        /** Back to normal reading while the stones are moved to [position]. */
        data class SetStones(
            val position: Position,
        ) : Command

        /** Stream with [candidate] on the camera. */
        data class Try(
            val candidate: Candidate,
        ) : Command

        /** All positions done; [best] is the one to keep. */
        data class Done(
            val best: Score,
        ) : Command
    }

    enum class Phase { SET_STONES, MEASURING, DONE }

    var phase = Phase.SET_STONES
        private set

    /** Index into [positions]. */
    var step = 0
        private set

    /** Index into [candidates] while measuring. */
    var tried = 0
        private set

    val position get() = positions[step.coerceAtMost(positions.size - 1)]

    private val readings = candidates.associateWith { mutableListOf<TableEndReader.Reading>() }
    private val rightAt = candidates.associateWith { 0 }.toMutableMap()
    private var frames = 0

    /** The first command: set the stones for the first position. */
    fun begin(): Command = Command.SetStones(position)

    /** The stones show [position] now; start trying candidates. */
    fun stonesSet(): Command? {
        if (phase != Phase.SET_STONES) return null
        phase = Phase.MEASURING
        tried = 0
        frames = 0
        return Command.Try(candidates[0])
    }

    /** Skips the current position (it can't be set, or something's in the way). */
    fun skip(): Command = nextPosition()

    /** One reading at the current setting; returns what to do next, if anything. */
    fun feed(reading: TableEndReader.Reading): Command? {
        if (phase != Phase.MEASURING) return null
        frames++
        if (frames <= settleFrames) return null
        val c = candidates[tried]
        readings.getValue(c) += reading
        if (position.matches(reading)) rightAt[c] = rightAt.getValue(c) + 1
        if (frames < settleFrames + sampleFrames) return null
        tried++
        frames = 0
        if (tried < candidates.size) return Command.Try(candidates[tried])
        return nextPosition()
    }

    private fun nextPosition(): Command {
        step++
        if (step < positions.size) {
            phase = Phase.SET_STONES
            return Command.SetStones(position)
        }
        phase = Phase.DONE
        return Command.Done(best())
    }

    /** Every candidate's score, best first. */
    fun scores(): List<Score> =
        candidates
            .map { c ->
                val rs = readings.getValue(c)
                val right = rightAt.getValue(c)
                val read = rs.filter { it.goals != null && it.sets != null && it.timeouts != null }
                val lumas = rs.mapNotNull { it.stoneLuma }.sorted()
                Score(
                    candidate = c,
                    right = right,
                    wrong = read.size - right,
                    total = rs.size,
                    confidence = if (rs.isEmpty()) 0f else rs.map { it.confidence }.average().toFloat(),
                    stoneLuma = lumas.getOrNull(lumas.size / 2),
                )
            }.sortedWith(
                compareByDescending<Score> { it.right - WRONG_WEIGHT * it.wrong }
                    .thenByDescending { it.confidence }
                    .thenBy { abs(ln(it.candidate.exposure.value / start.value)) },
            )

    fun best(): Score = scores().first()

    companion object {
        /** A wrong count costs this many right ones: a wrong score on the board is worse than none. */
        const val WRONG_WEIGHT = 3

        /** Every value of each counter at least once; the first is a common resting state. */
        val DEFAULT_POSITIONS =
            listOf(
                Position(goals = 1, sets = 0, timeouts = 0),
                Position(goals = 0, sets = 0, timeouts = 2),
                Position(goals = 7, sets = 3, timeouts = 0),
                Position(goals = 3, sets = 1, timeouts = 1),
                Position(goals = 5, sets = 2, timeouts = 2),
                Position(goals = 6, sets = 3, timeouts = 1),
            )

        /** Exposure steps around the start, half a stop apart over ±1 stop. */
        val EXPOSURE_FACTORS = listOf(0.5, 0.71, 1.0, 1.41, 2.0)

        /** Noise reduction × sharpening pairs to try. */
        val PROCESSING = listOf("high" to "high", "fast" to "fast")

        /** [EXPOSURE_FACTORS] around [start] × [PROCESSING], keeping only levels the camera offers. */
        fun candidates(
            start: Exposure,
            noises: List<String>,
            edges: List<String>,
        ): List<Candidate> {
            val processing = PROCESSING.filter { (n, e) -> n in noises && e in edges }.ifEmpty { listOf("high" to "high") }
            return EXPOSURE_FACTORS
                .map { ExposureTracker.split(start.value * it) }
                .distinct()
                .flatMap { e -> processing.map { (n, ed) -> Candidate(e, n, ed) } }
        }
    }
}
