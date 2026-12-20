package com.kayloh20.kyliemail.data.mail

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Properties
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.internet.MimeMessage

class MessageContentTest {
    private fun message(raw: String) =
        MimeMessage(Session.getInstance(Properties()), raw.trimIndent().replace("\n", "\r\n").byteInputStream(Charsets.ISO_8859_1))

    /** The only part of a one-part multipart/mixed, the way many sign-in code emails are sent. */
    private fun onlyPart(headers: String, body: String): Part {
        val raw = "MIME-Version: 1.0\nContent-Type: multipart/mixed; boundary=\"M\"\n\n--M\n$headers\n\n$body\n--M--\n"
        return (MimeMessage(Session.getInstance(Properties()), raw.replace("\n", "\r\n").byteInputStream(Charsets.ISO_8859_1)).content as Multipart).getBodyPart(0)
    }

    @Test fun textInAnUnknownCharacterSetIsStillRead() {
        val part = onlyPart("Content-Type: text/plain; charset=x-made-up", "Your verification code is: 1946")
        assertEquals("Your verification code is: 1946", readText(part)?.trim())
    }

    @Test fun strayPunctuationAroundTheCharacterSetIsIgnored() {
        val part = onlyPart("Content-Type: text/plain; charset=\"iso-8859-1;\"\nContent-Transfer-Encoding: quoted-printable", "caf=E9")
        assertEquals("café", readText(part)?.trim())
    }

    @Test fun textWithAnUnknownTransferEncodingIsReadAsSent() {
        val text = message(
            """
            Subject: Code
            Content-Type: text/plain; charset=UTF-8
            Content-Transfer-Encoding: UTF-8

            Your code is 1946
            """,
        )
        assertEquals("Your code is 1946", readText(text)?.trim())
    }

    @Test fun unlabelledTextThatIsNotUtf8IsReadAsLatin1() {
        val part = onlyPart("Content-Type: text/plain; charset=x-made-up", "caf\u00e9")
        assertEquals("café", readText(part)?.trim())
    }

    @Test fun previewPrefersPlainText() {
        assertEquals("Hello there friend", makePreview("Hello\n\n  there   friend", "<p>ignored</p>"))
    }

    @Test fun previewFallsBackToHtmlAndDropsStylesAndTags() {
        val html = "<html><head><style>p { color: red; }</style></head><body><p>Your&nbsp;order</p><p>has shipped &amp; more</p></body></html>"
        assertEquals("Your order has shipped & more", makePreview(null, html))
    }

    @Test fun previewIsTrimmedToLength() {
        assertEquals("abcde", makePreview("abcdefghij", null, maxLength = 5))
    }

    @Test fun emptyBodiesGiveEmptyPreview() {
        assertEquals("", makePreview(null, null))
        assertEquals("", makePreview("   ", null))
    }
}
