package com.jhellerstedt.zulip

import com.jhellerstedt.zulip.data.MessageImageCache
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours

class MessageImageCacheTest {
    @Test
    fun recentImageIsReusedAndAnOlderOneIsDropped() {
        val dir = File.createTempFile("images", "").apply {
            delete()
            mkdirs()
        }
        var now = 1_000_000L
        val cache = MessageImageCache(dir, nowMillis = { now })
        val url = "https://chat.example.com/user_uploads/2/ab/shot.jpg"
        cache.write(url, byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), cache.read(url))

        now += 2.hours.inWholeMilliseconds + 1
        assertNull(cache.read(url))
    }
}
