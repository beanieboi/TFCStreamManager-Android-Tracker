package com.tfcleipzig.tracker.settings

import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import com.tfcleipzig.tracker.calibration.Calibrator
import com.tfcleipzig.tracker.calibration.ExposureTracker
import com.tfcleipzig.tracker.camera.CameraPipeline
import com.tfcleipzig.tracker.detection.EndVote
import com.tfcleipzig.tracker.detection.Rotation
import com.tfcleipzig.tracker.detection.Side

/**
 * Per-phone setup, kept across restarts: which team's score the phone's table end shows, and the
 * camera zoom, exposure and frame rotation that read the counters best. The end is detected ([EndVote]); zoom and
 * exposure are found by calibration ([com.tfcleipzig.tracker.calibration.Calibrator]) and can be
 * nudged by hand.
 *
 * Set on the phone (HUD buttons) or over adb, e.g.
 * ```
 * adb shell am start -n com.tfcleipzig.tracker/.MainActivity --es side away --ef zoom 2.3
 * ```
 */
class TrackerSettings(
    context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The team whose score this end's goal bar counts. */
    var side: Side
        get() = prefs.getString(KEY_SIDE, null)?.let { runCatching { Side.valueOf(it) }.getOrNull() } ?: Side.HOME
        set(value) = prefs.edit { putString(KEY_SIDE, value.name) }

    /**
     * Manual exposure (exposure time and ISO) from calibration, kept up to date as the light
     * changes ([com.tfcleipzig.tracker.calibration.ExposureTracker]).
     */
    var exposure: ExposureTracker.Exposure
        get() =
            ExposureTracker.Exposure(
                prefs.getLong(KEY_EXPOSURE_NS, Calibrator.DEFAULT_EXPOSURE.exposureNs),
                prefs.getInt(KEY_ISO, Calibrator.DEFAULT_EXPOSURE.iso),
            )
        set(value) = prefs.edit { putLong(KEY_EXPOSURE_NS, value.exposureNs).putInt(KEY_ISO, value.iso) }

    /** How bright the stones were at calibration: what the exposure is kept at. */
    var stoneLuma: Float
        get() = prefs.getFloat(KEY_STONE_LUMA, Calibrator.TARGET_LUMA)
        set(value) = prefs.edit { putFloat(KEY_STONE_LUMA, value) }

    /** A calibration finished with these [zoom] and [exposure]; without one, the app calibrates on start. */
    var calibrated: Boolean
        get() = prefs.getBoolean(KEY_CALIBRATED, false)
        set(value) = prefs.edit { putBoolean(KEY_CALIBRATED, value) }

    /** How the phone hangs: the turn that puts the counters upright. Found by calibration only. */
    var rotation: Rotation
        get() = prefs.getString(KEY_ROTATION, null)?.let { runCatching { Rotation.valueOf(it) }.getOrNull() } ?: Rotation.R0
        set(value) = prefs.edit { putString(KEY_ROTATION, value.name) }

    /**
     * The phone isn't at its table (at home, on the bench): no calibration and no exposure
     * tracking, so what it sees can't change the saved settings. Set from the debug page or with
     * the `hold` extra.
     */
    var hold: Boolean
        get() = prefs.getBoolean(KEY_HOLD, false)
        set(value) = prefs.edit { putBoolean(KEY_HOLD, value) }

    /** Requested zoom; the camera clamps it to its range. */
    var zoom: Float
        get() = prefs.getFloat(KEY_ZOOM, CameraPipeline.DEFAULT_ZOOM)
        set(value) = prefs.edit { putFloat(KEY_ZOOM, value) }

    /** Requested frame width; the camera picks its nearest 4:3 size (see CameraPipeline.setFrameWidth). */
    var frameWidth: Int
        get() = prefs.getInt(KEY_FRAME_WIDTH, CameraPipeline.ANALYSIS_SIZE.width)
        set(value) = prefs.edit { putInt(KEY_FRAME_WIDTH, value) }

    /** How far guided recording got through its combinations. */
    var collectStep: Int
        get() = prefs.getInt(KEY_COLLECT_STEP, 0)
        set(value) = prefs.edit { putInt(KEY_COLLECT_STEP, value) }

    /** Fixed lens position in diopters; null until focused once (autofocus). */
    var lensDiopters: Float?
        get() = prefs.getFloat(KEY_LENS, -1f).takeIf { it >= 0f }
        set(value) = prefs.edit { putFloat(KEY_LENS, value ?: -1f) }

    /** Noise reduction and sharpening, by name (see CameraPipeline.NOISE_MODES, EDGE_MODES). */
    var noise: String
        get() = prefs.getString(KEY_NOISE, null) ?: CameraPipeline.DEFAULT_PROCESSING
        set(value) = prefs.edit { putString(KEY_NOISE, value) }

    var edge: String
        get() = prefs.getString(KEY_EDGE, null) ?: CameraPipeline.DEFAULT_PROCESSING
        set(value) = prefs.edit { putString(KEY_EDGE, value) }

    /**
     * Takes `side` (home/away) and `zoom` (float) extras from [intent], removing them.
     * Returns what was applied, for logs; unknown values are ignored.
     */
    fun apply(intent: Intent): List<String> {
        val applied = mutableListOf<String>()
        intent.getStringExtra(KEY_SIDE)?.let { v ->
            Side.entries.firstOrNull { it.name.equals(v, ignoreCase = true) }?.let {
                side = it
                applied += "side $it"
            }
        }
        if (intent.hasExtra(KEY_ZOOM)) {
            val v = intent.getFloatExtra(KEY_ZOOM, Float.NaN)
            if (v.isFinite() && v > 0f) {
                zoom = v
                applied += "zoom $v"
            }
        }
        listOf(KEY_SIDE, KEY_ZOOM).forEach(intent::removeExtra)
        return applied
    }

    private companion object {
        const val PREFS = "tracker"

        // "end" (A/B) was a setting before it was detected; old values are ignored.
        const val KEY_SIDE = "side"
        const val KEY_ZOOM = "zoom"

        // "exposure" was an exposure compensation index before exposure went manual; ignored.
        const val KEY_EXPOSURE_NS = "exposure_ns"
        const val KEY_ISO = "iso"
        const val KEY_STONE_LUMA = "stone_luma"
        const val KEY_CALIBRATED = "calibrated"
        const val KEY_ROTATION = "rotation"
        const val KEY_HOLD = "hold"
        const val KEY_FRAME_WIDTH = "frame_width"
        const val KEY_NOISE = "noise"
        const val KEY_LENS = "lens_diopters"

        // "collect_step" counted through all 96 combinations before the targeted plan; ignored.
        const val KEY_COLLECT_STEP = "collect_plan_step"
        const val KEY_EDGE = "edge"
    }
}
