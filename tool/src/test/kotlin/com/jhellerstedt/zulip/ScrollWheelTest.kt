package com.jhellerstedt.zulip

import com.jhellerstedt.zulip.util.ScrollWheelMode
import com.jhellerstedt.zulip.util.WheelTurn
import com.jhellerstedt.zulip.util.scrollWheelMode
import com.jhellerstedt.zulip.util.wheelTurn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScrollWheelTest {
    @Test
    fun storedValueRoundTripsAndDefaultsToBrightness() {
        assertEquals(ScrollWheelMode.Brightness, scrollWheelMode(null))
        assertEquals(ScrollWheelMode.Brightness, scrollWheelMode("brightness"))
        assertEquals(ScrollWheelMode.Thread, scrollWheelMode("thread"))
        assertEquals("thread", ScrollWheelMode.Thread.storedValue)
    }

    @Test
    fun rotaryNotchesScrollAndVolumeKeysDoNot() {
        assertEquals(WheelTurn.Up, wheelTurn(317, 19, "Pixart pat9126ja"))
        assertEquals(WheelTurn.Down, wheelTurn(318, 20, "Pixart pat9126ja"))
        assertEquals(WheelTurn.Up, wheelTurn(46, 19, "Pixart pat9126ja", namedUp = 0, namedDown = 0))
        assertNull(wheelTurn(46, 19, "Some Keyboard", namedUp = 0, namedDown = 0))
        assertNull(wheelTurn(24, 115, "gpio-keys"))
        assertNull(wheelTurn(25, 114, "gpio-keys"))
        assertEquals(WheelTurn.Up, wheelTurn(400, 0, null, namedUp = 400, namedDown = 401))
    }
}
