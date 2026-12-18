package com.jhellerstedt.zulip.ui

import com.jhellerstedt.zulip.store.EMPTY_TOPIC_FALLBACK_NAME
import com.jhellerstedt.zulip.store.isGeneralChatTopicName

const val GENERAL_CHAT_TOPIC_LABEL = EMPTY_TOPIC_FALLBACK_NAME

fun topicDisplayName(name: String): String =
    if (isGeneralChatTopic(name)) GENERAL_CHAT_TOPIC_LABEL else name

fun isGeneralChatTopic(name: String): Boolean = isGeneralChatTopicName(name)
