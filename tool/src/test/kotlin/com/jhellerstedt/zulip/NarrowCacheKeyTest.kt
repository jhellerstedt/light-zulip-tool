package com.jhellerstedt.zulip

import com.jhellerstedt.zulip.store.EMPTY_TOPIC_FALLBACK_NAME
import com.jhellerstedt.zulip.store.Narrow
import com.jhellerstedt.zulip.store.cacheKey
import com.jhellerstedt.zulip.store.narrowFromCacheKey
import com.jhellerstedt.zulip.store.normalized
import com.jhellerstedt.zulip.store.unreadPersistenceKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NarrowCacheKeyTest {
    @Test
    fun cacheKeysRoundTrip() {
        val narrows = listOf(
            Narrow.Channel(4),
            Narrow.Topic(4, "release: mobile"),
            Narrow.Dm(listOf(9, 2, 9)),
        )

        narrows.forEach { narrow ->
            assertEquals(narrow.normalized(), narrowFromCacheKey(narrow.cacheKey()))
        }
    }

    @Test
    fun emptyTopicRoundTripsSeparatelyFromTheChannelNarrow() {
        val generalChat = Narrow.Topic(4, "")

        assertEquals(generalChat, narrowFromCacheKey(generalChat.cacheKey()))
        assertEquals(Narrow.Channel(4), narrowFromCacheKey(Narrow.Channel(4).cacheKey()))
    }

    @Test
    fun generalChatFallbackNormalizesAndClearsWithEmptyTopic() {
        assertEquals(Narrow.Topic(4, ""), Narrow.Topic(4, EMPTY_TOPIC_FALLBACK_NAME).normalized())
        val keys = Narrow.Topic(4, "").unreadPersistenceKeys()
        assertTrue(Narrow.Topic(4, "").cacheKey() in keys)
        assertTrue(Narrow.Channel(4).cacheKey() in keys)
        assertTrue("stream:4:$EMPTY_TOPIC_FALLBACK_NAME" in keys)
    }

    @Test
    fun malformedCacheKeysAreRejected() {
        listOf("", "stream:", "stream:not-an-id:topic", "stream-empty-topic:", "stream-empty-topic:nope", "dm:", "other:1").forEach { key ->
            assertNull(narrowFromCacheKey(key))
        }
    }
}
