package com.kayloh20.kyliemail.data.mail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Properties
import javax.mail.Session
import javax.mail.internet.MimeMessage

class BodyParserTest {
    private fun parse(raw: String) =
        BodyParser.parse(MimeMessage(Session.getInstance(Properties()), raw.trimIndent().replace("\n", "\r\n").byteInputStream()))

    /** How Apple Mail sends text with a PDF and a photo dropped into the middle of it. */
    private val appleMail = """
        From: Madison <madison@example.com>
        Subject: Flyer
        MIME-Version: 1.0
        Content-Type: multipart/alternative; boundary="A"

        --A
        Content-Type: text/plain; charset=us-ascii

        Hi! Here is the flyer.

        And the photo after it. Bye!
        --A
        Content-Type: multipart/mixed; boundary="B"

        --B
        Content-Type: text/html; charset=us-ascii

        <html><head><style>p{color:#c0c}</style></head><body><p>Hi! Here is the flyer.</p></body></html>
        --B
        Content-Disposition: inline; filename=flyer.pdf
        Content-Type: application/pdf; name="flyer.pdf"
        Content-Transfer-Encoding: base64

        JVBERi0xLjQKJcfsj6IK
        --B
        Content-Type: text/html; charset=us-ascii

        <html><body><p>And the photo after it.</p></body></html>
        --B
        Content-Disposition: inline; filename=photo.png
        Content-Type: image/png; name="photo.png"
        Content-Transfer-Encoding: base64

        iVBORw0KGgoAAAANSUhEUg==
        --B
        Content-Type: text/html; charset=us-ascii

        <html><body><p>Bye!</p></body></html>
        --B--
        --A--
    """

    @Test fun appleMailKeepsEveryPieceInOrder() {
        val body = parse(appleMail)
        val html = body.html!!
        val order = listOf("Hi! Here is the flyer.", "attachment/2.2", "And the photo after it.", "cid:kylie-part-2.4", "Bye!")
        val positions = order.map { html.indexOf(it) }
        assertTrue("all present: $positions", positions.all { it >= 0 })
        assertEquals("in order", positions.sorted(), positions)
        assertTrue("styles kept", html.contains("p{color:#c0c}"))
        assertEquals(listOf("flyer.pdf", "photo.png"), body.attachments.map { it.filename })
        assertTrue(body.attachments.all { it.inBody })
        assertEquals(listOf("2.2", "2.4"), body.attachments.map { it.path })
        assertEquals(listOf("kylie-part-2.4"), body.inlineImages.map { it.contentId })
        assertTrue(body.text!!.contains("And the photo after it. Bye!"))
    }

    @Test fun gmailStyleAttachmentsStayInTheList() {
        val body = parse(
            """
            Subject: Receipt
            MIME-Version: 1.0
            Content-Type: multipart/mixed; boundary="M"

            --M
            Content-Type: multipart/alternative; boundary="ALT"

            --ALT
            Content-Type: text/plain; charset=UTF-8

            Your receipt is attached.
            --ALT
            Content-Type: text/html; charset=UTF-8

            <div dir="ltr">Your receipt is attached.</div>
            --ALT--
            --M
            Content-Type: application/pdf; name="receipt.pdf"
            Content-Disposition: attachment; filename="receipt.pdf"
            Content-Transfer-Encoding: base64

            JVBERi0xLjQKJcfsj6IKJVBERi0xLjQKJcfsj6IK
            --M--
            """,
        )
        assertTrue(body.html!!.contains("Your receipt is attached."))
        assertFalse("not shown in the text", body.html.contains("attachment/"))
        assertEquals(1, body.attachments.size)
        val receipt = body.attachments.single()
        assertEquals("receipt.pdf", receipt.filename)
        assertEquals("2", receipt.path)
        assertFalse(receipt.inBody)
        assertEquals(30L, receipt.size)
        assertEquals("Your receipt is attached.", body.text)
    }

    @Test fun newsletterImagesAreEmbeddedNotListed() {
        val body = parse(
            """
            Subject: News
            MIME-Version: 1.0
            Content-Type: multipart/alternative; boundary="ALT"

            --ALT
            Content-Type: text/plain

            News
            --ALT
            Content-Type: multipart/related; boundary="REL"

            --REL
            Content-Type: text/html

            <img src="cid:logo@shop"> News
            --REL
            Content-Type: image/png
            Content-ID: <logo@shop>
            Content-Transfer-Encoding: base64

            iVBORw0KGgoAAAANSUhEUg==
            --REL--
            --ALT--
            """,
        )
        assertTrue(body.attachments.isEmpty())
        assertEquals(listOf("<logo@shop>"), body.inlineImages.map { it.contentId })
        assertTrue(body.html!!.contains("cid:logo@shop"))
    }

    @Test fun plainTextStaysPlain() {
        val body = parse(
            """
            Subject: Hi
            Content-Type: text/plain; charset=UTF-8

            Just text.
            """,
        )
        assertNull(body.html)
        assertEquals("Just text.", body.text)
        assertTrue(body.attachments.isEmpty())
    }

    @Test fun plainTextWithAnAttachmentAtTheEnd() {
        val body = parse(
            """
            Subject: Notes
            MIME-Version: 1.0
            Content-Type: multipart/mixed; boundary="M"

            --M
            Content-Type: text/plain

            Notes attached.
            --M
            Content-Type: text/plain; name="notes.txt"
            Content-Disposition: attachment; filename="notes.txt"

            the notes
            --M--
            """,
        )
        assertNull("one text part needs no HTML", body.html)
        assertEquals("Notes attached.", body.text)
        assertEquals(listOf("notes.txt"), body.attachments.map { it.filename })
    }

    @Test fun aLonePhotoIsShown() {
        val body = parse(
            """
            Subject: Look
            MIME-Version: 1.0
            Content-Type: image/png; name="photo.png"
            Content-Transfer-Encoding: base64

            iVBORw0KGgoAAAANSUhEUg==
            """,
        )
        assertTrue("shown, not just named: ${body.html}", body.html!!.contains("cid:kylie-part-1"))
        assertEquals(listOf("kylie-part-1"), body.inlineImages.map { it.contentId })
        assertTrue(body.attachments.single().inBody)
    }

    @Test fun photosAttachedWithNoTextAreShown() {
        val body = parse(
            """
            Subject: Pics from the game
            MIME-Version: 1.0
            Content-Type: multipart/mixed; boundary="M"

            --M
            Content-Type: text/plain


            --M
            Content-Type: image/jpeg; name="one.jpg"
            Content-Disposition: attachment; filename="one.jpg"
            Content-Transfer-Encoding: base64

            /9j/4AAQSkZJRg==
            --M
            Content-Type: image/heic; name="two.heic"
            Content-Disposition: attachment; filename="two.heic"
            Content-Transfer-Encoding: base64

            AAAAGGZ0eXBoZWlj
            --M--
            """,
        )
        val html = body.html!!
        assertTrue(html.contains("cid:kylie-part-2"))
        assertFalse("browsers can't draw HEIC", html.contains("kylie-part-3"))
        assertEquals(listOf("kylie-part-2"), body.inlineImages.map { it.contentId })
        assertEquals(listOf(true, false), body.attachments.map { it.inBody })
        assertNull(body.text)
    }

    @Test fun gmailPhotoWithAnEmptyLineIsShown() {
        val body = parse(
            """
            Subject: Fwd
            MIME-Version: 1.0
            Content-Type: multipart/mixed; boundary="M"

            --M
            Content-Type: multipart/alternative; boundary="ALT"

            --ALT
            Content-Type: text/plain; charset=UTF-8


            --ALT
            Content-Type: text/html; charset=UTF-8

            <div dir="ltr"><br></div>
            --ALT--
            --M
            Content-Type: image/png; name="screenshot.png"
            Content-Disposition: attachment; filename="screenshot.png"
            Content-ID: <f_abc123>
            Content-Transfer-Encoding: base64

            iVBORw0KGgoAAAANSUhEUg==
            --M--
            """,
        )
        assertTrue(body.html!!.contains("cid:kylie-part-2"))
        assertTrue(body.attachments.single().inBody)
    }

    @Test fun attachedPhotosStayInTheListWhenThereIsSomethingToRead() {
        val withText = """
            Subject: Pics
            MIME-Version: 1.0
            Content-Type: multipart/mixed; boundary="M"

            --M
            Content-Type: text/html

            %s
            --M
            Content-Type: image/png; name="photo.png"
            Content-Disposition: attachment; filename="photo.png"
            Content-Transfer-Encoding: base64

            iVBORw0KGgoAAAANSUhEUg==
            --M--
            """
        for (content in listOf("<p>Pics attached!</p>", """<img src="https://example.com/banner.png">""")) {
            val body = parse(withText.format(content))
            assertFalse(content, body.html!!.contains("kylie-part-2"))
            assertTrue(body.inlineImages.isEmpty())
            assertFalse(body.attachments.single().inBody)
        }
    }

    @Test fun aSignInCodeWithAnUnknownCharacterSetIsShown() {
        val body = parse(
            """
            From: noreply@game.example
            Subject: Login verification
            MIME-Version: 1.0
            Content-Type: multipart/mixed; boundary="----=_Part_5201_388507439.1797754703778"

            ------=_Part_5201_388507439.1797754703778
            Content-Type: text/plain; charset=x-made-up
            Content-Transfer-Encoding: 7bit

            Dear Player,
            Your verification code is: 1946
            ------=_Part_5201_388507439.1797754703778--
            """,
        )
        assertTrue("was dropped: ${body.text}", body.text.orEmpty().contains("Your verification code is: 1946"))
    }

    @Test fun sizes() {
        assertEquals("900 B", BodyParser.formatSize(900))
        assertEquals("12 KB", BodyParser.formatSize(12_000))
        assertEquals("2.5 MB", BodyParser.formatSize(2_621_440))
    }
}
