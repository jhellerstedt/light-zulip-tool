package com.jhellerstedt.zulip.data

import java.io.File
import java.security.MessageDigest
import kotlin.time.Duration.Companion.hours

/**
 * Bytes for images that arrived on recent messages. Opening one reads this
 * instead of asking the server again. Entries older than a couple of hours go away.
 */
class MessageImageCache(
    private val directory: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxAgeMillis: Long = IMAGE_CACHE_MAX_AGE_MILLIS,
) {
    fun read(url: String): ByteArray? = synchronized(this) {
        val file = fileFor(url)
        if (!file.isFile) return null
        if (nowMillis() - file.lastModified() > maxAgeMillis) {
            file.delete()
            return null
        }
        file.readBytes()
    }

    fun write(url: String, bytes: ByteArray) {
        if (url.isBlank() || bytes.isEmpty() || bytes.size > MAX_CACHED_IMAGE_BYTES) return
        synchronized(this) {
            directory.mkdirs()
            val file = fileFor(url)
            file.writeBytes(bytes)
            file.setLastModified(nowMillis())
            pruneLocked()
        }
    }

    private fun pruneLocked() {
        val now = nowMillis()
        directory.listFiles()?.forEach { file ->
            if (now - file.lastModified() > maxAgeMillis) file.delete()
        }
    }

    private fun fileFor(url: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        val name = digest.joinToString("") { byte -> "%02x".format(byte) }
        return File(directory, name)
    }

    companion object {
        val IMAGE_CACHE_MAX_AGE_MILLIS: Long = 2.hours.inWholeMilliseconds
        private const val MAX_CACHED_IMAGE_BYTES = 20 * 1024 * 1024
    }
}
