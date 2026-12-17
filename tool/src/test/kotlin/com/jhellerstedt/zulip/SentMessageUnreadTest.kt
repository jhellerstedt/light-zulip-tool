package com.jhellerstedt.zulip

import com.jhellerstedt.zulip.api.ZulipClient
import com.jhellerstedt.zulip.api.models.ZulipEvent
import com.jhellerstedt.zulip.api.models.ZulipMessage
import com.jhellerstedt.zulip.api.models.ZulipStream
import com.jhellerstedt.zulip.api.models.RegisterQueueResponse
import com.jhellerstedt.zulip.api.routes.messageFormParams
import com.jhellerstedt.zulip.data.StoredZulipAccount
import com.jhellerstedt.zulip.store.Narrow
import com.jhellerstedt.zulip.store.ZulipStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SentMessageUnreadTest {
    @Test
    fun sendFormMarksReadBySender() {
        val params = messageFormParams(Narrow.Topic(4, "general"), "hello")
        assertEquals("true", params["read_by_sender"])
    }

    @Test
    fun ownMessageEventDoesNotCountAsUnreadEvenWithoutFlags() {
        val store = store(ownUserId = 7)
        try {
            store.applyRegisterResponse(
                RegisterQueueResponse(
                    result = "success",
                    queueId = "q",
                    subscriptions = listOf(ZulipStream("general", 4)),
                ),
            )
            store.handleEvent(
                ZulipEvent(
                    type = "message",
                    id = 1,
                    message = ZulipMessage(
                        id = 50,
                        type = "stream",
                        content = "from me",
                        streamId = 4,
                        topic = "general",
                        senderId = 7,
                        flags = emptyList(),
                    ),
                ),
            )
            assertTrue(store.unreadCounts.value.isEmpty())
            assertEquals(
                0,
                store.projectedConversationForEvent(
                    ZulipEvent(
                        type = "message",
                        message = ZulipMessage(
                            id = 51,
                            type = "stream",
                            content = "also me",
                            streamId = 4,
                            topic = "general",
                            senderId = 7,
                        ),
                    ),
                )?.unreadCount,
            )
        } finally {
            store.client.close()
        }
    }

    @Test
    fun eventLevelReadFlagPreventsUnreadEvenForOthers() {
        val store = store(ownUserId = 7)
        try {
            store.applyRegisterResponse(
                RegisterQueueResponse(
                    result = "success",
                    queueId = "q",
                    subscriptions = listOf(ZulipStream("general", 4)),
                ),
            )
            store.handleEvent(
                ZulipEvent(
                    type = "message",
                    id = 2,
                    flags = listOf("read"),
                    message = ZulipMessage(
                        id = 60,
                        type = "stream",
                        content = "already read for me",
                        streamId = 4,
                        topic = "general",
                        senderId = 3,
                        flags = emptyList(),
                    ),
                ),
            )
            assertTrue(store.unreadCounts.value.isEmpty())
        } finally {
            store.client.close()
        }
    }

    @Test
    fun otherUsersUnreadMessageStillCounts() {
        val store = store(ownUserId = 7)
        try {
            store.applyRegisterResponse(
                RegisterQueueResponse(
                    result = "success",
                    queueId = "q",
                    subscriptions = listOf(ZulipStream("general", 4)),
                ),
            )
            store.handleEvent(
                ZulipEvent(
                    type = "message",
                    id = 3,
                    message = ZulipMessage(
                        id = 70,
                        type = "stream",
                        content = "from them",
                        streamId = 4,
                        topic = "general",
                        senderId = 3,
                        flags = emptyList(),
                    ),
                ),
            )
            assertEquals(1, store.unreadCounts.value.values.sum())
        } finally {
            store.client.close()
        }
    }

    @Test
    fun instantBotReplyDoesNotMutateTheListAlreadyOnScreen() {
        val store = store(ownUserId = 7)
        val seen = mutableListOf<String>()
        store.onMessageImages = { seen += it }
        try {
            store.applyRegisterResponse(
                RegisterQueueResponse(
                    result = "success",
                    queueId = "q",
                    subscriptions = listOf(ZulipStream("general", 4)),
                ),
            )
            val topic = Narrow.Topic(4, "bots")
            store.handleEvent(streamMessage(id = 1, messageId = 80, senderId = 7, content = "@**Helper Bot** ping"))
            val onScreen = store.getMessagesFor(topic)
            store.handleEvent(
                streamMessage(
                    id = 2,
                    messageId = 81,
                    senderId = 9,
                    content = """<p>reply</p><div class="message_inline_image"><a href="/user_uploads/2/ab/shot.jpg"><img src="/user_uploads/2/ab/shot.jpg"></a></div>""",
                ),
            )
            assertEquals(listOf(80), onScreen.map { it.id })
            assertEquals(listOf(80, 81), store.getMessagesFor(topic).map { it.id })
            assertEquals(listOf("/user_uploads/2/ab/shot.jpg"), seen)
        } finally {
            store.client.close()
        }
    }

    private fun streamMessage(id: Int, messageId: Int, senderId: Int, content: String) = ZulipEvent(
        type = "message",
        id = id,
        message = ZulipMessage(
            id = messageId,
            type = "stream",
            content = content,
            streamId = 4,
            topic = "bots",
            senderId = senderId,
            flags = if (senderId == 7) listOf("read") else emptyList(),
        ),
    )

    private fun store(ownUserId: Int) = ZulipStore(
        account = StoredZulipAccount(
            id = 1L,
            realmUrl = "https://example.com",
            realmName = "Example",
            email = "user@example.com",
            userId = ownUserId,
            zulipFeatureLevel = 236,
        ),
        client = ZulipClient("https://example.com", "user@example.com", "api-key"),
    )
}
