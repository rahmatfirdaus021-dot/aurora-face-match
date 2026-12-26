package com.aurora.facematch

import android.app.Activity

class ScreenBrightnessGuard(private val activity: Activity) {
    private var previousBrightness: Float? = null

    fun boostToMax() {
        if (previousBrightness == null) {
            previousBrightness = activity.window.attributes.screenBrightness
        }
        val lp = activity.window.attributes
        lp.screenBrightness = 1.0f
        activity.window.attributes = lp
    }

    fun restore() {
        val prev = previousBrightness ?: return
        val lp = activity.window.attributes
        lp.screenBrightness = prev
        activity.window.attributes = lp
        previousBrightness = null
    }
}
