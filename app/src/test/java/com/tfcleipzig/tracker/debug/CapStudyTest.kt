package com.tfcleipzig.tracker.debug

import com.tfcleipzig.tracker.debug.Recording.Record
import com.tfcleipzig.tracker.detection.DotReader
import com.tfcleipzig.tracker.detection.DotReader.Dot
import com.tfcleipzig.tracker.detection.Frame
import com.tfcleipzig.tracker.detection.StoneLine
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Study, not a check: for the outermost blob at each end of each bar in recorded frames with a
 * truth, how far from its centre the bright rod line starts, inwards and outwards, in pitches;
 * labelled stone or cap from the truth. `RECORDING=recordings ./gradlew ... --tests '*CapStudyTest*'`
 */
class CapStudyTest {
    private data class Sample(
        val label: String,
        val inward: Float?,
        val outward: Float?,
        val size: Float,
        val where: String,
        /** Pitches to the nearest other blob on the row. */
        val gap: Float,
    )

    @Test
    fun study() {
        val path = System.getenv("RECORDING")
        assumeTrue(path != null)
        val root = File(path!!).takeIf { it.isAbsolute } ?: File("..", path)
        val sessions =
            root
                .listFiles()
                .orEmpty()
                .filter { File(it, Recording.META).exists() }
                .sortedBy { it.name }
        val reader = DotReader()
        val samples = mutableListOf<Sample>()
        for (session in sessions) {
            val meta = Recording.json.decodeFromString<Recording.Meta>(File(session, Recording.META).readText())
            val records =
                File(session, Recording.RECORDS)
                    .readLines()
                    .filter { it.isNotBlank() }
                    .mapNotNull { runCatching { Recording.json.decodeFromString<Record>(it) }.getOrNull() }
            for (r in records) {
                val truth = r.truth ?: continue
                if (r.handInView || r.mode != "") continue
                val file = r.frame?.let { File(session, it) }?.takeIf { it.exists() } ?: continue
                val frame = Recording.unpack(file.readBytes(), meta.width, meta.height)
                val dots = reader.dots(frame)
                val (line, found) = reader.row(dots) ?: continue
                val pitch = reader.pitch(found) ?: continue

                fun right(d: List<Dot>) =
                    reader.read(frame, d).let {
                        it.goals == truth.goals &&
                            it.sets == truth.sets &&
                            it.timeouts == truth.timeouts
                    }
                val ends = ends(found)
                val where = "${session.name}#${r.n} ${truth.goals}/${truth.sets}/${truth.timeouts}"
                if (right(dots)) {
                    val kept =
                        reader.bars(found, pitch).flatMap { b ->
                            reader.endCapVariants(b, pitch).reduce { a, v -> a.filter { it in v } }
                        }
                    for (e in ends) samples += sample(frame, line, pitch, found, e, if (e in kept) "stone" else "cap", where)
                } else {
                    // One end blob too many: the one whose removal reads right is a cap, the others stones.
                    val fixes = ends.filter { e -> right(dots - e) }
                    if (fixes.size != 1) continue
                    val cap = fixes[0]
                    for (e in ends) samples += sample(frame, line, pitch, found, e, if (e == cap) "cap" else "stone", where + " (fixed)")
                }
            }
        }
        val groups =
            listOf(
                "isolated cap" to samples.filter { it.label == "cap" && it.gap > ISOLATED },
                "end stone, free rod inside" to samples.filter { it.label == "stone" && it.gap > ISOLATED },
                "cap next to a stone" to samples.filter { it.label == "cap" && it.gap <= ISOLATED },
            )
        for ((label, s) in groups) {
            println("== $label: ${s.size}")
            println("   inward  " + summary(s.mapNotNull { it.inward }) + "  none " + s.count { it.inward == null })
            println("   outward " + summary(s.mapNotNull { it.outward }) + "  none " + s.count { it.outward == null })
            println("   size    " + summary(s.map { it.size }))
        }
        println("isolated caps:")
        groups[0].second.forEach { println("   $it") }
    }

    /** The outermost row blob of each bar (bars split at the widest gap). */
    private fun ends(found: List<Dot>): List<Dot> {
        if (found.size < 4) return emptyList()
        val split = (1 until found.size).maxBy { found[it].x - found[it - 1].x }
        return listOf(found.first(), found[split - 1], found[split], found.last()).distinct()
    }

    private fun sample(
        frame: Frame,
        line: StoneLine.Line,
        pitch: Float,
        found: List<Dot>,
        e: Dot,
        label: String,
        where: String,
    ): Sample {
        val split = (1 until found.size).maxBy { found[it].x - found[it - 1].x }
        val bar = if (found.indexOf(e) < split) found.subList(0, split) else found.subList(split, found.size)
        val middle = (bar.first().x + bar.last().x) / 2
        val inwardDir = if (e.x < middle) 1 else -1
        val gap = found.filter { it !== e }.minOf { abs(it.x - e.x) } / pitch
        return Sample(
            label,
            rodStart(frame, line, pitch, e, inwardDir),
            rodStart(frame, line, pitch, e, -inwardDir),
            e.size / pitch,
            where,
            gap,
        )
    }

    /** Pitches from [e]'s centre to the first of 3 rod columns in a row going [dir], within 3 pitches. */
    private fun rodStart(
        frame: Frame,
        line: StoneLine.Line,
        pitch: Float,
        e: Dot,
        dir: Int,
    ): Float? {
        // Thin: a rod is 2-3 px, a dot several times that; dark this close above and below is a rod.
        val flank = max(3, (pitch * THIN_FLANK).roundToInt())
        var run = 0
        val limit = (3 * pitch).toInt()
        for (step in (e.size / 2).roundToInt() + 1..limit) {
            val x = (e.x + dir * step).roundToInt()
            if (x < 0 || x >= frame.width) return null
            val c = line.centerAt(x).roundToInt()
            if (c - flank < 0 || c + flank >= frame.height) return null
            val rod = (c - 1..c + 1).maxOf { frame.luma(x, it) }
            val dark = max(frame.luma(x, c - flank), frame.luma(x, c + flank))
            val on = rod >= DotReader.MIN_ROD_LUMA && rod - dark >= DotReader.MIN_ROD_CONTRAST
            run = if (on) run + 1 else 0
            if (run == 3) return abs(step - 2) / pitch
        }
        return null
    }

    private companion object {
        const val THIN_FLANK = 0.2f
        const val ISOLATED = 1.2f
    }

    private fun summary(v: List<Float>): String {
        if (v.isEmpty()) return "-"
        val s = v.sorted()

        fun q(p: Double) = s[((s.size - 1) * p).roundToInt()]
        return "min %.2f  p10 %.2f  median %.2f  p90 %.2f  max %.2f".format(s.first(), q(0.1), q(0.5), q(0.9), s.last())
    }
}
