package com.thelightphone.sdk

import android.content.pm.ActivityInfo
import android.view.InputDevice
import android.view.MotionEvent
import java.util.WeakHashMap

/**
 * One notch of the Light Phone wheel, delivered as a mouse-wheel tick so a Compose
 * list moves. A notch upward moves toward the top of the thread.
 */
fun SimpleLightScreen<*>.scrollNotch(up: Boolean) {
    val root = activity.window.decorView
    if (root.width == 0 || root.height == 0) return
    val direction = if (up) -1 else 1
    val now = android.os.SystemClock.uptimeMillis()
    val properties = MotionEvent.PointerProperties().apply {
        id = 0
        toolType = MotionEvent.TOOL_TYPE_MOUSE
    }
    val coords = MotionEvent.PointerCoords().apply {
        x = root.width / 2f
        y = root.height / 2f
        setAxisValue(MotionEvent.AXIS_VSCROLL, -direction * 2f)
    }
    val motion = MotionEvent.obtain(
        now,
        now,
        MotionEvent.ACTION_SCROLL,
        1,
        arrayOf(properties),
        arrayOf(coords),
        0,
        0,
        1f,
        1f,
        0,
        0,
        InputDevice.SOURCE_MOUSE,
        0,
    )
    try {
        root.dispatchGenericMotionEvent(motion)
    } finally {
        motion.recycle()
    }
}

private val savedColorMode = WeakHashMap<android.app.Activity, Int>()

/**
 * A full-screen photo otherwise refreshes as black and white. HDR color mode keeps
 * the picture's color while it is open, then the previous mode is put back.
 */
fun SimpleLightScreen<*>.showPhotosInColor() {
    val window = activity.window
    if (!savedColorMode.containsKey(activity)) {
        savedColorMode[activity] = window.colorMode
    }
    window.colorMode = ActivityInfo.COLOR_MODE_HDR
}

fun SimpleLightScreen<*>.restorePhotoColor() {
    val previous = savedColorMode.remove(activity) ?: return
    activity.window.colorMode = previous
}
