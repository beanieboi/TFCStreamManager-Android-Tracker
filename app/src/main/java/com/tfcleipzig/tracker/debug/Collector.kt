package com.tfcleipzig.tracker.debug

import com.tfcleipzig.tracker.detection.TableEndReader
import kotlin.random.Random

/**
 * Guided recording, for data to tune the reader offline: asks for one stone combination after the
 * other (every one of goals × sets × timeouts, shuffled, each with a [Style]), and once the person
 * says they are set, keeps [frames] readings at the current camera settings with that truth. The
 * caller records them; this only says what to ask for and when a combination is done, and tallies
 * how the reader did.
 *
 * Pure logic: the caller applies the [Command]s and feeds every reading.
 */
class Collector(
    seed: Long,
    /** Where to start in [positions]: where the last session stopped, so they all come up in turn. */
    startAt: Int = 0,
    val frames: Int = 8,
    private val settleFrames: Int = 1,
) {
    data class Position(
        val goals: Int,
        val sets: Int,
        val timeouts: Int,
        val style: Style,
    )

    /** How to set the stones: the reader must cope with all of them. */
    enum class Style(
        val hint: String,
    ) {
        TIGHT("pushed together"),
        LOOSE("a bit loose, not pushed together"),
        UNEVEN("loose and uneven, gaps of different sizes"),
    }

    sealed interface Command {
        /** Hands on the stones: set them to [position]. */
        data class SetStones(
            val position: Position,
        ) : Command

        /** Stones set: record with this truth. */
        data class Record(
            val position: Position,
        ) : Command
    }

    enum class Phase { SET_STONES, RECORDING }

    val positions: List<Position> =
        (0..GOALS)
            .flatMap { g -> (0..SETS).flatMap { s -> (0..TIMEOUTS).map { t -> Triple(g, s, t) } } }
            .shuffled(Random(seed))
            .mapIndexed { i, (g, s, t) -> Position(g, s, t, Style.entries[i % Style.entries.size]) }

    var phase = Phase.SET_STONES
        private set

    /** Index into [positions]; past the end it starts over. */
    var step = startAt
        private set

    /** Readings kept at the current position. */
    var kept = 0
        private set

    var right = 0
        private set
    var unread = 0
        private set
    var wrong = 0
        private set

    private var seen = 0

    val position get() = positions[step % positions.size]

    fun begin(): Command = Command.SetStones(position)

    fun stonesSet(): Command? {
        if (phase != Phase.SET_STONES) return null
        phase = Phase.RECORDING
        kept = 0
        seen = 0
        return Command.Record(position)
    }

    /** Skips the current combination. */
    fun skip(): Command = next()

    /** One reading while recording; returns the next command once the combination is done. */
    fun feed(reading: TableEndReader.Reading): Command? {
        if (phase != Phase.RECORDING) return null
        seen++
        if (seen <= settleFrames) return null
        kept++
        val p = position
        val got = listOf(reading.goals, reading.sets, reading.timeouts)
        val want = listOf(p.goals, p.sets, p.timeouts)
        when {
            got == want -> right++
            got.indices.any { got[it] != null && got[it] != want[it] } -> wrong++
            else -> unread++
        }
        return if (kept >= frames) next() else null
    }

    private fun next(): Command {
        step++
        phase = Phase.SET_STONES
        return Command.SetStones(position)
    }

    companion object {
        const val GOALS = 7
        const val SETS = 3
        const val TIMEOUTS = 2
    }
}
