package com.kayloh20.kyliemail.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import com.kayloh20.kyliemail.data.account.Account
import com.kayloh20.kyliemail.data.account.AccountSource
import com.kayloh20.kyliemail.data.account.CredentialStore
import com.kayloh20.kyliemail.data.db.MailDatabase
import com.kayloh20.kyliemail.data.db.MessageEntity
import com.kayloh20.kyliemail.data.filing.FilingEngine
import com.kayloh20.kyliemail.data.mail.FolderRole
import com.kayloh20.kyliemail.data.mail.ImapConnector
import com.kayloh20.kyliemail.data.mail.InlineImageStore
import com.kayloh20.kyliemail.data.mail.SenderFiling
import com.kayloh20.kyliemail.data.mail.ServerConfig
import com.kayloh20.kyliemail.data.sync.SyncEngine
import com.kayloh20.kyliemail.data.sync.SyncOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.util.Date
import java.util.Properties
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Session
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

/**
 * File Sender against a real (local) IMAP server: an inbox bigger than the device keeps, with the
 * shop's mail spread through it and addresses that only look like the shop's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FileSenderTest {
    private lateinit var server: GreenMail
    private lateinit var db: MailDatabase
    private lateinit var engine: SyncEngine
    private lateinit var actions: MailActions
    private lateinit var filing: FilingEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val user = "kylie@icloud.com"
    private val session = Session.getInstance(Properties())

    /** Added to the clock MailActions sees: far enough back and its moves are ready to send at once. */
    @Volatile private var clockOffset = 0L

    private val shop = "orders@shop.example"
    private val inboxCount = 300

    /** Which emails are from the shop: every third, plus some older ones in a row. */
    private fun fromShop(i: Int) = i % 3 == 0 || i in 10..20

    private val shopCount = (1..inboxCount).count(::fromShop)
    private val unreadShopCount = (1..inboxCount).count { fromShop(it) && it % 2 == 0 }

    @Before fun setUp() {
        server = GreenMail(arrayOf(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_SMTP), ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP))).apply { start() }
        server.setUser(user, user, "pw")
        imap { store ->
            store.getFolder("Receipts").create(Folder.HOLDS_MESSAGES)
            store.getFolder("Archive").create(Folder.HOLDS_MESSAGES)
            val inbox = store.getFolder("INBOX")
            val messages = (1..inboxCount).map { i ->
                val from = when {
                    fromShop(i) -> if (i % 4 == 0) "SHOP <Orders@Shop.Example>" else "Shop <$shop>"
                    // Addresses iCloud's FROM search also matches, which must stay.
                    i % 5 == 1 -> "Big Orders <big$shop>"
                    i % 5 == 2 -> "Shop AU <$shop.au>"
                    else -> "Mom <mom@example.org>"
                }
                message(from, "Email $i", i).apply { if (fromShop(i) && i % 2 == 0) setFlag(Flags.Flag.SEEN, false) else setFlag(Flags.Flag.SEEN, true) }
            }
            inbox.appendMessages(messages.toTypedArray())
        }

        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, MailDatabase::class.java)
            .addCallback(MailDatabase.searchTriggers)
            .allowMainThreadQueries()
            .build()
        val accounts = object : AccountSource {
            override val account: StateFlow<Account?> = MutableStateFlow(Account(user, user, "pw"))
        }
        val connector = ImapConnector(ServerConfig("127.0.0.1", server.imap.port, "127.0.0.1", server.smtp.port, tls = false))
        engine = SyncEngine(db, accounts, connector, InlineImageStore(Files.createTempDirectory("inline").toFile()))
        filing = FilingEngine(db, CredentialStore(context), engine, scope)
        actions = MailActions(db, engine, scope, MoveHistory(context), filing, onMessageHandled = {}, clock = { System.currentTimeMillis() + clockOffset })
    }

    @After fun tearDown() {
        scope.cancel()
        db.close()
        server.stop()
    }

    private fun message(from: String, subject: String, day: Int) = MimeMessage(session).apply {
        setFrom(InternetAddress(from))
        setRecipients(Message.RecipientType.TO, user)
        setSubject(subject)
        sentDate = Date(1_700_000_000_000L + day * 86_400_000L)
        setText("Body of $subject")
    }

    private fun <T> imap(block: (javax.mail.Store) -> T): T {
        val store = session.getStore("imap")
        store.connect("127.0.0.1", server.imap.port, user, "pw")
        return try { block(store) } finally { store.close() }
    }

    /** Senders of every email in [folder] on the server. */
    private fun sendersOnServer(folder: String): List<String> = imap { store ->
        store.getFolder(folder).run {
            open(Folder.READ_ONLY)
            messages.map { (it.from.first() as InternetAddress).address.lowercase() }.also { close(false) }
        }
    }

    private suspend fun inbox() = db.folders().getByRole(FolderRole.INBOX)!!
    private suspend fun receipts() = db.folders().getAll().single { it.fullName == "Receipts" }
    private suspend fun localInbox(): List<MessageEntity> = db.messages().getByIds(db.messages().allIds()).filter { it.folderId == inbox().id }
    private suspend fun aShopEmail() = localInbox().first { it.fromAddress.equals(shop, ignoreCase = true) }

    /** Lets queued moves go now instead of after the undo window. */
    private suspend fun sendNow(): SyncOutcome {
        db.openHelper.writableDatabase.execSQL("UPDATE pending_actions SET notBefore = 0")
        return actions.sendNow()
    }

    @Test fun filesEveryEmailFromTheSenderIncludingOnesNotOnTheDevice() = runBlocking {
        assertEquals(SyncOutcome.Success, engine.sync())
        assertEquals("the device keeps only the newest 200", 200, localInbox().size)
        val unreadBefore = inbox().unreadCount

        val result = actions.fileSender(aShopEmail().id, receipts().id) as SenderFilingResult.Queued
        assertEquals("every email from the shop, the ones never downloaded too", shopCount, result.count)
        assertEquals("Receipts", result.targetName)

        // Gone from the device at once, look-alikes left alone, and the unread count already right.
        assertTrue(localInbox().none { it.fromAddress.equals(shop, ignoreCase = true) })
        assertTrue(localInbox().any { it.fromAddress == "big$shop" })
        assertTrue(localInbox().any { it.fromAddress == "$shop.au" })
        assertEquals(unreadBefore - unreadShopCount, inbox().unreadCount)

        // A sync during the undo window doesn't bring any of it back.
        assertEquals(SyncOutcome.Success, engine.sync())
        assertTrue(localInbox().none { it.fromAddress.equals(shop, ignoreCase = true) })

        assertEquals(SyncOutcome.Success, sendNow())
        assertEquals("all sent", 0, actions.remaining(result.batch).first())
        assertEquals(List(shopCount) { shop }, sendersOnServer("Receipts"))
        val left = sendersOnServer("INBOX")
        assertEquals(inboxCount - shopCount, left.size)
        assertTrue(left.none { it == shop })

        // And still gone after the next sync, now that iCloud has them in Receipts.
        assertEquals(SyncOutcome.Success, engine.sync())
        assertTrue(localInbox().none { it.fromAddress.equals(shop, ignoreCase = true) })
    }

    @Test fun newMailFromTheSenderIsFiledAndSyncsDoNotBringItBack() = runBlocking {
        engine.sync()
        // Arrived after the last sync: iCloud finds it, the device hasn't got it yet.
        imap { store -> store.getFolder("INBOX").appendMessages(arrayOf(message("Shop <$shop>", "Brand new order", inboxCount + 1))) }
        val result = actions.fileSender(aShopEmail().id, receipts().id) as SenderFilingResult.Queued
        assertEquals(shopCount + 1, result.count)

        // The next sync sees it as new mail, but it's already leaving.
        assertEquals(SyncOutcome.Success, engine.sync())
        assertTrue(localInbox().none { it.subject == "Brand new order" })

        // Undo brings it back like everything else.
        assertTrue(actions.undo(result.undo))
        engine.sync()
        assertTrue(localInbox().any { it.subject == "Brand new order" })
    }

    @Test fun keepingAllMailDoesNotBringBackOldMailBeingFiled() = runBlocking {
        engine.sync()
        actions.fileSender(aShopEmail().id, receipts().id) as SenderFilingResult.Queued
        val folders = db.folders().getAll().filter { it.selectable && it.fullName == "INBOX" }
        while (engine.keepAllPass(folders, Long.MAX_VALUE, reconcileDue = { false }, onReconciled = {})) Unit
        assertEquals("every other email is on the device now", inboxCount - shopCount, localInbox().size)
        assertTrue(localInbox().none { it.fromAddress.equals(shop, ignoreCase = true) })
    }

    @Test fun undoPutsEverythingBackAndSendsNothing() = runBlocking {
        engine.sync()
        val before = localInbox().map { it.uid }.toSet()
        val unreadBefore = inbox().unreadCount
        val result = actions.fileSender(aShopEmail().id, receipts().id) as SenderFilingResult.Queued

        assertTrue(actions.undo(result.undo))
        assertEquals(before, localInbox().map { it.uid }.toSet())
        assertEquals(unreadBefore, inbox().unreadCount)
        assertEquals(0, actions.remaining(result.batch).first())
        assertEquals("smart filing forgets the lesson", 0, filing.exampleCount.first())

        sendNow()
        assertEquals(emptyList<String>(), sendersOnServer("Receipts"))
        assertEquals(inboxCount, sendersOnServer("INBOX").size)
    }

    @Test fun undoIsAllOrNothing() = runBlocking {
        engine.sync()
        val result = actions.fileSender(aShopEmail().id, receipts().id) as SenderFilingResult.Queued
        // One move already reached iCloud: too late to take back the rest.
        db.actions().delete(result.batch.first)
        assertFalse(actions.undo(result.undo))
        assertEquals("the rest still go", result.count - 1, actions.remaining(result.batch).first())
        assertTrue(localInbox().none { it.fromAddress.equals(shop, ignoreCase = true) })
    }

    @Test fun teachesSmartFilingFromAFewNotAll() = runBlocking {
        engine.sync()
        actions.fileSender(aShopEmail().id, receipts().id) as SenderFilingResult.Queued
        assertEquals(SenderFiling.LESSONS, filing.exampleCount.first())
    }

    @Test fun mailAlreadyOnItsWayIsLeftToThat() = runBlocking {
        engine.sync()
        val archive = db.folders().getAll().single { it.fullName == "Archive" }
        // Moved a moment ago, still waiting out its own undo window.
        actions.perform(listOf(aShopEmail().id), com.kayloh20.kyliemail.data.sync.UserAction.MOVE, archive.id)

        val result = actions.fileSender(aShopEmail().id, receipts().id) as SenderFilingResult.Queued
        assertEquals(shopCount - 1, result.count)
        sendNow()
        assertEquals(1, sendersOnServer("Archive").size)
        assertEquals(shopCount - 1, sendersOnServer("Receipts").size)
    }

    @Test fun aSenderWithNothingLeftIsExplained() = runBlocking {
        engine.sync()
        val email = aShopEmail()
        // Filed elsewhere meanwhile, as from another device.
        imap { store ->
            store.getFolder("INBOX").run {
                open(Folder.READ_WRITE)
                val shopMail = messages.filter { (it.from.first() as InternetAddress).address.equals(shop, ignoreCase = true) }
                copyMessages(shopMail.toTypedArray(), store.getFolder("Receipts"))
                setFlags(shopMail.toTypedArray(), Flags(Flags.Flag.DELETED), true)
                close(true)
            }
        }
        val result = actions.fileSender(email.id, receipts().id)
        assertTrue(result is SenderFilingResult.Failed)
        assertTrue((result as SenderFilingResult.Failed).message.contains("no mail from", ignoreCase = true))
    }
}
