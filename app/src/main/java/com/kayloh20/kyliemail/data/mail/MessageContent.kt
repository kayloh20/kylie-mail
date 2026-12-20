package com.kayloh20.kyliemail.data.mail

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import javax.mail.Part
import javax.mail.internet.ContentType
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility

/**
 * A text part's words. Text labelled with a character set or transfer encoding the mail library
 * doesn't know (a typo, say, or one this phone lacks) is still read, as other mail apps do,
 * rather than dropped.
 */
internal fun readText(part: Part): String? {
    when (val content = runCatching { part.content }.getOrNull()) {
        is String -> return content
        is InputStream -> return runCatching { content.use { decodeText(it.readBytes(), part) } }.getOrNull()
    }
    // Undo the transfer encoding if it's one the library knows, else take the bytes as sent.
    val bytes = runCatching { part.inputStream.use { it.readBytes() } }.getOrNull()
        ?: runCatching {
            when (part) {
                is MimeBodyPart -> part.rawInputStream
                is MimeMessage -> part.rawInputStream
                else -> null
            }?.use { it.readBytes() }
        }.getOrNull()
        ?: return null
    return decodeText(bytes, part)
}

private val charsetName = Regex("[A-Za-z0-9._:+-]+")

/** In the part's own character set when that can be made out, else UTF-8 if it fits, else Latin-1. */
private fun decodeText(bytes: ByteArray, part: Part): String {
    val declared = runCatching { ContentType(part.contentType).getParameter("charset") }.getOrNull()
        ?.let { charsetName.find(it)?.value }
        ?.let { runCatching { Charset.forName(MimeUtility.javaCharset(it)) }.getOrNull() }
    if (declared != null) return String(bytes, declared)
    return runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
        .getOrElse { String(bytes, Charsets.ISO_8859_1) }
}

private val blockTags = Regex("(?is)<(style|script|head)\\b.*?</\\1>")
private val breakTags = Regex("(?i)<\\s*(br|/p|/div|/tr|/li|/h[1-6])\\b[^>]*>")
private val anyTag = Regex("(?s)<[^>]*>")
private val whitespace = Regex("\\s+")
private val entities = mapOf(
    "&nbsp;" to " ", "&amp;" to "&", "&lt;" to "<", "&gt;" to ">",
    "&quot;" to "\"", "&#39;" to "'", "&apos;" to "'", "&zwnj;" to "", "&#8203;" to "",
)

/** Rough HTML to text conversion, good enough for previews. */
fun htmlToPlainText(html: String): String {
    var s = blockTags.replace(html, " ")
    s = breakTags.replace(s, "\n")
    s = anyTag.replace(s, " ")
    for ((entity, value) in entities) s = s.replace(entity, value, ignoreCase = true)
    return s
}

fun makePreview(text: String?, html: String?, maxLength: Int = 200): String {
    val source = text?.takeIf { it.isNotBlank() } ?: html?.let(::htmlToPlainText) ?: return ""
    return whitespace.replace(source, " ").trim().take(maxLength)
}
