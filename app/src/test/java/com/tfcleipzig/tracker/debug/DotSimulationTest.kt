package com.tfcleipzig.tracker.debug

import com.tfcleipzig.tracker.detection.DotReader
import com.tfcleipzig.tracker.detection.Frame
import com.tfcleipzig.tracker.detection.TableEndReader
import com.tfcleipzig.tracker.reference.TestFrames
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.random.Random

/**
 * Offline simulation of [DotReader] on every labelled recorded frame and the stills: the frames as
 * recorded, then perturbed (one row dot dropped, a stray dot added, light, colour, noise).
 * Counted per counter (goals, sets, timeouts): correct / unread / wrong.
 *
 * ```
 * SIM=1 ./gradlew :app:testDebugUnitTest --tests '*DotSimulationTest*' --rerun
 * ```
 * Report in `build/reports/dot-simulation.txt`.
 */
class DotSimulationTest {
    private class Tally {
        var frames = 0
        var correct = 0
        var unread = 0
        var wrong = 0
        var framesAllRead = 0
        var framesWrong = 0

        fun add(
            want: List<Int?>,
            got: TableEndReader.Reading,
        ) {
            frames++
            val g = listOf(got.goals, got.sets, got.timeouts)
            var w = 0
            var c = 0
            for (i in 0..2) {
                val t = want[i] ?: continue
                when (g[i]) {
                    null -> unread++
                    t -> c++.also { correct++ }
                    else -> w++.also { wrong++ }
                }
            }
            if (w > 0) framesWrong++
            if (w == 0 && want.indices.all { want[it] == null || g[it] == want[it] }) framesAllRead++
        }

        override fun toString() =
            "%6d frames %6d/%-6d fully read (%5.1f%%)  counters: %6d ok %6d unread %4d WRONG (frames wrong %d)".format(
                frames,
                framesAllRead,
                frames,
                if (frames == 0) 0.0 else 100.0 * framesAllRead / frames,
                correct,
                unread,
                wrong,
                framesWrong,
            )
    }

    private companion object {
        val ZOOMS = listOf(0.7f, 0.85f, 0.93f, 1.07f, 1.15f, 1.3f)
    }

    private class Sample(
        val name: String,
        val frame: Frame,
        val want: List<Int?>,
    )

    @Test
    fun simulate() {
        assumeTrue("set SIM=1", System.getenv("SIM") != null)
        val samples = recordedSamples() + stillSamples()
        assumeTrue("no samples", samples.isNotEmpty())
        val reader = DotReader()
        val tallies = linkedMapOf<String, Tally>()
        val problems = linkedMapOf<String, MutableMap<String, Int>>()
        val wrongs = mutableListOf<String>()
        val perState = sortedMapOf<String, IntArray>()

        fun outcome(
            want: Any,
            got: Any?,
        ) = when (got) {
            null -> 1
            want -> 0
            else -> 2
        }

        fun run(
            sim: String,
            s: Sample,
            r: TableEndReader.Reading,
            detail: String = "",
        ) {
            tallies.getOrPut(sim) { Tally() }.add(s.want, r)
            if ("/" in sim) tallies.getOrPut("all " + sim.replace(Regex("/\\w+"), "")) { Tally() }.add(s.want, r)
            val p = problems.getOrPut(sim) { mutableMapOf() }
            for (x in r.problems) p.merge(x.replace(Regex("[0-9.,]+"), "#"), 1, Int::plus)
            val g = listOf(r.goals, r.sets, r.timeouts)
            if (s.want.indices.any { s.want[it] != null && g[it] != null && g[it] != s.want[it] }) {
                wrongs += "$sim  ${s.name}  want ${s.want}  got $g $detail ${r.problems}"
            }
        }

        for (s in samples) {
            val rnd = Random(s.name.hashCode())
            val kind = if (s.name.startsWith("still")) "stills" else "recorded"
            val dots = reader.dots(s.frame)
            val base = reader.read(s.frame, dots)
            run("$kind: as recorded", s, base)
            if (kind == "recorded") {
                // Per bar state: a bar reads on its own, so goals and (sets, timeouts) separately.
                val g = s.want[0]
                if (g != null) perState.getOrPut("goals $g") { IntArray(3) }[outcome(g, base.goals)]++
                val st = s.want[1]?.let { a -> s.want[2]?.let { b -> a to b } }
                if (st != null) {
                    val got = if (base.sets == null || base.timeouts == null) null else base.sets to base.timeouts
                    perState.getOrPut("sets ${st.first} timeouts ${st.second}") { IntArray(3) }[outcome(st, got)]++
                }
            }
            // Perturbations split by how the frame read unchanged: "clean" read fully and right.
            val clean = listOf(base.goals, base.sets, base.timeouts) == s.want
            val src = "$kind/" + if (clean) "clean" else "unread"
            val row = reader.row(dots)?.second.orEmpty()
            for (d in row) run("$src: drop one row dot", s, reader.read(s.frame, dots - d), "drop %.0f".format(d.x))
            if (row.size >= 2) {
                val line = reader.row(dots)!!.first
                val size = row.map { it.size }.sorted()[row.size / 2]
                repeat(4) {
                    val x = row.first().x + rnd.nextFloat() * (row.last().x - row.first().x)
                    val y = line.y0 + line.slope * x
                    run("$src: stray dot on row", s, reader.read(s.frame, dots + DotReader.Dot(x, y, size)), "stray %.0f".format(x))
                }
                repeat(2) {
                    val x = row.first().x - (0.5f + rnd.nextFloat() * 3f) * line.stoneSize
                    run(
                        "$src: stray dot left of row",
                        s,
                        reader.read(s.frame, dots + DotReader.Dot(x, line.y0 + line.slope * x, size)),
                        "stray %.0f".format(x),
                    )
                }
                repeat(2) {
                    val x = row.last().x + (0.5f + rnd.nextFloat() * 3f) * line.stoneSize
                    run(
                        "$src: stray dot right of row",
                        s,
                        reader.read(s.frame, dots + DotReader.Dot(x, line.y0 + line.slope * x, size)),
                        "stray %.0f".format(x),
                    )
                }
            }
            for ((name, f) in pixelVariants(s.frame, rnd)) run("$src: $name", s, reader.read(f))
            for (k in ZOOMS) run("$src: zoom x%.2f".format(k), s, reader.read(zoomed(s.frame, k)))
        }

        val report =
            buildString {
                appendLine(
                    "${samples.size} samples (${samples.count { !it.name.startsWith("still") }} recorded, ${samples.count {
                        it.name.startsWith("still")
                    }} stills)",
                )
                for ((k, t) in tallies.toSortedMap()) {
                    appendLine("%-34s %s".format(k, t))
                    val p =
                        problems[k]
                            .orEmpty()
                            .entries
                            .sortedByDescending { it.value }
                            .take(5)
                    if (p.isNotEmpty()) appendLine("%-34s   problems: %s".format("", p.joinToString { "${it.key} ${it.value}" }))
                }
                appendLine()
                appendLine("recorded, as recorded, per bar state: frames, read, unread, wrong")
                for ((k, v) in perState) appendLine("  %-24s %5d %5d %5d %3d".format(k, v.sum(), v[0], v[1], v[2]))
                appendLine()
                appendLine("wrong reads (${wrongs.size}):")
                wrongs.take(200).forEach { appendLine("  $it") }
            }
        println(report)
        File("build/reports/dot-simulation.txt").writeText(report)
    }

    private fun recordedSamples(): List<Sample> {
        val root = File("../recordings")
        return root
            .walkTopDown()
            .filter { it.name == Recording.META }
            .map { it.parentFile }
            .sortedBy { it.path }
            .flatMap { session ->
                val meta = Recording.json.decodeFromString<Recording.Meta>(File(session, Recording.META).readText())
                File(session, Recording.RECORDS)
                    .readLines()
                    .filter { it.isNotBlank() }
                    .mapNotNull { runCatching { Recording.json.decodeFromString<Recording.Record>(it) }.getOrNull() }
                    .filter { it.truth != null && !it.handInView && it.mode == "" }
                    .mapNotNull { r ->
                        val file = r.frame?.let { File(session, it) }?.takeIf { it.exists() } ?: return@mapNotNull null
                        val t = r.truth!!
                        Sample(
                            "${session.relativeTo(root).path} n=${r.n}",
                            Recording.unpack(file.readBytes(), meta.width, meta.height),
                            listOf(t.goals, t.sets, t.timeouts),
                        )
                    }
            }.toList()
    }

    private fun stillSamples(): List<Sample> {
        val name = Regex(""".* - score (\d+) - timeout (\d+) - set (\d+)\.jpg""")
        return TestFrames.TESTDATA
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.startsWith("stills") }
            .flatMap { it.listFiles().orEmpty().toList() }
            .sortedBy { it.path }
            .mapNotNull { f ->
                val m = name.matchEntire(f.name) ?: return@mapNotNull null
                val (g, t, s) = m.destructured
                val img = ImageIO.read(f)
                val frame =
                    if (img.width == TestFrames.WIDTH &&
                        img.height == TestFrames.HEIGHT
                    ) {
                        TestFrames.frame(img)
                    } else {
                        TestFrames.frame(TestFrames.scaled(f))
                    }
                Sample("still ${f.name}", frame, listOf(g.toInt(), s.toInt(), t.toInt()))
            }
    }

    /**
     * The frame as at [k] times the zoom: scaled about its centre, bilinear. Zoomed out, what the
     * recording didn't see is dark floor.
     */
    private fun zoomed(
        f: Frame,
        k: Float,
    ): Frame {
        fun plane(
            w: Int,
            h: Int,
            fill: Int,
            at: (Int, Int) -> Int,
        ): ByteArray {
            val out = ByteArray(w * h)
            for (y in 0 until h) {
                val sy = (h - 1) / 2f + (y - (h - 1) / 2f) / k
                for (x in 0 until w) {
                    val sx = (w - 1) / 2f + (x - (w - 1) / 2f) / k
                    val v =
                        if (sx < 0 || sy < 0 || sx > w - 1 || sy > h - 1) {
                            fill
                        } else {
                            val x0 = sx.toInt().coerceAtMost(w - 2)
                            val y0 = sy.toInt().coerceAtMost(h - 2)
                            val fx = sx - x0
                            val fy = sy - y0
                            val top = at(x0, y0) * (1 - fx) + at(x0 + 1, y0) * fx
                            val bottom = at(x0, y0 + 1) * (1 - fx) + at(x0 + 1, y0 + 1) * fx
                            (top * (1 - fy) + bottom * fy + 0.5f).toInt()
                        }
                    out[y * w + x] = v.toByte()
                }
            }
            return out
        }
        val cw = f.width / 2
        val ch = f.height / 2
        return Frame(
            f.width,
            f.height,
            plane(f.width, f.height, 30, f::luma),
            f.width,
            plane(cw, ch, 128, f::u),
            plane(cw, ch, 128, f::v),
            cw,
            1,
        )
    }

    /** Light, white balance and sensor noise, applied to the planes directly. */
    private fun pixelVariants(
        f: Frame,
        rnd: Random,
    ): List<Pair<String, Frame>> {
        fun map(
            yf: (Int) -> Int = { it },
            uf: (Int) -> Int = { it },
            vf: (Int) -> Int = { it },
        ) = Frame(
            f.width,
            f.height,
            ByteArray(f.y.size) { yf(f.y[it].toInt() and 0xff).coerceIn(0, 255).toByte() },
            f.yRowStride,
            ByteArray(f.u.size) { uf(f.u[it].toInt() and 0xff).coerceIn(0, 255).toByte() },
            ByteArray(f.v.size) { vf(f.v[it].toInt() and 0xff).coerceIn(0, 255).toByte() },
            f.uvRowStride,
            f.uvPixelStride,
        )
        return listOf(
            "luma x0.8" to map(yf = { (it * 0.8).toInt() }),
            "luma x0.65" to map(yf = { (it * 0.65).toInt() }),
            "luma x1.15" to map(yf = { (it * 1.15).toInt() }),
            "luma x1.3" to map(yf = { (it * 1.3).toInt() }),
            "U -8 (yellower)" to map(uf = { it - 8 }),
            "U +8 (bluer)" to map(uf = { it + 8 }),
            "V +8 (redder)" to map(vf = { it + 8 }),
            "V -8 (greener)" to map(vf = { it - 8 }),
            "chroma x0.7 (washed)" to map(uf = { 128 + ((it - 128) * 0.7).toInt() }, vf = { 128 + ((it - 128) * 0.7).toInt() }),
            "noise sd 6" to
                map(yf = { it + (rnd.nextDouble() * 2 - 1 + rnd.nextDouble() * 2 - 1 + rnd.nextDouble() * 2 - 1).times(6).toInt() }),
        )
    }
}
