package com.jhellerstedt.zulip.ui

import android.view.KeyEvent
import com.jhellerstedt.zulip.store.GlobalStore
import com.jhellerstedt.zulip.util.ScrollWheelMode
import com.jhellerstedt.zulip.util.WheelTurn
import com.jhellerstedt.zulip.util.wheelTurn
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.scrollNotch

abstract class ZulipViewModel<T>(
    private val pauseEventSync: () -> Unit = {},
    private val resumeEventSync: () -> Unit = {},
) : LightViewModel<T>() {
    constructor(globalStore: GlobalStore) : this(
        pauseEventSync = globalStore::pauseEventSync,
        resumeEventSync = globalStore::resumeEventSync,
    )

    private var shownScreen: SimpleLightScreen<T>? = null

    override fun onAppPause() {
        pauseEventSync()
    }

    override fun onScreenShow(screen: SimpleLightScreen<T>) {
        shownScreen = screen
        resumeEventSync()
    }

    override fun onScreenHide(screen: SimpleLightScreen<T>) {
        if (shownScreen == screen) shownScreen = null
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (ScrollWheelController.mode != ScrollWheelMode.Thread) return false
        val turn = wheelTurn(
            keyCode = keyCode,
            scanCode = event.scanCode,
            deviceName = event.device?.name,
            namedUp = KeyEvent.keyCodeFromString("KEYCODE_WHEEL_CCW"),
            namedDown = KeyEvent.keyCodeFromString("KEYCODE_WHEEL_CW"),
        ) ?: return false
        shownScreen?.scrollNotch(up = turn == WheelTurn.Up)
        return true
    }
}
