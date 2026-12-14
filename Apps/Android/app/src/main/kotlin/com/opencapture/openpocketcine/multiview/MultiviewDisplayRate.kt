package com.opencapture.openpocketcine.multiview

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.util.Log
import kotlin.math.abs

/**
 * sony-build: Multiview asks the panel for 50 Hz where it offers it. The camera streams run at 25 fps:
 * at 120 Hz each frame lands on every 4.8th vsync (uneven 5/4 cadence, visible as small hitches) and
 * the four TextureViews make the UI compose and render up to 120 frames a second. At 50 Hz every
 * frame sits on every second vsync and the UI work drops by more than half. Restored on leave.
 */
internal object MultiviewDisplayRate {
    private const val TAG = "MultiviewRate"
    private var saved: Pair<Int, Float>? = null

    fun activityOf(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    fun apply(activity: Activity, hz: Float = 50f) {
        runCatching {
            val window = activity.window
            @Suppress("DEPRECATION")
            val display = (if (Build.VERSION.SDK_INT >= 30) activity.display else window.windowManager.defaultDisplay) ?: return
            val current = display.mode
            val mode = display.supportedModes
                .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
                .minByOrNull { abs(it.refreshRate - hz) }
                ?.takeIf { abs(it.refreshRate - hz) < 1f } ?: return
            val lp = window.attributes
            if (saved == null) saved = lp.preferredDisplayModeId to lp.preferredRefreshRate
            lp.preferredDisplayModeId = mode.modeId
            lp.preferredRefreshRate = mode.refreshRate
            window.attributes = lp
            Log.i(TAG, "multiview: display ${mode.refreshRate} Hz (mode ${mode.modeId}, was ${current.refreshRate} Hz)")
        }
    }

    fun restore(activity: Activity) {
        val (id, rate) = saved ?: return
        saved = null
        runCatching {
            val lp = activity.window.attributes
            lp.preferredDisplayModeId = id
            lp.preferredRefreshRate = rate
            activity.window.attributes = lp
        }
    }
}
