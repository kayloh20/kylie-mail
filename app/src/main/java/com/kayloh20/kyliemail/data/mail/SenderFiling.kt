package com.kayloh20.kyliemail.data.mail

import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.protocol.IMAPProtocol
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.UIDFolder
import javax.mail.internet.InternetAddress
import javax.mail.search.FromStringTerm

/** One email File Sender found: its UID, whether it's unread, and the message, with its envelope read. */
class SenderMatch(val uid: Long, val unread: Boolean, val message: Message)

/**
 * File Sender: every email in a folder from one address. iCloud does the finding, so mail that was
 * never downloaded or listed is filed too. Shared by the app and the web version.
 */
object SenderFiling {
    /** Moves go to iCloud in groups this size: one command each, with the connection free in between. */
    const val CHUNK = 100

    /** How many of the filed emails become smart filing lessons. A thousand from one sender teach no more than this. */
    const val LESSONS = 25

    /** How many matches have their sender checked per request. */
    private const val READ_BATCH = 500

    /**
     * Asks iCloud for every message in [folder] (already open) from [address], newest first, keeping
     * only those really from it: iCloud's FROM search also matches part of an address, so
     * "ann@example.com" finds "joann@example.com" and "ann@example.com.au" too. Reads envelopes,
     * flags and UIDs only, never bodies.
     */
    fun find(folder: IMAPFolder, address: String): List<SenderMatch> {
        val wanted = address.trim()
        if (wanted.isEmpty()) return emptyList()
        // The server's SEARCH, never the library's own search: that downloads the whole folder if
        // the server refuses.
        val numbers = folder.doCommand { protocol -> (protocol as IMAPProtocol).search(FromStringTerm(wanted)) } as? IntArray
            ?: throw MessagingException("iCloud couldn't search ${folder.name}.")
        val found = mutableListOf<SenderMatch>()
        for (batch in numbers.sortedDescending().chunked(READ_BATCH)) {
            val messages = folder.getMessages(batch.toIntArray())
            folder.fetch(
                messages,
                FetchProfile().apply {
                    add(FetchProfile.Item.ENVELOPE)
                    add(FetchProfile.Item.FLAGS)
                    add(UIDFolder.FetchProfileItem.UID)
                },
            )
            for (message in messages) {
                if (message.isExpunged || !isFrom(message, wanted)) continue
                found += SenderMatch(folder.getUID(message), !message.isSet(Flags.Flag.SEEN), message)
            }
        }
        return found
    }

    /** Whether [message] is from exactly [address], ignoring case. */
    fun isFrom(message: Message, address: String): Boolean =
        runCatching { message.from }.getOrNull().orEmpty()
            .any { (it as? InternetAddress)?.address?.trim().equals(address.trim(), ignoreCase = true) }
}
