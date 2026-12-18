package com.jhellerstedt.zulip.ui

import com.jhellerstedt.zulip.util.ScrollWheelMode

/** The choice from the top-level settings menu. Brightness until the user picks otherwise. */
object ScrollWheelController {
    @Volatile
    var mode: ScrollWheelMode = ScrollWheelMode.Brightness
}
