package com.kayloh20.kyliemail.data.mail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Properties
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

/** File Sender files mail from exactly one address, whatever else iCloud's FROM search matches. */
class SenderFilingTest {
    private val session = Session.getInstance(Properties())

    private fun from(vararg addresses: String) = MimeMessage(session).apply { addFrom(addresses.map { InternetAddress(it) }.toTypedArray()) }

    @Test fun theSameAddressInAnyCaseOrWithAnyName() {
        assertTrue(SenderFiling.isFrom(from("ann@example.com"), "ann@example.com"))
        assertTrue(SenderFiling.isFrom(from("Ann Smith <Ann@Example.COM>"), "ann@example.com"))
        assertTrue(SenderFiling.isFrom(from("ann@example.com"), " ANN@example.com "))
    }

    @Test fun notAddressesThatMerelyContainIt() {
        assertFalse(SenderFiling.isFrom(from("joann@example.com"), "ann@example.com"))
        assertFalse(SenderFiling.isFrom(from("ann@example.com.au"), "ann@example.com"))
        assertFalse(SenderFiling.isFrom(from("\"ann@example.com\" <spoof@evil.example>"), "ann@example.com"))
    }

    @Test fun noSenderMatchesNothing() {
        assertFalse(SenderFiling.isFrom(MimeMessage(session), "ann@example.com"))
    }
}
