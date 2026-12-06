package com.tfcleipzig.tracker.debug

import com.tfcleipzig.tracker.detection.TableEndReader
import kotlin.random.Random

/**
 * Guided recording, for data to tune the reader offline: asks for one stone combination after the
 * other ([plan]: the bar states that read worst, shuffled, each with a [Style]), and once the person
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

    val positions: List<Position> = plan().shuffled(Random(seed))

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

        /**
         * Set bar states (sets to timeouts) that read worst on the recordings or were hardly
         * recorded (DotSimulationTest, 2026-12-06): 15-27 % unread, 0/1 only 9 frames. Each comes
         * in every [Style]; the rest once.
         */
        val HARD_SET_BAR = listOf(0 to 0, 0 to 1, 0 to 2, 1 to 1, 3 to 0, 3 to 1, 2 to 2)
        val EASY_SET_BAR = listOf(1 to 0, 1 to 2, 2 to 0, 2 to 1, 3 to 2)

        /**
         * Goals, weighted the same way: 0, 1 and 6 (a lone stone or all at one end) 22-27 %
         * unread, 5 15 %, 2 and 4 nearly always read. As often as each is listed.
         */
        val GOAL_WEIGHTS = listOf(0, 1, 6, 5, 0, 1, 6, 5, 0, 1, 6, 3, 7, 0, 1, 6, 5, 3, 7, 2, 0, 1, 6, 5, 7, 4)

        /**
         * The targeted plan instead of all 96 combinations: the bars read on their own, so a
         * combination of goals and set bar adds nothing; what counts is each bar's state and style.
         * Hard set bar states in all three styles, easy ones in one; goals spread over them so each
         * hard goal value comes in every style.
         */
        fun plan(): List<Position> {
            val styles = Style.entries
            val setBar =
                (
                    HARD_SET_BAR.flatMap { st ->
                        styles.map { st to it }
                    } + EASY_SET_BAR.mapIndexed { i, st -> st to styles[i % styles.size] }
                ).sortedBy { it.second }
            return setBar.mapIndexed { i, (st, style) -> Position(GOAL_WEIGHTS[i], st.first, st.second, style) }
        }
    }
}
