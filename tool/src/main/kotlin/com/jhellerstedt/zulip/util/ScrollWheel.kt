package com.jhellerstedt.zulip.util

/**
 * What the Light Phone scroll wheel does.
 *
 * Brightness leaves the wheel to LightOS, which is what the phone does until a tool
 * takes the notches. Thread takes those notches and moves the list on screen.
 */
enum class ScrollWheelMode {
    Brightness,
    Thread,
    ;

    val storedValue: String
        get() = when (this) {
            Brightness -> "brightness"
            Thread -> "thread"
        }
}

fun scrollWheelMode(stored: String?): ScrollWheelMode = when (stored) {
    ScrollWheelMode.Thread.storedValue -> ScrollWheelMode.Thread
    else -> ScrollWheelMode.Brightness
}

/**
 * Thread mode takes the notch on the way down and on the way up. LightOS changes
 * brightness for a rotary key the tool does not take, including the key-up.
 */
fun takesWheelNotch(
    mode: ScrollWheelMode,
    keyCode: Int,
    scanCode: Int,
    deviceName: String?,
    namedUp: Int = 0,
    namedDown: Int = 0,
): Boolean {
    if (mode != ScrollWheelMode.Thread) return false
    return wheelTurn(keyCode, scanCode, deviceName, namedUp, namedDown) != null
}

enum class WheelTurn { Up, Down }

/**
 * Light Phone III wheel notches. 317 and 318 are the rotary key codes the keyboard
 * library reports. The scan codes are the fallback when the names are not installed,
 * and only from the wheel itself, so a Bluetooth keyboard cannot scroll.
 */
fun wheelTurn(
    keyCode: Int,
    scanCode: Int,
    deviceName: String?,
    namedUp: Int = 0,
    namedDown: Int = 0,
): WheelTurn? {
    if (namedUp != 0 && keyCode == namedUp) return WheelTurn.Up
    if (namedDown != 0 && keyCode == namedDown) return WheelTurn.Down
    if (keyCode == WHEEL_UP_KEY) return WheelTurn.Up
    if (keyCode == WHEEL_DOWN_KEY) return WheelTurn.Down
    if (deviceName == WHEEL_DEVICE && scanCode == WHEEL_SCAN_UP) return WheelTurn.Up
    if (deviceName == WHEEL_DEVICE && scanCode == WHEEL_SCAN_DOWN) return WheelTurn.Down
    return null
}

const val WHEEL_UP_KEY = 317
const val WHEEL_DOWN_KEY = 318
private const val WHEEL_DEVICE = "Pixart pat9126ja"
private const val WHEEL_SCAN_UP = 19
private const val WHEEL_SCAN_DOWN = 20
