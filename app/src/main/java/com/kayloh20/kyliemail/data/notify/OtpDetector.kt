package com.kayloh20.kyliemail.data.notify

/**
 * Finds a one-time sign-in code in an email, so its notification can offer to copy it. Works on
 * the phone with nothing sent anywhere. It errs towards finding nothing: a missing Copy button is
 * a small annoyance, a button that copies an order number is a wrong one.
 */
object OtpDetector {
    /** Words that say the email is about a code. A number only counts if one of these is close by. */
    private val keyword = Regex(
        """(?<!zip |postal |area |promo |promotional |discount |coupon |voucher |gift |referral |tracking |country |dress )\b(?:(?:verification|security|sign[- ]?in|log[- ]?in|login|access|authentication|confirmation|one[- ]time|2fa|mfa)\s+(?:code|pin|number)|codes?|passcodes?|otp|pin|one[- ]time\s+password|verify|verification|two[- ](?:factor|step)|2fa|mfa)\b""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * A code: 4 to 8 digits, or two groups of 3 or 4 split by a space or dash ("482 913"), or a
     * short run of capital letters and digits ("K7X2QP"). Google-style "G-482913" counts as its digits.
     */
    private val candidate = Regex(
        """(?<![\w.,/#$€£¥+-])(?<!\d[ -])(?:[A-Z]-)?(\d{3,4}[ -]\d{3,4}|\d{4,8}|(?=[A-Z0-9]*\d)(?=[A-Z0-9]*[A-Z])[A-Z0-9]{6,8})(?![\w%]|[.,/-]\d|[ -]\d)""",
    )

    /** Words just before a number that make it a reference, not a code. */
    private val reference = Regex(
        """(?:order|invoice|account|acct|ref|reference|ticket|case|tracking|receipt|transaction|booking|member|customer|phone|tel|call|fax|zip|postcode|unit|suite|apt|room|flight|card|ending\s+in|ends\s+in|postal|area)(?:\s+(?:code|number|no))?\W{0,4}$""",
        RegexOption.IGNORE_CASE,
    )

    /** Sales mail: a "code" there is a coupon, never a sign-in code. */
    private val promotion = Regex(
        """\b(?:promo|promotional|coupon|discount|voucher|% off|off your|sale|deal|offer|save \d|referral)\b""",
        RegexOption.IGNORE_CASE,
    )

    /** How far, in characters, a code may sit from the word that announces it. */
    private const val NEAR = 80

    /** Only the start of the body: codes come first, and footers are full of numbers. */
    private const val READ_LENGTH = 1_500

    /** Returns the code in [subject] or [body], or null if there doesn't clearly seem to be one. */
    fun find(subject: String, body: String?): String? {
        // The subject first: "482913 is your code" is the most reliable place.
        findIn(subject, subjectSaysCode = false)?.let { return it }
        if (body == null || promotion.containsMatchIn(subject)) return null
        // A subject like "Your sign-in code" vouches for a number at the very top of the body.
        return findIn(body.take(READ_LENGTH), subjectSaysCode = keyword.containsMatchIn(subject))
    }

    private fun findIn(raw: String, subjectSaysCode: Boolean): String? {
        val text = raw.replace(Regex("""\s+"""), " ").trim()
        if (promotion.containsMatchIn(text)) return null
        val keywords = keyword.findAll(text).map { it.range }.toList() + listOfNotNull(if (subjectSaysCode) -1..-1 else null)
        if (keywords.isEmpty()) return null
        return candidate.findAll(text)
            .mapNotNull { match ->
                val group = match.groups[1] ?: return@mapNotNull null
                val code = group.value
                if (looksLikeYear(code) || looksLikeTime(text, group.range)) return@mapNotNull null
                if (reference.containsMatchIn(text.substring(maxOf(0, match.range.first - 30), match.range.first))) {
                    return@mapNotNull null
                }
                val distance = keywords.minOf { k -> distance(k, group.range) }
                if (distance > NEAR) null else code to distance
            }
            .minByOrNull { it.second }
            ?.first
            ?.filter { it.isLetterOrDigit() }
    }

    private fun distance(a: IntRange, b: IntRange): Int = when {
        b.first > a.last -> b.first - a.last
        a.first > b.last -> a.first - b.last
        else -> 0
    }

    /** "2026" and the like: a year far more often than a 4-digit code. */
    private fun looksLikeYear(code: String) = code.length == 4 && code.all(Char::isDigit) && code.toInt() in 1900..2099

    /** "1430 GMT", "0930 hrs": a time, not a code. */
    private fun looksLikeTime(text: String, range: IntRange): Boolean {
        val after = text.substring(range.last + 1).trimStart().take(4).lowercase()
        return after.startsWith("hrs") || after.startsWith("gmt") || after.startsWith("utc")
    }
}
