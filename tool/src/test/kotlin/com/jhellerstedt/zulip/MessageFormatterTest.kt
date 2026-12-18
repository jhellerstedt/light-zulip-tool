package com.jhellerstedt.zulip

import com.jhellerstedt.zulip.util.MessagePart
import com.jhellerstedt.zulip.util.messageImageUrls
import com.jhellerstedt.zulip.util.messageParts
import com.jhellerstedt.zulip.util.presentMessageContent
import com.jhellerstedt.zulip.util.resolveRealmContentUrl
import com.jhellerstedt.zulip.util.stripHtml
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessageFormatterTest {
    @Test
    fun stripHtmlRemovesTags() {
        assertEquals(
            "Hello world",
            stripHtml("<p>Hello <b>world</b></p>"),
        )
    }

    @Test
    fun stripHtmlDecodesEntities() {
        assertTrue(stripHtml("a &amp; b").contains("&"))
    }

    @Test
    fun presentMessageContentNamesPhotosAndFiles() {
        assertEquals(
            "Hello Photo: pic.png",
            presentMessageContent("Hello\n\n[pic.png](/user_uploads/2/ab/pic.png)"),
        )
        assertEquals(
            "File: notes.pdf",
            presentMessageContent("[notes.pdf](https://chat.example.com/user_uploads/notes.pdf)"),
        )
    }

    @Test
    fun messagePartsKeepCaptionAndPhotoFromMarkdown() {
        assertEquals(
            listOf(
                MessagePart.Text("Hello"),
                MessagePart.Photo("pic.png", "/user_uploads/2/ab/pic.png"),
            ),
            messageParts("Hello\n\n[pic.png](/user_uploads/2/ab/pic.png)"),
        )
    }

    @Test
    fun messagePartsReadZulipHtmlPhotos() {
        val html = """
            <p>Hello</p>
            <div class="message_inline_image">
              <a href="/user_uploads/2/ab/pic.png" title="pic.png">
                <img alt="pic.png" src="/user_uploads/2/ab/pic.png">
              </a>
            </div>
        """.trimIndent()

        assertEquals(
            listOf(
                MessagePart.Text("Hello"),
                MessagePart.Photo("pic.png", "/user_uploads/2/ab/pic.png"),
            ),
            messageParts(html),
        )
    }

    @Test
    fun messagePartsShowTheUploadOnceWhenZulipAlsoKeepsTheFilenameLink() {
        val html = """
            <p>Hello</p>
            <p><a href="/user_uploads/2/ab/pic.jpg">pic.jpg</a></p>
            <div class="message_inline_image"><a href="/user_uploads/2/ab/pic.jpg" title="pic.jpg"><img class="image-loading-placeholder" src="/user_uploads/thumbnail/2/ab/pic.jpg/840x560.webp"></a></div>
        """.trimIndent()

        assertEquals(
            listOf(
                MessagePart.Text("Hello"),
                MessagePart.Photo("pic.jpg", "/user_uploads/2/ab/pic.jpg"),
            ),
            messageParts(html),
        )
    }

    @Test
    fun messagePartsShortenWebUrlsToTheHost() {
        assertEquals(
            listOf(MessagePart.Text("URL: theconversation.com")),
            messageParts(
                "https://theconversation.com/jensen-huangs-controversial-return-to-nvidia-poses-the-question-whats-the-point-of-a-board-297386",
            ),
        )
        assertEquals(
            listOf(MessagePart.Text("See URL: example.com today")),
            messageParts("See https://www.example.com/a/b today"),
        )
    }

    @Test
    fun presentMessageContentShortensBareAndLinkedUrls() {
        assertEquals(
            "URL: theconversation.com",
            presentMessageContent("https://theconversation.com/some/article"),
        )
        assertEquals(
            "URL: nytimes.com",
            presentMessageContent("[the story](https://www.nytimes.com/2026/05/01/story.html)"),
        )
        assertEquals(
            "File: notes.pdf",
            presentMessageContent("[notes.pdf](https://chat.example.com/user_uploads/notes.pdf)"),
        )
    }

    @Test
    fun botMentionReplyKeepsTheCaptionAndThePhoto() {
        val html = """
            <p><span class="user-mention" data-user-id="9">@Helper Bot</span> here</p>
            <div class="message_inline_image"><a href="/user_uploads/2/ab/shot.jpg" title="shot.jpg"><img alt="shot.jpg" src="/user_uploads/2/ab/shot.jpg"></a></div>
        """.trimIndent()
        assertEquals(
            listOf(
                MessagePart.Text("@Helper Bot here"),
                MessagePart.Photo("shot.jpg", "/user_uploads/2/ab/shot.jpg"),
            ),
            messageParts(html),
        )
        assertEquals(listOf("/user_uploads/2/ab/shot.jpg"), messageImageUrls(html))
    }

    @Test
    fun resolveRealmContentUrlKeepsAbsoluteAndPrefixesRelative() {
        assertEquals(
            "https://chat.example.com/user_uploads/2/ab/pic.png",
            resolveRealmContentUrl("https://chat.example.com/", "/user_uploads/2/ab/pic.png"),
        )
        assertEquals(
            "https://cdn.example.com/pic.png",
            resolveRealmContentUrl("https://chat.example.com", "https://cdn.example.com/pic.png"),
        )
    }
}
