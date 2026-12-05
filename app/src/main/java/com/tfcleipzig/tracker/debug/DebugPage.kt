package com.tfcleipzig.tracker.debug

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import com.tfcleipzig.tracker.calibration.Calibrator
import com.tfcleipzig.tracker.calibration.Guide
import com.tfcleipzig.tracker.debug.DebugServer.Request
import com.tfcleipzig.tracker.debug.DebugServer.Response
import com.tfcleipzig.tracker.detection.TableEnd
import com.tfcleipzig.tracker.detection.TableEndReader
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream

/**
 * The debug page (`assets/debug.html`) and what it calls, on [DebugServer]: live picture, the
 * reading, truth entry, recording, camera sweep, calibration. See docs/on-site-debugging.md.
 */
class DebugPage(
    private val context: Context,
    private val recorder: Recorder,
    private val host: Host,
) {
    /** What the page shows and does in the app; the actions are called on a server thread. */
    interface Host {
        val reading: TableEndReader.Reading?
        val end: TableEnd?
        val fps: Float
        val zoom: Float?
        val exposure: Int?
        val exposureLocked: Boolean
        val mode: String
        val calibration: String

        /** Degrees the frames are turned clockwise before reading. */
        val rotation: Int

        /** Last score sync with the server. */
        val sync: String

        /** The team this end's goal bar counts for: "home" or "away". */
        val side: String

        fun side(name: String)

        /** Frame size in use, e.g. "640x480"; null while the camera is closed. */
        val resolution: String?

        /** Frame sizes the camera offers, e.g. "1280x960". */
        val resolutions: List<String>

        /** Frames at the size nearest [width]; kept. */
        fun resolution(width: Int)

        /** Noise reduction and sharpening in use, and the levels offered, by name; kept. */
        val noise: String
        val noises: List<String>
        val edge: String
        val edges: List<String>

        fun processing(
            noise: String?,
            edge: String?,
        )

        val sweeping: Boolean

        /** Manual sensor exposure, e.g. "8000 us iso 100"; null when auto. */
        val manual: String?

        fun calibrate()

        /** The exposure in use and the stones' brightness against its target. */
        val exposureInfo: String

        /** Last focus on the counters: "auto", "focusing", "on counters", ... */
        val focus: String

        /** Manual exposure at [exposureNs] and [iso]; [exposureNs] 0 goes back to auto. */
        fun manual(
            exposureNs: Long,
            iso: Int,
        )

        /** Calibration and exposure tracking held (phone not at its table). */
        val hold: Boolean

        fun hold(on: Boolean)

        /** Focus on the counters at the next reading that finds them, or on ([x], [y]) of the camera frame, [size] wide. */
        fun focus(
            x: Float?,
            y: Float?,
            size: Float?,
        )

        /** Nearest lens position in diopters (the slider's range). */
        val lensRange: Float

        /** Lens fixed at [diopters] by hand, kept; null: autofocus until the next focus on the counters. */
        fun lens(diopters: Float?)

        /** Zoom by hand; kept as the phone's zoom. */
        fun zoom(ratio: Float)

        fun sweep(on: Boolean)

        /** Guided calibration, running or done; null when none. */
        val guide: Guide?

        /** start, set (the stones are set), skip, stop. */
        fun guide(action: String)

        /** Guided recording, running; null when none. */
        val collector: Collector?

        /** start, set (the stones are set), skip, stop. */
        fun collect(action: String)

        /** A full-size JPEG from the camera's photo path; null if there is none. Blocking. */
        fun photo(): ByteArray?
    }

    fun handle(request: Request): Response {
        if (request.method == "POST") return post(request)
        return when (request.path) {
            "/", "/index.html" -> Response(200, "text/html; charset=utf-8", context.assets.open("debug.html").use { it.readBytes() })
            "/state" -> Response.json(state())
            "/frame.jpg" -> frame()
            "/photo.jpg" -> host.photo()?.let { Response(200, "image/jpeg", it) } ?: Response.text("no photo", status = 503)
            else -> Response.notFound
        }
    }

    private fun post(request: Request): Response {
        val p = request.params
        when (request.path) {
            "/truth" -> {
                var t = recorder.truth ?: Recording.Truth()
                p["goals"]?.let { t = t.copy(goals = it.toIntOrNull()) }
                p["sets"]?.let { t = t.copy(sets = it.toIntOrNull()) }
                p["timeouts"]?.let { t = t.copy(timeouts = it.toIntOrNull()) }
                recorder.truth = t
                // Entering what the stones show now means the hands are off them.
                recorder.handInView = false
            }
            "/hand" -> recorder.handInView = p["on"] == "1"
            "/record" -> if (p["on"] == "1") recorder.start() else recorder.stop()
            "/mark" -> p["text"]?.takeIf { it.isNotBlank() }?.let { recorder.mark(it) }
            "/calibrate" -> host.calibrate()
            "/sweep" -> host.sweep(p["on"] == "1")
            "/manual" -> host.manual(p["ns"]?.toLongOrNull() ?: 0L, p["iso"]?.toIntOrNull() ?: 100)
            "/hold" -> host.hold(p["on"] == "1")
            "/focus" -> host.focus(p["x"]?.toFloatOrNull(), p["y"]?.toFloatOrNull(), p["size"]?.toFloatOrNull())
            "/zoom" -> p["ratio"]?.toFloatOrNull()?.let(host::zoom)
            "/lens" -> host.lens(p["d"]?.toFloatOrNull())
            "/guide" -> p["do"]?.let(host::guide)
            "/collect" -> p["do"]?.let(host::collect)
            "/side" -> p["v"]?.let(host::side)
            "/resolution" -> p["w"]?.toIntOrNull()?.let(host::resolution)
            "/processing" -> host.processing(p["noise"], p["edge"])
            else -> return Response.notFound
        }
        return Response.json(state())
    }

    private fun state(): String {
        val r = host.reading
        val t = recorder.truth
        return buildJsonObject {
            putJsonObject("reading") {
                put("goals", r?.goals)
                put("sets", r?.sets)
                put("timeouts", r?.timeouts)
                put("end", r?.end?.name)
                put("endScore", r?.endScore ?: 0f)
                put("confidence", r?.confidence ?: 0f)
                putJsonArray("problems") { r?.problems?.forEach { add(JsonPrimitive(it)) } }
            }
            putJsonObject("truth") {
                put("goals", t?.goals)
                put("sets", t?.sets)
                put("timeouts", t?.timeouts)
            }
            put("hand", recorder.handInView)
            put("end", host.end?.name)
            put("fps", host.fps)
            put("zoom", host.zoom?.let { "%.2f".format(java.util.Locale.ROOT, it) })
            put("exposure", host.exposure)
            put("locked", host.exposureLocked)
            put("mode", host.mode)
            put("calibration", host.calibration)
            put("rotation", host.rotation)
            put("sync", host.sync)
            put("side", host.side)
            put("resolution", host.resolution)
            putJsonArray("resolutions") { host.resolutions.forEach { add(JsonPrimitive(it)) } }
            put("noise", host.noise)
            putJsonArray("noises") { host.noises.forEach { add(JsonPrimitive(it)) } }
            put("edge", host.edge)
            putJsonArray("edges") { host.edges.forEach { add(JsonPrimitive(it)) } }
            put("manual", host.manual)
            put("exposureInfo", host.exposureInfo)
            put("focus", host.focus)
            put("lensRange", host.lensRange)
            host.guide?.let { g -> put("guide", guideJson(g)) }
            host.collector?.let { c -> put("collect", collectJson(c)) }
            put("hold", host.hold)
            put("sweep", host.sweeping)
            put("recording", recorder.recording)
            put("session", recorder.session?.name)
            put("frames", recorder.frames)
            put("rawFrames", recorder.rawFrames)
            put("skipped", recorder.skipped)
        }.toString()
    }

    private fun collectJson(c: Collector) =
        buildJsonObject {
            put("phase", c.phase.name.lowercase())
            put("step", c.step % c.positions.size)
            put("steps", c.positions.size)
            put("kept", c.kept)
            put("frames", c.frames)
            put("right", c.right)
            put("unread", c.unread)
            put("wrong", c.wrong)
            putJsonObject("target") {
                put("goals", c.position.goals)
                put("sets", c.position.sets)
                put("timeouts", c.position.timeouts)
                put("hint", c.position.style.hint)
            }
        }

    private fun guideJson(g: Guide) =
        buildJsonObject {
            put("phase", g.phase.name.lowercase())
            put("step", g.step)
            put("steps", g.positions.size)
            put("tried", g.tried)
            put("candidates", g.candidates.size)
            putJsonObject("target") {
                put("goals", g.position.goals)
                put("sets", g.position.sets)
                put("timeouts", g.position.timeouts)
            }
            putJsonArray("scores") {
                g.scores().take(SCORES_SHOWN).forEach { s ->
                    add(
                        buildJsonObject {
                            put(
                                "setting",
                                "%s, %s/%s".format(Calibrator.describe(s.candidate.exposure), s.candidate.noise, s.candidate.edge),
                            )
                            put("right", s.right)
                            put("wrong", s.wrong)
                            put("total", s.total)
                            put("confidence", s.confidence)
                        },
                    )
                }
            }
        }

    private fun frame(): Response {
        val (packed, w, h) = recorder.latest ?: return Response.text("no frame yet", status = 503)
        val out = ByteArrayOutputStream()
        YuvImage(Recording.nv21(packed, w, h), ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), JPEG_QUALITY, out)
        return Response(200, "image/jpeg", out.toByteArray())
    }

    private companion object {
        const val JPEG_QUALITY = 95
        const val SCORES_SHOWN = 5
    }
}
