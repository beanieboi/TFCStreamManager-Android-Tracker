package com.tfcleipzig.tracker.detection

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Reads the counters by their dots: every stone carries one round marker (white on the black
 * stones; on the green ones black since 2026-11-27, pink before), renewed on 2026-11-22
 * so each one is clear. One dot is one stone, so counting needs no run lengths:
 *
 * 1. Dots: small round blobs that are bright and colourless (white) or clearly red (pink), or dark
 *    and ringed by green face (black). A pink dot on green has no brightness contrast, only colour,
 *    which the camera keeps at half resolution; a black one stands out by brightness alone.
 * 2. The counter row: the line most dots of one size sit on (the camera may be rolled a little).
 * 3. Bars: the row splits at gaps wider than any inside a bar into the set bar (left, 5 stones)
 *    and the goal bar (right, 7 stones). Each bar drops its end caps, the stop's rod stub and
 *    blobs that aren't stone-like, then must have exactly its number of dots and the length that
 *    fits its count; otherwise that bar is not read (a hand, glare, something on it), the other
 *    still is.
 * 4. Free rod: the stretches of a bar without stones show the rod, a thin bright line with dark
 *    above and below. Where it is says how the stones are split, including when all of a bar's
 *    stones sit together at one end (goals 0 or 7).
 * 5. Counts as [TableEndReader] defines them: goals = stones right of the goal bar's free rod;
 *    sets = stones left of the set bar's first free rod; timeouts = 2 - stones right of its last.
 *
 * Gives the same [TableEndReader.Reading] as [TableEndReader], so calibration, sync and the debug
 * page work with either. Pure logic, no Android types.
 */
class DotReader : CounterReader {
    /** A dot: centre and size in pixels. */
    data class Dot(
        val x: Float,
        val y: Float,
        val size: Float,
    )

    private val endReader = TableEndReader()

    override fun read(frame: Frame): TableEndReader.Reading = read(frame, dots(frame))

    /** [read] with the dots given, e.g. with one taken out to compare. */
    internal fun read(
        frame: Frame,
        dots: List<Dot>,
    ): TableEndReader.Reading {
        val row = row(dots) ?: return fail("no row of dots (${dots.size} dots)")
        val (line, found) = row
        val pitch = pitch(found) ?: return fail("no pitch", line)
        val groups = bars(found, pitch)
        val problems = mutableListOf<String>()

        // Each bar is cleaned and read on its own, so a stray or missing dot on one bar only blanks
        // that bar's counts. With one bar in view, which bar it is must be clear from its dots.
        var set: BarRead? = null
        var goal: BarRead? = null
        val whole = 0..frame.width - 1
        when (groups.size) {
            0 -> return fail("no bar in ${found.size} dots", line)
            1 -> {
                val asSet = readBar(frame, line, groups[0], pitch, SET_STONES, whole)
                val asGoal = readBar(frame, line, groups[0], pitch, GOAL_STONES, whole)
                when {
                    asSet.chosen != null && asGoal.chosen == null -> set = asSet
                    asGoal.chosen != null && asSet.chosen == null -> goal = asGoal
                    else -> return fail("one bar of ${groups[0].size} dots", line)
                }
            }
            else -> {
                val between = ((groups[0].last().x + groups[1].first().x) / 2).toInt()
                set = readBar(frame, line, groups[0], pitch, SET_STONES, 0..between)
                goal = readBar(frame, line, groups[1], pitch, GOAL_STONES, between..frame.width - 1)
            }
        }
        problems += set?.problems ?: listOf("sets: no bar")
        problems += goal?.problems ?: listOf("goals: no bar")
        val goals = goal?.counts?.get(0)
        val sets = set?.counts?.get(0)
        val timeouts = set?.counts?.get(1)

        val setBar = set?.chosen?.let { bar(it.dots, it.rods, pitch, SET_STONES) }
        val goalBar = goal?.chosen?.let { bar(it.dots, it.rods, pitch, GOAL_STONES) }
        val (end, endScore) = if (setBar != null && goalBar != null) endReader.end(frame, line, setBar, goalBar) else null to 0f
        val read = listOf(goals, sets, timeouts).count { it != null } / 3f
        val stones = set?.chosen?.dots.orEmpty() + goal?.chosen?.dots.orEmpty()
        val rods = set?.chosen?.rods.orEmpty() + goal?.chosen?.rods.orEmpty()
        val spacing = 1f - (spread(stones, rods, pitch) / MAX_SPREAD).coerceIn(0f, 1f)
        val confidence = read * (0.5f + 0.5f * spacing)
        val luma = if (setBar != null && goalBar != null) endReader.stoneLuma(frame, line, setBar, goalBar) else null
        return TableEndReader.Reading(goals, sets, timeouts, line, setBar, goalBar, problems, end, endScore, confidence, luma)
    }

    /** One way to take a bar's blobs as its stones, and the free rod that leaves. */
    private class Layout(
        val dots: List<Dot>,
        val rods: List<Rod>,
        /** Why these can't be the bar's stones (count, frame edge); null when they can. */
        val problem: String?,
    )

    /**
     * A bar read: [counts] are goals, or sets and timeouts. [chosen] is a layout of the right
     * number of stones that reads them, for drawing and the end check; null when there is none.
     */
    private class BarRead(
        val counts: List<Int?>,
        val chosen: Layout?,
        val problems: List<String>,
    )

    /**
     * Reads one bar from its blobs. Of a pair of blobs too close to both be stones, one is an end
     * cap, the rod's stub or a stray, and which one isn't always clear: every choice is read, and
     * a count stands only if all choices that give one agree. Taking a cap for its stone moves no
     * stone across the free rod, so caps don't make a bar ambiguous; a stray next to a stone may.
     */
    private fun readBar(
        frame: Frame,
        line: StoneLine.Line,
        blobs: List<Dot>,
        pitch: Float,
        stones: Int,
        range: IntRange,
    ): BarRead {
        val names = if (stones == SET_STONES) listOf("sets", "timeouts") else listOf("goals")
        val reads =
            endCapVariants(blobs, pitch).map { variant ->
                val layout = layout(frame, line, withoutLoneBlobs(frame, line, variant, pitch, blobs), pitch, stones, range)
                val problems = mutableListOf<String>()
                val counts =
                    when {
                        layout.problem != null -> names.map { null }.also { problems += layout.problem }
                        stones == SET_STONES -> readSets(layout, pitch, problems).toList()
                        else -> listOf(readGoals(layout, pitch, problems))
                    }
                Triple(layout, counts, problems)
            }
        val problems = mutableListOf<String>()
        val counts =
            names.indices.map { i ->
                val values = reads.mapNotNull { it.second[i] }.toSortedSet()
                if (values.size > 1) problems += "${names[i]}: ${values.joinToString(" or ")}"
                values.singleOrNull()
            }
        if (counts.any { it == null }) {
            // Why, from the choice that got furthest.
            reads.maxBy { (l, c, _) -> (if (l.problem == null) 10 else 0) + c.count { it != null } }.third.forEach {
                if (it !in problems) problems += it
            }
        }
        val chosen = reads.firstOrNull { it.first.problem == null && it.second == counts }?.first
        return BarRead(counts, chosen, problems)
    }

    private fun layout(
        frame: Frame,
        line: StoneLine.Line,
        dots: List<Dot>,
        pitch: Float,
        stones: Int,
        range: IntRange,
    ): Layout {
        val name = if (stones == SET_STONES) "sets" else "goals"
        val margin = EDGE_MARGIN * pitch
        val problem =
            when {
                dots.size != stones -> "$name: ${dots.size} dots"
                dots.first().x < margin || dots.last().x > frame.width - 1 - margin -> "$name: bar at the frame edge"
                dots.any { bareRodBeside(frame, line, it, pitch) } -> "$name: bare rod beside a dot"
                else -> null
            }
        if (problem != null) return Layout(dots, emptyList(), problem)
        val reach = (FREE_REACH * pitch).toInt()
        val from = max(range.first, dots.first().x.toInt() - reach)
        val to = min(range.last, dots.last().x.toInt() + reach)
        return Layout(dots, if (from < to) rods(frame, line, dots, pitch, from, to) else emptyList(), null)
    }

    /**
     * Goals from the goal bar: stones right of its one free stretch. The bar's length must match:
     * about 6 pitches with all stones together (0 or 7), about 8 with the free rod between them.
     */
    private fun readGoals(
        b: Layout,
        pitch: Float,
        problems: MutableList<String>,
    ): Int? {
        val gaps = gaps(b.dots, b.rods)
        val span = (b.dots.last().x - b.dots.first().x) / pitch
        return when {
            gaps.size != 1 -> null.also { problems += "goals: ${gaps.size} free stretches" }
            !regular(b.dots, b.rods, pitch) -> null.also { problems += "goals: stones not evenly spaced" }
            else -> {
                val goals = GOAL_STONES - gaps.single()
                val expected = if (goals in 1 until GOAL_STONES) SPAN_SPLIT else SPAN_TOGETHER
                if (span in expected) goals else null.also { problems += "goals: bar %.1f pitches long".format(span) }
            }
        }
    }

    /**
     * Sets (stones 1-3) and timeouts (4-5) from the set bar, which a thin fixed stop between stones
     * 3 and 4 keeps apart: they can touch across it. Gap g has g stones left of it: 0-2 split the
     * sets, 4-5 the timeouts.
     */
    private fun readSets(
        b: Layout,
        pitch: Float,
        problems: MutableList<String>,
    ): Pair<Int?, Int?> {
        val setGaps = gaps(b.dots, b.rods)
        val stop = SET_SECTION in setGaps
        val setBlock = b.dots.take(SET_SECTION)
        val timeoutBlock = b.dots.drop(SET_SECTION)
        var sets: Int? = null
        var timeouts: Int? = null
        val inSets = setGaps.filter { it < SET_SECTION }
        when {
            inSets.size > 1 -> problems += "sets: ${inSets.size} free stretches"
            inSets.isEmpty() && !stop -> problems += "sets: no free rod"
            !regular(setBlock, b.rods, pitch) -> problems += "sets: stones not evenly spaced"
            else -> sets = inSets.singleOrNull() ?: SET_SECTION
        }
        val inTimeouts = setGaps.filter { it > SET_SECTION }
        when {
            inTimeouts.size > 1 -> problems += "timeouts: ${inTimeouts.size} free stretches"
            inTimeouts.isEmpty() && !stop -> problems += "timeouts: no free rod"
            !regular(timeoutBlock, b.rods, pitch) -> problems += "timeouts: stones not evenly spaced"
            // Stones right of the rod are timeouts left; with the rod at the stop, none.
            else -> timeouts = inTimeouts.singleOrNull()?.let { it - SET_SECTION } ?: 0
        }
        // One bar: when one section doesn't read, something on the bar is off, and the other
        // section's reading can't be trusted either.
        val s = sets ?: return null to null
        val t = timeouts ?: return null to null
        // The bar's length must match: shorter by the free stretch at either end that has no stone.
        run {
            val span = (b.dots.last().x - b.dots.first().x) / pitch
            val ends = (if (s == 0) 1 else 0) + (if (t == TIMEOUT_SECTION) 1 else 0)
            if (span !in SET_SPANS[ends]) {
                problems += "sets: bar %.1f pitches long".format(span)
                return null to null
            }
        }
        return s to t
    }

    private fun fail(
        problem: String,
        line: StoneLine.Line? = null,
    ) = TableEndReader.Reading(null, null, null, line, null, null, listOf(problem))

    /** White, pink and black dots (see the class comment). */
    fun dots(frame: Frame): List<Dot> = merged(lightDots(frame) + blackDots(frame))

    /** [dots] before overlapping ones are merged; for studies. */
    internal fun rawDots(frame: Frame): List<Dot> = lightDots(frame) + blackDots(frame)

    /**
     * Blobs that overlap are one dot, found twice (a black dot and a glint on it, or one split in
     * two): kept once, at their middle, as big as the bigger. Neighbouring stones' dots are a pitch
     * apart, about twice a dot's size, so they never overlap.
     */
    private fun merged(dots: List<Dot>): List<Dot> {
        val out = dots.sortedBy { it.x }.toMutableList()
        var i = 0
        while (i < out.size) {
            val a = out[i]
            val j = out.indexOfFirst { it !== a && abs(it.x - a.x) < (it.size + a.size) / 4 && abs(it.y - a.y) < (it.size + a.size) / 4 }
            if (j < 0) {
                i++
                continue
            }
            val b = out[j]
            out[i] = Dot((a.x + b.x) / 2, (a.y + b.y) / 2, max(a.size, b.size))
            out.removeAt(j)
            if (j < i) i--
        }
        return out
    }

    /** Bright colourless or clearly red pixels, grouped into small round blobs. */
    private fun lightDots(frame: Frame): List<Dot> {
        val w = frame.width
        val h = frame.height
        val mask = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val luma = frame.luma(x, y)
                if (luma < MIN_DOT_LUMA) continue
                val u = frame.u(x / 2, y / 2) - 128
                val v = frame.v(x / 2, y / 2) - 128
                val white = luma >= MIN_WHITE_LUMA && abs(u) <= NEUTRAL && abs(v) <= NEUTRAL
                val pink = v >= MIN_RED && v - u >= MIN_RED
                mask[y * w + x] = white || pink
            }
        }
        return blobs(mask, w, h).filter { it.round && it.n in MIN_DOT_AREA..maxDotArea(w, h) }.map { it.dot }
    }

    /**
     * Dark round blobs with green face all around: the black dots on the green stones. Dark means
     * black, or clearly darker than the green face nearby: the stones under the lamp mirror it,
     * and their dots come out grey (measured 90–100 on a face of 140). Only green pixels make up
     * the comparison, so the black gaps between stones don't drag it down. The ring is what tells
     * the dots from the black slot and the gaps.
     */
    private fun blackDots(frame: Frame): List<Dot> {
        val w = frame.width
        val h = frame.height
        val face = faceLuma(frame)
        // Hysteresis: a blob needs a clearly dark core and grows out to its edge, so a greyed dot
        // gets its full size.
        val core = BooleanArray(w * h)
        val mask =
            BooleanArray(w * h) {
                val luma = frame.luma(it % w, it / w)
                core[it] = luma < MAX_BLACK_LUMA || luma < face[it] * BLACK_RATIO
                core[it] || luma < face[it] * BLACK_EDGE_RATIO
            }
        return blobs(mask, w, h, core)
            .filter { it.seeded && it.round && it.n in MIN_DOT_AREA..maxDotArea(w, h) && ringedByGreen(frame, it) }
            .map { it.dot }
    }

    /**
     * Green face pixel: bright enough, V clearly below neutral, U not above it. Under daylight the
     * faces turn yellowish: V stays well below neutral (-47 to -60) but U sits near it (+1 to -16).
     */
    private fun isFace(
        frame: Frame,
        x: Int,
        y: Int,
    ) = frame.luma(x, y) >= MIN_FACE_LUMA && frame.u(x / 2, y / 2) - 128 <= MAX_FACE_U && frame.v(x / 2, y / 2) - 128 <= -MIN_GREEN

    /**
     * Mean luma of the green face pixels in the (2 [BLACK_WINDOW] + 1)² box around each pixel, or
     * 0 where there are too few to tell ([MIN_FACE_SHARE] of the box).
     */
    private fun faceLuma(frame: Frame): FloatArray {
        val w = frame.width
        val h = frame.height
        val stride = w + 1
        val sums = LongArray(stride * (h + 1))
        val counts = IntArray(stride * (h + 1))
        for (y in 0 until h) {
            var sum = 0L
            var count = 0
            for (x in 0 until w) {
                if (isFace(frame, x, y)) {
                    sum += frame.luma(x, y)
                    count++
                }
                val i = (y + 1) * stride + x + 1
                sums[i] = sums[i - stride] + sum
                counts[i] = counts[i - stride] + count
            }
        }
        return FloatArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val l = max(0, x - BLACK_WINDOW)
            val t = max(0, y - BLACK_WINDOW)
            val r = min(w, x + BLACK_WINDOW + 1)
            val b = min(h, y + BLACK_WINDOW + 1)
            val n = counts[b * stride + r] - counts[t * stride + r] - counts[b * stride + l] + counts[t * stride + l]
            if (n < (r - l) * (b - t) * MIN_FACE_SHARE) {
                0f
            } else {
                (sums[b * stride + r] - sums[t * stride + r] - sums[b * stride + l] + sums[t * stride + l]).toFloat() / n
            }
        }
    }

    /** Of [RING_SAMPLES] points just outside [b], how many are green face, clearly brighter than the blob. */
    private fun ringedByGreen(
        frame: Frame,
        b: Blob,
    ): Boolean {
        val cx = b.sx.toFloat() / b.n
        val cy = b.sy.toFloat() / b.n
        val radius = max(b.r - b.l + 1, b.b - b.t + 1) / 2f + RING_GAP
        var green = 0
        for (i in 0 until RING_SAMPLES) {
            val a = 2 * Math.PI * i / RING_SAMPLES
            val x = (cx + radius * kotlin.math.cos(a)).roundToInt()
            val y = (cy + radius * kotlin.math.sin(a)).roundToInt()
            if (x !in 0 until frame.width || y !in 0 until frame.height) continue
            if (isFace(frame, x, y)) green++
        }
        return green >= RING_SAMPLES * MIN_RING_GREEN
    }

    /** A connected blob of mask pixels: bounding box, pixel count and coordinate sums. */
    private class Blob(
        val l: Int,
        val t: Int,
        val r: Int,
        val b: Int,
        val n: Int,
        val sx: Long,
        val sy: Long,
        /** Has a pixel of the seed mask (see [blobs]). */
        val seeded: Boolean,
    ) {
        val round get() = (r - l + 1).let { bw -> (b - t + 1).let { bh -> bw <= 2 * bh && bh <= 2 * bw && n >= bw * bh * MIN_FILL } }
        val dot get() = Dot(sx.toFloat() / n, sy.toFloat() / n, sqrt((r - l + 1).toFloat() * (b - t + 1)))
    }

    /** The 4-connected blobs of [mask], each marked whether it has a pixel of [seed]. */
    private fun blobs(
        mask: BooleanArray,
        w: Int,
        h: Int,
        seed: BooleanArray? = null,
    ): List<Blob> {
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val blobs = mutableListOf<Blob>()
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var l = w
            var t = h
            var r = -1
            var b = -1
            var n = 0
            var sx = 0L
            var sy = 0L
            var sp = 0
            var seeded = seed == null
            stack[sp++] = start
            seen[start] = true
            while (sp > 0) {
                val i = stack[--sp]
                val x = i % w
                val y = i / w
                n++
                if (!seeded && seed!![i]) seeded = true
                sx += x
                sy += y
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
                if (x > 0 && mask[i - 1] && !seen[i - 1]) push(stack, sp++, i - 1, seen)
                if (x < w - 1 && mask[i + 1] && !seen[i + 1]) push(stack, sp++, i + 1, seen)
                if (y > 0 && mask[i - w] && !seen[i - w]) push(stack, sp++, i - w, seen)
                if (y < h - 1 && mask[i + w] && !seen[i + w]) push(stack, sp++, i + w, seen)
            }
            blobs += Blob(l, t, r, b, n, sx, sy, seeded)
        }
        return blobs
    }

    private fun push(
        stack: IntArray,
        at: Int,
        i: Int,
        seen: BooleanArray,
    ) {
        stack[at] = i
        seen[i] = true
    }

    /**
     * The line most dots sit on: for each slope, votes for where it crosses x = 0, a dot's own
     * size wide. Then only the dots near the winning line and of the row's typical size, left to
     * right.
     */
    fun row(dots: List<Dot>): Pair<StoneLine.Line, List<Dot>>? {
        if (dots.size < 2) return null
        var best: Pair<Float, List<Dot>>? = null
        var slope = -MAX_SLOPE
        while (slope <= MAX_SLOPE + 1e-6f) {
            val s = slope
            val sorted = dots.sortedBy { it.y - s * it.x }
            var j = 0
            for (i in sorted.indices) {
                val y0 = sorted[i].y - s * sorted[i].x
                while (j < sorted.size && sorted[j].y - s * sorted[j].x - y0 <= sorted[i].size) j++
                val group = sorted.subList(i, j)
                if (best == null || group.size > best.second.size) best = s to group.toList()
            }
            slope += SLOPE_STEP
        }
        val (_, group) = best ?: return null
        val size = group.map { it.size }.sorted()[group.size / 2]
        val sameSize = group.filter { it.size in size * MIN_SIZE_RATIO..size * MAX_SIZE_RATIO }
        if (sameSize.size < 2) return null
        // The vote only roughly says where: several slopes collect nearly the same dots, the first
        // of them is off by a few pixels at the bar ends (where the rod is a pixel or two thick),
        // and on a rolled camera it can swap a stone's dot at one end for a glint at the other.
        // So fit a line through its dots, then take the row's dots afresh from all of them.
        var (y0, s) = fit(sameSize)
        var onRow = sameSize
        repeat(2) {
            onRow =
                dots.filter {
                    it.size in size * MIN_SIZE_RATIO..size * MAX_SIZE_RATIO &&
                        abs(
                            it.y - (y0 + s * it.x),
                        ) <= size * ROW_DISTANCE
                }
            if (onRow.size >= 2) {
                fit(onRow).let { (a, b) ->
                    y0 = a
                    s = b
                }
            }
        }
        onRow = onRow.sortedBy { it.x }
        val pitch = pitch(onRow) ?: size * PITCH_PER_DOT
        return StoneLine.Line(y0, s, pitch.roundToInt(), emptyList()) to onRow
    }

    /**
     * The row's blobs split into the set bar and the goal bar, left to right: at gaps wider than
     * any inside a bar ([BAR_SPLIT]). A lone blob between or beside the bars is a stray; of more
     * groups the two largest are the bars. With both bars run together (a stray bridging the gap
     * between them), they split at the widest gap. Empty or one group when that's all there is.
     */
    internal fun bars(
        dots: List<Dot>,
        pitch: Float,
    ): List<List<Dot>> {
        val groups = mutableListOf<MutableList<Dot>>()
        for (d in dots) {
            if (groups.isEmpty() || d.x - groups.last().last().x > BAR_SPLIT * pitch) groups += mutableListOf(d) else groups.last() += d
        }
        val big = groups.filter { it.size >= 2 }
        if (big.size == 1 && big[0].size >= SET_STONES + GOAL_STONES - 2) {
            val g = big[0]
            val split = (1 until g.size).maxBy { g[it].x - g[it - 1].x }
            return listOf(g.subList(0, split), g.subList(split, g.size))
        }
        return big
            .withIndex()
            .sortedByDescending { it.value.size }
            .take(2)
            .sortedBy { it.index }
            .map { it.value }
    }

    /**
     * The ways to read a bar's blobs as stones. The bar's end caps glint like a dot right next to
     * the outermost stone, and so does the rod's stub at the set bar's fixed stop, between two
     * stones: two blobs closer than [CAP_GAP] pitches aren't both stones. A blob that close to both
     * neighbours is the stub; of a pair, either may be the stone, so both choices are returned (up
     * to [MAX_PAIRS] pairs). Keeping both would let a cap stand in for a stone whose dot was missed.
     */
    internal fun endCapVariants(
        bar: List<Dot>,
        pitch: Float,
    ): List<List<Dot>> {
        fun close(d: List<Dot>) = (1 until d.size).filter { d[it].x - d[it - 1].x < CAP_GAP * pitch }
        val kept = bar.toMutableList()
        while (true) {
            val c = close(kept)
            val inside = c.firstOrNull { it + 1 in c } ?: break
            kept.removeAt(inside)
        }
        val pairs = close(kept).take(MAX_PAIRS).map { kept[it - 1] to kept[it] }
        var variants = listOf(kept.toList())
        for ((a, b) in pairs) variants = variants.flatMap { listOf(it - a, it - b) }
        return variants
    }

    /**
     * A bar's outermost blob with no other blob within [LONE_GAP] pitches is a stone only if the
     * rod comes out from under it, towards the bar, where a stone's face ends: [STONE_EDGE] pitches
     * from its centre. An end cap is narrower, the rod runs right into it; a glint or something
     * lying on the board has no rod beside it, or only further off. Measured on recordings with the
     * truth: stones 0.42 to 0.59, caps 0.21 to 0.33, 1.0 or more, or no rod at all.
     *
     * Checked whatever the count: a missed dot and a glint beside the bar add up to the right number
     * of blobs and read wrong. A real stone that fails it leaves its bar a dot short, unread.
     */
    internal fun withoutLoneBlobs(
        frame: Frame,
        line: StoneLine.Line,
        bar: List<Dot>,
        pitch: Float,
        /** All the bar's blobs: a blob near one of them isn't lone, even where [bar] leaves that one out. */
        all: List<Dot> = bar,
    ): List<Dot> {
        val kept = bar.toMutableList()
        while (kept.size >= 2) {
            val lone =
                listOf(0 to 1, kept.size - 1 to -1).firstOrNull { (i, inward) ->
                    val e = kept[i]
                    all.none { it !== e && abs(it.x - e.x) <= LONE_GAP * pitch } &&
                        rodStart(frame, line, e, inward, pitch)?.let { it in STONE_EDGE } != true
                } ?: break
            kept.removeAt(lone.first)
        }
        return kept
    }

    /**
     * A stone covers the rod under its face, so the rod shows no closer than [STONE_EDGE] to its
     * dot's centre; a glint or a ring lying on the bare rod has rod right next to it.
     */
    private fun bareRodBeside(
        frame: Frame,
        line: StoneLine.Line,
        e: Dot,
        pitch: Float,
    ): Boolean = listOf(-1, 1).any { dir -> rodStart(frame, line, e, dir, pitch)?.let { it < BARE_ROD } == true }

    /** Pitches from [e]'s centre, going [dir], to where the thin rod line shows for 3 columns; null within 3 pitches. */
    private fun rodStart(
        frame: Frame,
        line: StoneLine.Line,
        e: Dot,
        dir: Int,
        pitch: Float,
    ): Float? {
        // Thin: a rod is a few pixels, a dot several times that.
        val flank = max(3, (pitch * THIN_FLANK).roundToInt())
        var run = 0
        for (step in (e.size / 2).roundToInt() + 1..(3 * pitch).toInt()) {
            val x = (e.x + dir * step).roundToInt()
            if (x < 0 || x >= frame.width) return null
            val c = line.centerAt(x).roundToInt()
            if (c - flank < 0 || c + flank >= frame.height) return null
            val rod = (c - 1..c + 1).maxOf { frame.luma(x, it) }
            val dark = max(frame.luma(x, c - flank), frame.luma(x, c + flank))
            run = if (rod >= MIN_ROD_LUMA && rod - dark >= MIN_ROD_CONTRAST) run + 1 else 0
            if (run == 3) return (step - 2) / pitch
        }
        return null
    }

    /** Least-squares line through the dots' centres: (y at x = 0, slope). */
    private fun fit(dots: List<Dot>): Pair<Float, Float> {
        val mx = dots.map { it.x }.average()
        val my = dots.map { it.y }.average()
        val sxx = dots.sumOf { (it.x - mx) * (it.x - mx) }
        val slope = if (sxx < 1e-6) 0.0 else dots.sumOf { (it.x - mx) * (it.y - my) } / sxx
        return (my - slope * mx).toFloat() to slope.toFloat()
    }

    /**
     * Stone pitch, from the gaps between neighbouring dots that touch (the smaller ones). A stray or
     * the stop's rod stub splits a gap into short ones that drag a plain median down, so: the gap
     * most others are within [PITCH_TOLERANCE] of (the larger on a tie), and the median of those.
     */
    internal fun pitch(dots: List<Dot>): Float? {
        if (dots.size < 3) return null
        val gaps = (1 until dots.size).map { dots[it].x - dots[it - 1].x }.sorted()
        val touching = gaps.take(max(1, gaps.size - LARGE_GAPS))

        fun near(g: Float) = touching.filter { abs(it - g) <= PITCH_TOLERANCE * g }
        val best = touching.maxWith(compareBy({ near(it).size }, { it }))
        return near(best).let { it[it.size / 2] }
    }

    /** A free stretch of rod: [start] until [end] along the row. */
    data class Rod(
        val start: Int,
        val end: Int,
    ) {
        val center get() = (start + end) / 2f
        val length get() = end - start
    }

    /**
     * Columns from [from] to [to] where the row shows a thin bright line with dark above and
     * below, away from the stones, grouped into stretches at least [MIN_ROD_PITCHES] long.
     */
    private fun rods(
        frame: Frame,
        line: StoneLine.Line,
        dots: List<Dot>,
        pitch: Float,
        from: Int,
        to: Int,
    ): List<Rod> {
        val flank = max(2, (pitch * FLANK).roundToInt())
        val clear = pitch * CLEAR_OF_STONES
        val isRod =
            BooleanArray(to - from + 1) { i ->
                val x = from + i
                if (dots.any { abs(it.x - x) < clear }) return@BooleanArray false
                val c = line.centerAt(x).roundToInt()
                if (c - flank < 0 || c + flank >= frame.height) return@BooleanArray false
                val rod = (c - 1..c + 1).maxOf { frame.luma(x, it) }
                val dark = max(frame.luma(x, c - flank), frame.luma(x, c + flank))
                rod >= MIN_ROD_LUMA && rod - dark >= MIN_ROD_CONTRAST
            }
        val rods = mutableListOf<Rod>()
        var start = -1
        var lastOn = -1
        for (i in isRod.indices) {
            if (!isRod[i]) continue
            if (start >= 0 && i - lastOn > ROD_HOLE) {
                rods += Rod(from + start, from + lastOn + 1)
                start = -1
            }
            if (start < 0) start = i
            lastOn = i
        }
        if (start >= 0) rods += Rod(from + start, from + lastOn + 1)
        // A rod stretch runs from stone to stone; the clear zone around each dot cuts its ends.
        return rods.filter { it.length + 2 * (clear - pitch / 2) >= MIN_ROD_PITCHES * pitch }
    }

    /**
     * The stones between and beyond the free stretches sit side by side: neighbouring dots not
     * separated by a rod are about a pitch apart.
     */
    private fun regular(
        dots: List<Dot>,
        rods: List<Rod>,
        pitch: Float,
    ): Boolean =
        (1 until dots.size).all { i ->
            val a = dots[i - 1].x
            val b = dots[i].x
            val gap = (b - a) / pitch
            when {
                // Across a free stretch: at least its length plus a stone.
                rods.any { it.center in a..b } -> gap >= MIN_FREE_GAP
                else -> gap in TOUCHING
            }
        }

    /** The gaps between [dots] that free rod shows in, by how many dots are left of each. */
    private fun gaps(
        dots: List<Dot>,
        rods: List<Rod>,
    ): Set<Int> = rods.map { r -> dots.count { it.x < r.center } }.toSet()

    /** How unevenly neighbouring stones sit, in pitches (0: perfectly even). */
    private fun spread(
        dots: List<Dot>,
        rods: List<Rod>,
        pitch: Float,
    ): Float {
        // Only stones that touch: not across a free rod, the fixed stop or the gap between the bars.
        val gaps =
            (1 until dots.size)
                .filter { i -> rods.none { it.center in dots[i - 1].x..dots[i].x } }
                .map { (dots[it].x - dots[it - 1].x) / pitch }
                .filter { it in TOUCHING }
        if (gaps.size < 2) return 0f
        val mean = gaps.average()
        return sqrt(gaps.sumOf { (it - mean) * (it - mean) } / gaps.size).toFloat()
    }

    /** The bar as [TableEndReader] describes one: stones as dot runs, free stretches as rod runs. */
    private fun bar(
        dots: List<Dot>,
        rods: List<Rod>,
        pitch: Float,
        stones: Int,
    ): BarScan.Bar {
        val half = (pitch / 2).roundToInt()
        val runs =
            (
                dots.map { BarScan.Run(BarScan.Kind.DOT, it.x.roundToInt() - half, it.x.roundToInt() + half) } +
                    rods.map { BarScan.Run(BarScan.Kind.ROD, it.start, it.end) }
            ).sortedBy { it.start }
        return BarScan.Bar(runs.first().start, runs.last().end, runs, pitch, stones)
    }

    companion object {
        const val SET_STONES = 5
        const val GOAL_STONES = 7

        /** The set bar: 3 stones for sets left of the fixed stop, 2 for timeouts right of it. */
        const val SET_SECTION = 3
        const val TIMEOUT_SECTION = 2

        /** Dot pixels: at least this bright; white ones brighter still and without colour. */
        const val MIN_DOT_LUMA = 70
        const val MIN_WHITE_LUMA = 140
        const val NEUTRAL = 22

        /** Pink: V this far above neutral and above U. */
        const val MIN_RED = 14

        /**
         * Black dot pixels: darker than this. Measured 2026-11-27 at 6 ms iso 400: dot 20–45, green
         * face 105–135, slot and gaps 5–60 (the ring check sorts those out).
         */
        const val MAX_BLACK_LUMA = 70

        /**
         * Or darker than this share of the green face within [BLACK_WINDOW] px, where face makes up
         * at least [MIN_FACE_SHARE] of that box: a dot greyed by the lamp's reflection.
         */
        const val BLACK_RATIO = 0.85f

        /** A dark core grows out to pixels darker than this share of the face: the dot's edge. */
        const val BLACK_EDGE_RATIO = 0.92f
        const val BLACK_WINDOW = 6
        const val MIN_FACE_SHARE = 0.25f

        /** The ring around a black dot: this many points, this far (px) outside the blob. */
        const val RING_SAMPLES = 16
        const val RING_GAP = 2f

        /** A ring point is green face: this bright, U and V this far below neutral; most points must be. */
        const val MIN_FACE_LUMA = 75
        const val MIN_GREEN = 10
        const val MAX_FACE_U = 5
        const val MIN_RING_GREEN = 0.6f

        /** Blob shape: area in pixels, share of its box filled. */
        const val MIN_DOT_AREA = 4
        const val MIN_FILL = 0.45f

        fun maxDotArea(
            width: Int,
            height: Int,
        ) = width * height / 1500

        /** Row search: slopes up to ±0.15 (about ±8°) in steps of 0.005. */
        const val MAX_SLOPE = 0.15f
        const val SLOPE_STEP = 0.005f

        /** Dots on the row are within these multiples of the row's typical dot size. */
        const val MIN_SIZE_RATIO = 0.65f
        const val MAX_SIZE_RATIO = 1.6f

        /** Dots on the row are at most this many dot sizes off the fitted line. */
        const val ROW_DISTANCE = 0.6f

        /** Pitch when it can't be measured: a dot is about half a stone wide. */
        const val PITCH_PER_DOT = 2.2f

        /** Gaps that aren't stone to stone: up to two free stretches and the one between the bars, plus one spare. */
        const val LARGE_GAPS = 4

        /** An outermost blob this many pitches or more from the next is checked by [withoutLoneBlobs]. */
        const val LONE_GAP = 1.2f

        /** Where the rod comes out from under a stone, in pitches from its dot's centre. */
        val STONE_EDGE = 0.38f..0.75f

        /** Dark this close (in pitches, at least 3 px) above and below makes a thin rod line. */
        const val THIN_FLANK = 0.2f

        /** The outer stones' dots must be at least this many pitches inside the frame. */
        const val EDGE_MARGIN = 1f

        /** Free stretches are looked for this many pitches beyond the outer dots. */
        const val FREE_REACH = 3.5f

        /** Rod test: the dark flanks this many pitches above and below the row. */
        const val FLANK = 0.42f

        /** Columns this close to a dot (in pitches) are stone, not rod. */
        const val CLEAR_OF_STONES = 0.6f

        /** A rod line: at least this bright, and this much brighter than its flanks. */
        const val MIN_ROD_LUMA = 70
        const val MIN_ROD_CONTRAST = 35

        /** Rod columns may miss this many pixels in a row (glints, noise) and still be one stretch. */
        const val ROD_HOLE = 2

        /** Shortest free stretch, in pitches: physically about 1.8, less where it meets a stone. */
        const val MIN_ROD_PITCHES = 0.9f

        /** Gaps wider than this (in pitches) separate the bars: inside a bar at most 5.2 (sets 3, timeouts 0), between them 8.4 or more. */
        const val BAR_SPLIT = 6.8f

        /**
         * Goal bar length, first to last dot in pitches: with the free rod between the stones (goals 1-6;
         * measured 7.2 to 8.3) and with all stones together (0 or 7; 5.9 to 6.4).
         */
        val SPAN_SPLIT = 6.95f..8.6f
        val SPAN_TOGETHER = 5.6f..6.7f

        /**
         * Set bar length, by how many of its ends have no stone (sets 0, timeouts 2): measured 7.2 to
         * 8.2, 5.9 to 6.6 and 4.4 to 5.0.
         */
        val SET_SPANS = listOf(6.95f..8.55f, 5.55f..6.85f, 4.1f..5.3f)

        /** Closer than this (in pitches) to its neighbour, a blob may be an end cap or a stub rather than a stone: caps sit about 0.85 from the last stone, touching stones 0.87 or more apart. */
        const val CAP_GAP = 0.9f

        /** At most this many close pairs per bar are read both ways (2^n ways). */
        const val MAX_PAIRS = 3

        /** Gaps within this share of each other count as the same pitch. */
        const val PITCH_TOLERANCE = 0.1f

        /** Rod this close (in pitches) to a dot's centre is bare rod, not the edge of a stone's face (measured 0.42 or more; a glint on the rod about 0.3). */
        const val BARE_ROD = 0.34f

        /** Dots across a free stretch are at least this many pitches apart: measured 2.0 or more. */
        const val MIN_FREE_GAP = 1.8f

        /**
         * Neighbouring stones without rod between them are this many pitches apart: a stone sits
         * loose by up to half its width when the table shakes. One moved a whole stone leaves 2.
         */
        val TOUCHING = 0.75f..1.6f

        /** [spread] at which confidence bottoms out. */
        const val MAX_SPREAD = 0.2f
    }
}
