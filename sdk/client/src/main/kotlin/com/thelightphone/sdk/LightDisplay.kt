package com.thelightphone.sdk

import android.app.Activity
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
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

private const val PHOTO_COLOR_TAG = "PhotoColor"
private const val DALTONIZER_ENABLED = "accessibility_display_daltonizer_enabled"
private const val DALTONIZER_MODE = "accessibility_display_daltonizer"

/**
 * LightOS pins the accessibility daltonizer to simulate-monochromacy, which is a
 * display-wide colour matrix. Photos turns that matrix off while a picture is up.
 * Window HDR color mode does not: the matrix sits on top of the window, so an enlarged
 * photo stays grey until this setting is cleared and put back afterwards.
 *
 * Writing it needs [android.Manifest.permission.WRITE_SECURE_SETTINGS]. Without that
 * grant the calls throw and the photo stays grey.
 */
fun SimpleLightScreen<*>.showPhotosInColor() {
    photoColorSession(activity).acquire()
}

fun SimpleLightScreen<*>.restorePhotoColor() {
    val session = photoColorSessions[activity] ?: return
    session.release()
    if (!session.holding) photoColorSessions.remove(activity)
}

private val photoColorSessions = WeakHashMap<Activity, PhotoColorSession>()

private fun photoColorSession(activity: ComponentActivity): PhotoColorSession =
    photoColorSessions.getOrPut(activity) { PhotoColorSession(activity) }

private class PhotoColorSession(
    private val activity: ComponentActivity,
) : DefaultLifecycleObserver {
    private var holders = 0
    private var savedMode: Int? = null
    private var paused = false
    private var denied = false

    val holding: Boolean get() = holders > 0

    fun acquire() {
        val first = holders == 0
        if (first) activity.lifecycle.addObserver(this)
        holders++
        if (first && !paused) lift()
    }

    fun release() {
        if (holders > 0) holders--
        if (holders > 0) return
        restore()
        activity.lifecycle.removeObserver(this)
    }

    override fun onPause(owner: LifecycleOwner) {
        paused = true
        restore()
    }

    override fun onResume(owner: LifecycleOwner) {
        paused = false
        if (holders > 0) lift()
    }

    private fun lift() {
        if (denied || savedMode != null) return
        val resolver = activity.contentResolver
        val enabled = runCatching {
            Settings.Secure.getInt(resolver, DALTONIZER_ENABLED, 0)
        }.getOrDefault(0)
        if (enabled != 1) return
        val mode = runCatching {
            Settings.Secure.getInt(resolver, DALTONIZER_MODE, 0)
        }.getOrDefault(0)
        try {
            Settings.Secure.putInt(resolver, DALTONIZER_ENABLED, 0)
            savedMode = mode
        } catch (e: SecurityException) {
            denied = true
            Log.w(
                PHOTO_COLOR_TAG,
                "WRITE_SECURE_SETTINGS is not granted; enlarged photos stay grey",
                e,
            )
        }
    }

    private fun restore() {
        val mode = savedMode ?: return
        val resolver = activity.contentResolver
        try {
            Settings.Secure.putInt(resolver, DALTONIZER_MODE, mode)
            Settings.Secure.putInt(resolver, DALTONIZER_ENABLED, 1)
            savedMode = null
        } catch (e: SecurityException) {
            Log.w(PHOTO_COLOR_TAG, "could not restore greyscale", e)
        }
    }
}
