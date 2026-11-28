package com.kayloh20.kyliemail.data.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpDetectorTest {
    private fun find(subject: String, body: String? = null) = OtpDetector.find(subject, body)

    // Real-looking sign-in emails: each should offer its code.

    @Test fun codeInTheSubject() = assertEquals("482913", find("482913 is your verification code"))

    @Test fun googleStyleCodeCopiesJustTheDigits() = assertEquals("482913", find("G-482913 is your Google verification code"))

    @Test fun codeInTheBody() = assertEquals(
        "482913",
        find("Your sign-in code", "Hi Kylie,\n\nYour one-time code is:\n\n  482913\n\nIt expires in 10 minutes."),
    )

    @Test fun codeAfterAColon() = assertEquals("7351", find("Verify your account", "Enter this code: 7351 to finish signing in."))

    @Test fun codeSplitWithASpaceIsCopiedWhole() = assertEquals("482913", find("Login code", "Your login code is 482 913"))

    @Test fun codeSplitWithADash() = assertEquals("48291301", find("Your security code", "Security code: 4829-1301"))

    @Test fun lettersAndDigits() = assertEquals("K7X2QP", find("Confirm it's you", "Use verification code K7X2QP to sign in."))

    @Test fun subjectVouchesForANumberAtTheTopOfTheBody() = assertEquals(
        "905521",
        find("Your Acme passcode", "905521\n\nUse this to finish signing in. Don't share it with anyone."),
    )

    @Test fun picksTheNumberNextToTheWordCode() = assertEquals(
        "662190",
        find(
            "Sign in to Acme",
            "We received a sign-in request on 28 Nov from a device in Seattle, WA 98101.\nYour code: 662190\nAcme Inc, 1200 Main St.",
        ),
    )

    // Look-alikes: none of these is a sign-in code.

    @Test fun noKeywordNoCode() = assertNull(find("Lunch on Friday?", "Room 4421 at noon works for me."))

    @Test fun orderNumber() = assertNull(find("Your order has shipped", "Order #482139 is on its way. Track it with code below."))

    @Test fun orderNumberWithoutAHash() = assertNull(find("Order confirmation", "Thanks! Your order 482139 is confirmed. Verify the details below."))

    @Test fun promoCode() = assertNull(find("20% off this weekend", "Use code SAVE20 at checkout."))

    @Test fun promoCodeWithDigits() = assertNull(find("A gift for you", "Use promo code 482913 for a discount on your next order."))

    @Test fun zipCode() = assertNull(find("Update your address", "Please verify your zip code 90210 is correct."))

    @Test fun phoneNumber() = assertNull(find("Need help?", "Call us at 555 123 4567 to verify your account."))

    @Test fun phoneNumberWithDashes() = assertNull(find("Verify your account", "Questions? Phone 1-800-555-0199."))

    @Test fun year() = assertNull(find("Your 2026 verification summary"))

    @Test fun moneyAndDecimals() = assertNull(find("Verify this payment", "A charge of $1,234.56 and a fee of 4821.50 need your approval."))

    @Test fun date() = assertNull(find("Verify your booking", "Check in 2026-12-04, reference below."))

    @Test fun cardEnding() = assertNull(find("Verify a purchase", "Your card ending in 4821 was used at Target."))

    @Test fun numberFarFromTheKeyword() = assertNull(
        find(
            "Verify your email",
            "Thanks for signing up! Click the button to verify your email. " + "We're glad you're here and can't wait to show you around. ".repeat(3) +
                "Acme Inc, PO Box 77812",
        ),
    )

    @Test fun footerFarDownIsIgnored() = assertNull(
        find("Your weekly update", "Nothing new this week. ".repeat(100) + "Your code: 482913"),
    )
}
