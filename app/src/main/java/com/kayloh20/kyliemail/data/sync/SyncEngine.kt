package com.kayloh20.kyliemail.data.sync

import androidx.room.withTransaction
import com.kayloh20.kyliemail.data.account.Account
import com.kayloh20.kyliemail.data.account.AccountSource
import com.kayloh20.kyliemail.data.db.FolderEntity
import com.kayloh20.kyliemail.data.db.MailDatabase
import com.kayloh20.kyliemail.data.db.MessageEntity
import com.kayloh20.kyliemail.data.db.ActionType
import com.kayloh20.kyliemail.data.db.PendingAction
import com.kayloh20.kyliemail.data.db.ExampleSource
import com.kayloh20.kyliemail.data.db.FilingExampleEntity
import com.kayloh20.kyliemail.data.mail.FolderRole
import com.kayloh20.kyliemail.data.mail.ImapConnector
import com.kayloh20.kyliemail.data.mail.InlineImageStore
import com.kayloh20.kyliemail.data.mail.SenderFiling
import com.kayloh20.kyliemail.data.mail.BodyParser
import com.kayloh20.kyliemail.data.db.AttachmentEntity
import com.kayloh20.kyliemail.data.mail.makePreview
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import com.sun.mail.imap.protocol.IMAPProtocol
import com.kayloh20.kyliemail.data.search.SearchQuery
import com.kayloh20.kyliemail.data.search.ServerSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.mail.AuthenticationFailedException
import javax.mail.FetchProfile
import javax.mail.FolderClosedException
import javax.mail.StoreClosedException
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.UIDFolder
import javax.mail.internet.InternetAddress

/** A folder an iCloud search couldn't cover, and why. */
data class SkippedFolder(val name: String, val reason: String)

/** What an iCloud search found: the local ids of every match, and any folders it couldn't search. */
data class ServerSearchResult(val messageIds: List<Long>, val skipped: List<SkippedFolder>)

/** Every email in a folder on iCloud from one address, as File Sender found it. */
class SenderSearch(
    /** The folder's UIDVALIDITY when searched: the UIDs only mean something with it. */
    val uidValidity: Long,
    /** Newest first. */
    val uids: List<Long>,
    val unread: Set<Long>,
)

/** Why File Sender couldn't go ahead, in words for the person: not a connection problem worth retrying. */
class SenderFilingProblem(message: String) : Exception(message)

sealed interface SyncOutcome {
    data object Success : SyncOutcome
    data object NotSignedIn : SyncOutcome
    data object AuthFailed : SyncOutcome
    data class Failed(val message: String) : SyncOutcome
}

data class SyncState(
    val running: Boolean = false,
    val lastOutcome: SyncOutcome? = null,
    val lastSuccessAt: Long = 0,
)

class SyncEngine(
    private val db: MailDatabase,
    private val credentials: AccountSource,
    private val connector: ImapConnector,
    private val inlineImages: InlineImageStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val folderDao = db.folders()
    private val messageDao = db.messages()
    private val actionDao = db.actions()
    private val attachmentDao = db.attachments()

    /** Called after the inbox has been synced, so notifications can be updated. */
    var inboxListener: (suspend (FolderEntity) -> Unit)? = null
    /** Only one header sync runs at a time. */
    private val mutex = Mutex()

    /** Guards the shared connection below. */
    private val connectionLock = Mutex()
    private var store: IMAPStore? = null
    private var storeAccount: Account? = null
    @Volatile private var lastUsedAt = 0L
    /** How many callers are using the shared connection right now; it's never replaced under them. */
    private val users = java.util.concurrent.atomic.AtomicInteger()

    /** Connections opened just for keep-all-mail, so a network change cuts them too. */
    private val sideStores: MutableSet<IMAPStore> = java.util.Collections.synchronizedSet(mutableSetOf())

    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    /** Full refresh: the folder list and unread counts, the inbox, and [focusFolderId] if given. */
    suspend fun sync(focusFolderId: Long? = null): SyncOutcome {
        val outcome = syncHeaders(afterHeaders = ::refreshCounts) { store ->
            syncFolderList(store)
            listOfNotNull(
                folderDao.getByRole(FolderRole.INBOX),
                focusFolderId?.let { folderDao.getById(it) },
            ).distinctBy { it.id }
        }
        if (outcome == SyncOutcome.Success) {
            // Remove images saved for messages that have since been deleted.
            withContext(Dispatchers.IO) { runCatching { inlineImages.retainOnly(messageDao.allIds().toSet()) } }
        }
        return outcome
    }

    /** Quick refresh of a single folder, used when it is opened. */
    suspend fun syncFolder(folderId: Long): SyncOutcome = syncHeaders {
        listOfNotNull(folderDao.getById(folderId))
    }

    /** Sends queued changes (read, flag, move, delete) to the server now. */
    suspend fun flushActions(): SyncOutcome = mutex.withLock {
        if (credentials.account.value == null) return SyncOutcome.NotSignedIn
        withContext(Dispatchers.IO) { runCatchingMail { withConnection { store -> processActions(store) } } }
    }

    /** What [collectFilingExamples] read from one folder. */
    class FolderSample(val uidValidity: Long, val highestUid: Long, val examples: List<FilingExampleEntity>)

    /**
     * Reads sender, recipients and subject (never bodies) for smart filing. With [afterUid] it reads
     * only newer mail; otherwise the newest [limit] emails. Returns null if the folder is gone.
     */
    suspend fun collectFilingExamples(folderName: String, afterUid: Long, knownValidity: Long, limit: Int): FolderSample? =
        withContext(Dispatchers.IO) {
            withConnection { store ->
                val remote = store.getFolder(folderName) as IMAPFolder
                if (!remote.exists()) return@withConnection null
                remote.open(Folder.READ_ONLY)
                try {
                    val validity = remote.uidValidity
                    val count = remote.messageCount
                    val incremental = afterUid > 0 && validity == knownValidity
                    val messages: Array<Message> = when {
                        count <= 0 -> emptyArray()
                        incremental -> remote.getMessagesByUID(afterUid + 1, UIDFolder.LASTUID)
                        else -> SyncPlanner.initialSequenceRange(count, limit)?.let { remote.getMessages(it.first, it.last) } ?: emptyArray()
                    }
                    remote.fetch(
                        messages,
                        FetchProfile().apply {
                            add(FetchProfile.Item.ENVELOPE)
                            add(UIDFolder.FetchProfileItem.UID)
                        },
                    )
                    val now = System.currentTimeMillis()
                    val examples = messages.mapNotNull { message ->
                        runCatching {
                            val uid = remote.getUID(message)
                            if (incremental && uid <= afterUid) return@runCatching null
                            val sender = message.from?.firstOrNull() as? InternetAddress
                            val recipients = listOf(Message.RecipientType.TO, Message.RecipientType.CC)
                                .flatMap { type -> message.getRecipients(type)?.toList().orEmpty() }
                                .mapNotNull { (it as? InternetAddress)?.address?.lowercase() }
                            FilingExampleEntity(
                                folderName = folderName,
                                uid = uid,
                                fromAddress = sender?.address.orEmpty().lowercase(),
                                fromName = sender?.personal.orEmpty(),
                                recipients = recipients.joinToString(","),
                                subject = message.subject.orEmpty(),
                                source = ExampleSource.TRAINING,
                                createdAt = now,
                            )
                        }.getOrNull()
                    }
                    val highest = maxOf(if (incremental) afterUid else 0L, examples.maxOfOrNull { it.uid ?: 0L } ?: 0L)
                    FolderSample(validity, highest, examples)
                } finally {
                    runCatching { remote.close(false) }
                }
            }
        }

    /**
     * Downloads one part of a message (an attachment) to [target], writing to a temporary file first
     * so a broken download never leaves a half file behind.
     */
    suspend fun downloadPart(folderName: String, uid: Long, path: String, target: java.io.File) = useConnection { store ->
        val folder = store.getFolder(folderName) as IMAPFolder
        folder.open(Folder.READ_ONLY)
        try {
            val message = folder.getMessageByUID(uid) ?: throw MessagingException("The message is no longer on the server.")
            val part = findPart(message, path) ?: throw MessagingException("The attachment is no longer in the message.")
            target.parentFile?.mkdirs()
            val partial = java.io.File(target.parentFile, target.name + ".part")
            part.inputStream.use { input -> partial.outputStream().use { input.copyTo(it) } }
            if (!partial.renameTo(target)) throw IOException("Couldn't save the attachment.")
        } finally {
            runCatching { folder.close(false) }
        }
    }

    /** Finds a part by IMAP section number, such as "2" or "1.3". */
    fun findPart(message: javax.mail.Part, path: String): javax.mail.Part? {
        var current: javax.mail.Part = message
        for (index in path.split('.').map { it.toIntOrNull() ?: return null }) {
            val multipart = current.content as? javax.mail.Multipart
            current = when {
                multipart != null -> if (index in 1..multipart.count) multipart.getBodyPart(index - 1) else return null
                // A single-part message's body is section 1.
                index == 1 -> current
                else -> return null
            }
        }
        return current
    }

    /**
     * Asks iCloud to search each folder and caches the newest matches, so mail that isn't on the
     * device yet can be found. Returns the local ids of every match. Calls the server's SEARCH
     * directly: the library's own search would download a whole folder if the server refused.
     */
    suspend fun searchServer(
        terms: List<SearchQuery.ServerTerm>,
        folders: List<FolderEntity>,
        perFolder: Int,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ServerSearchResult {
        val term = ServerSearch.term(terms) ?: return ServerSearchResult(emptyList(), emptyList())
        return useConnection { store ->
            // Started fresh on every attempt, since a dropped connection retries the whole search.
            val found = mutableListOf<Long>()
            val skipped = mutableListOf<SkippedFolder>()
            for ((index, folder) in folders.withIndex()) {
                onProgress(index, folders.size)
                val reason = try {
                    searchFolder(store, folder, term, perFolder, found)
                } catch (e: FolderClosedException) {
                    throw e
                } catch (e: StoreClosedException) {
                    throw e
                } catch (e: MessagingException) {
                    "it couldn't be opened (${e.message ?: "server error"})"
                }
                if (reason != null) skipped += SkippedFolder(folder.displayName, reason)
            }
            onProgress(folders.size, folders.size)
            ServerSearchResult(found, skipped)
        }
    }

    /** Searches one folder, adding matches to [found]. Returns why it was skipped, or null if searched. */
    private suspend fun searchFolder(
        store: IMAPStore,
        folder: FolderEntity,
        term: javax.mail.search.SearchTerm,
        perFolder: Int,
        found: MutableList<Long>,
    ): String? {
        val remote = store.getFolder(folder.fullName) as IMAPFolder
        if (!remote.exists()) return "it no longer exists on iCloud"
        remote.open(Folder.READ_ONLY)
        try {
            val local = folderDao.getById(folder.id) ?: return "it's no longer on this device"
            // UIDs from an older version of the folder would be wrong; it needs a sync first.
            if (local.uidValidity != 0L && local.uidValidity != remote.uidValidity) return "it changed on iCloud and needs to sync first"
            if (local.uidValidity == 0L) folderDao.update(local.copy(uidValidity = remote.uidValidity))

            val sequenceNumbers = try {
                remote.doCommand { protocol -> (protocol as IMAPProtocol).search(term) } as? IntArray
            } catch (e: MessagingException) {
                return "iCloud couldn't run this search there (${e.message ?: "refused"})"
            } ?: return "iCloud couldn't run this search there"
            val newest = sequenceNumbers.sortedDescending().take(perFolder).toIntArray()
            if (newest.isEmpty()) return null
            val messages = remote.getMessages(newest)
            remote.fetch(messages, headerProfile())
            // Mail on its way out of the folder stays out, as everywhere else.
            val leaving = actionDao.leavingUids(folder.fullName).toSet()
            val byUid = messages.mapNotNull { m -> runCatching { remote.getUID(m) to m }.getOrNull() }.toMap().filterKeys { it !in leaving }
            messageDao.insertAll(byUid.mapNotNull { (uid, m) -> runCatching { m.toEntity(folder.id, uid) }.getOrNull() })
            found += byUid.keys.chunked(500).flatMap { messageDao.idsForUids(folder.id, it) }
            return null
        } finally {
            runCatching { remote.close(false) }
        }
    }

    /**
     * File Sender's search: every email in [folder] on iCloud from exactly [address], including mail
     * that was never downloaded. Reads envelopes and flags only.
     */
    suspend fun findFromSender(folder: FolderEntity, address: String): SenderSearch = useConnection { store ->
        val remote = store.getFolder(folder.fullName) as IMAPFolder
        if (!remote.exists()) throw SenderFilingProblem("${folder.displayName} is no longer on iCloud.")
        remote.open(Folder.READ_ONLY)
        try {
            val local = folderDao.getById(folder.id) ?: throw SenderFilingProblem("${folder.displayName} is no longer on this device.")
            // The device's UIDs for an older version of the folder would be wrong: it needs a sync first.
            if (local.uidValidity != remote.uidValidity) throw SenderFilingProblem("${folder.displayName} changed on iCloud. Refresh, then try again.")
            val matches = SenderFiling.find(remote, address)
            SenderSearch(remote.uidValidity, matches.map { it.uid }, matches.filter { it.unread }.map { it.uid }.toSet())
        } finally {
            runCatching { remote.close(false) }
        }
    }

    /**
     * One pass of "keep all mail on this device", until [deadline]: first every folder's older
     * headers, then the text of every email, newest first. Returns true while work remains. It can
     * stop at any point and pick up where it left off, because progress lives in the database.
     */
    suspend fun keepAllPass(
        folders: List<FolderEntity>,
        deadline: Long,
        reconcileDue: (FolderEntity) -> Boolean,
        onReconciled: (FolderEntity) -> Unit,
    ): Boolean = withSideConnection { store ->
        fun timeUp() = System.currentTimeMillis() >= deadline
        for (folder in folders) {
            if (timeUp()) return@withSideConnection true
            var local = folderDao.getById(folder.id) ?: continue
            if (local.highestUid == 0L) {
                syncMessages(store, local)
                local = folderDao.getById(folder.id) ?: continue
            }
            if (reconcileDue(local)) {
                removeVanished(store, local)
                onReconciled(local)
            }
            while (!timeUp() && backfillHeaders(store, local, HEADER_BATCH) > 0) Unit
        }
        for (folder in folders) {
            while (true) {
                if (timeUp()) return@withSideConnection true
                val batch = messageDao.needingText(folder.id, TEXT_BATCH)
                if (batch.isEmpty()) break
                downloadSearchText(store, folder, batch)
            }
        }
        false
    }

    /** Adds up to [batch] headers older than the oldest cached one. Returns how many were added. */
    private suspend fun backfillHeaders(store: IMAPStore, folder: FolderEntity, batch: Int): Int {
        val oldest = messageDao.oldestUid(folder.id) ?: return 0
        val remote = store.getFolder(folder.fullName) as IMAPFolder
        if (!remote.exists()) return 0
        remote.open(Folder.READ_ONLY)
        try {
            if (remote.uidValidity != folder.uidValidity) return 0
            // Find where the oldest cached message sits, then read the batch just before it by position.
            val position = remote.getMessageByUID(oldest)?.messageNumber
            val older: Array<Message> = when {
                position == null -> remote.getMessagesByUID(1, oldest - 1).takeLast(batch).toTypedArray()
                position <= 1 -> emptyArray()
                else -> remote.getMessages(maxOf(1, position - batch), position - 1)
            }
            if (older.isEmpty()) return 0
            remote.fetch(older, headerProfile())
            val entities = older.mapNotNull { m ->
                runCatching { remote.getUID(m).takeIf { it < oldest }?.let { uid -> m.toEntity(folder.id, uid) } }.getOrNull()
            }
            // Filed mail still on its way out (File Sender files old mail too) mustn't come back meanwhile.
            val leaving = actionDao.leavingUids(folder.fullName).toSet()
            messageDao.insertAll(entities.filter { it.uid !in leaving })
            return entities.size
        } finally {
            runCatching { remote.close(false) }
        }
    }

    /** Forgets cached messages deleted on the server, across the whole folder rather than the newest ones. */
    private suspend fun removeVanished(store: IMAPStore, folder: FolderEntity) {
        val remote = store.getFolder(folder.fullName) as IMAPFolder
        if (!remote.exists()) return
        remote.open(Folder.READ_ONLY)
        try {
            if (remote.uidValidity != folder.uidValidity) return
            val all = remote.messages
            remote.fetch(all, FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID) })
            // A UID that couldn't be read must stop this, not count as deleted.
            val onServer = all.map { remote.getUID(it) }.toHashSet()
            val gone = messageDao.allUids(folder.id).filter { it !in onServer }
            gone.chunked(500).forEach { messageDao.deleteUids(folder.id, it) }
        } finally {
            runCatching { remote.close(false) }
        }
    }

    /**
     * Downloads just the text of new mail about to be announced, so its notification can show a
     * preview and offer to copy a sign-in code. Skips mail whose text is already here.
     */
    suspend fun loadTextForNotifications(messageIds: List<Long>): SyncOutcome = withContext(Dispatchers.IO) {
        if (credentials.account.value == null) return@withContext SyncOutcome.NotSignedIn
        val missing = messageDao.getByIds(messageIds).filter { !it.bodyLoaded && !it.textIndexed }
        if (missing.isEmpty()) return@withContext SyncOutcome.Success
        runCatchingMail {
            withConnection { store ->
                for ((folderId, messages) in missing.groupBy { it.folderId }) {
                    val folder = folderDao.getById(folderId) ?: continue
                    downloadSearchText(store, folder, messages)
                }
            }
        }
    }

    /** Downloads just the text of [messages] for search: never attachments, and never marks them read. */
    private suspend fun downloadSearchText(store: IMAPStore, folder: FolderEntity, messages: List<MessageEntity>) {
        val remote = store.getFolder(folder.fullName) as IMAPFolder
        if (!remote.exists()) return
        remote.open(Folder.READ_ONLY)
        try {
            val onServer = remote.getMessagesByUID(messages.map { it.uid }.toLongArray())
            // The structure first, in one request, so only the text parts are fetched afterwards.
            remote.fetch(
                onServer.filterNotNull().toTypedArray(),
                FetchProfile().apply {
                    add(FetchProfile.Item.CONTENT_INFO)
                    add(UIDFolder.FetchProfileItem.UID)
                },
            )
            messages.zip(onServer.toList()).forEach { (local, server) ->
                val text = if (server == null) null else try {
                    BodyParser.searchText(server)?.take(MAX_SEARCH_TEXT)
                } catch (e: FolderClosedException) {
                    throw e
                } catch (e: MessagingException) {
                    null
                } catch (e: IOException) {
                    null
                }
                // Marked done even without text (an image-only email, say), so it isn't fetched again.
                messageDao.setSearchText(local.id, text, makePreview(text, null))
            }
        } finally {
            runCatching { remote.close(false) }
        }
    }

    /**
     * Runs [block] on a connection of its own, for long background work that shouldn't tie up
     * the connection everything else uses.
     */
    private suspend fun <T> withSideConnection(block: suspend (IMAPStore) -> T): T = withContext(Dispatchers.IO) {
        val account = credentials.account.value ?: throw AuthenticationFailedException("Not signed in")
        val side = connector.connect(account.username, account.password)
        sideStores += side
        try {
            block(side)
        } finally {
            sideStores -= side
            closeQuietly(side)
        }
    }

    /** Logs out in the background, then cuts the connection, so a quiet one can't hold anyone up. */
    private fun closeQuietly(old: IMAPStore) {
        Thread {
            runCatching { old.close() }
            connector.kill(old)
        }.apply { isDaemon = true }.start()
    }

    /** Runs [block] on the shared IMAP connection, reconnecting once if it has gone stale. */
    suspend fun <T> useConnection(block: suspend (IMAPStore) -> T): T = withContext(Dispatchers.IO) { withConnection(block) }

    /** Runs [block] while no sync is in progress, for changes that must not interleave with one. */
    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }

    /** Downloads one message's body if it is not cached yet. */
    suspend fun loadBody(messageId: Long): SyncOutcome = withContext(Dispatchers.IO) {
        val message = messageDao.getById(messageId) ?: return@withContext SyncOutcome.Success
        if (message.bodyLoaded) return@withContext SyncOutcome.Success
        if (credentials.account.value == null) return@withContext SyncOutcome.NotSignedIn
        val folder = folderDao.getById(message.folderId) ?: return@withContext SyncOutcome.Success
        runCatchingMail {
            withConnection { store ->
                withOpenFolder(store, folder) { remote -> downloadBodies(remote, listOf(message)) }
            }
        }
    }

    /**
     * Cuts every connection, for when the phone changed networks (Wi-Fi to cellular, say) or the
     * person pressed refresh. Connections made on an old network go quiet rather than failing, so
     * anything waiting on one fails at once and retries on a fresh connection, instead of everyone
     * waiting out a timeout.
     */
    fun startOver() {
        store?.let(connector::kill)
        synchronized(sideStores) { sideStores.toList() }.forEach(connector::kill)
    }

    /** Closes the shared connection, for example on sign-out. */
    suspend fun disconnect() = withContext(Dispatchers.IO) {
        connectionLock.withLock {
            store?.let(::closeQuietly)
            store = null
            storeAccount = null
        }
    }

    /**
     * Syncs message headers for the folders [pickFolders] returns, then downloads recent bodies.
     * The list is up to date as soon as the headers are in; bodies follow without blocking other syncs.
     */
    private suspend fun syncHeaders(
        afterHeaders: (suspend (IMAPStore) -> Unit)? = null,
        pickFolders: suspend (IMAPStore) -> List<FolderEntity>,
    ): SyncOutcome {
        var synced: List<FolderEntity> = emptyList()
        val outcome = mutex.withLock {
            if (credentials.account.value == null) return SyncOutcome.NotSignedIn
            _state.update { it.copy(running = true) }
            val result = withContext(Dispatchers.IO) {
                runCatchingMail {
                    withConnection { store ->
                        // Local changes go first, so the sync doesn't undo them.
                        processActions(store)
                        val targets = pickFolders(store)
                        for (folder in targets) syncMessages(store, folder)
                        synced = targets
                    }
                }
            }
            _state.update {
                SyncState(
                    running = false,
                    lastOutcome = result,
                    lastSuccessAt = if (result == SyncOutcome.Success) System.currentTimeMillis() else it.lastSuccessAt,
                )
            }
            result
        }
        if (outcome == SyncOutcome.Success) {
            synced.firstOrNull { it.role == FolderRole.INBOX }?.let { inbox ->
                folderDao.getById(inbox.id)?.let { runCatching { inboxListener?.invoke(it) } }
            }
        }
        if (outcome == SyncOutcome.Success && afterHeaders != null) {
            withContext(Dispatchers.IO) { runCatchingMail { withConnection { store -> afterHeaders(store) } } }
        }
        if (outcome == SyncOutcome.Success && synced.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                runCatchingMail { withConnection { store -> for (folder in synced) prefetchBodies(store, folder) } }
            }
        }
        return outcome
    }

    /**
     * Runs [block] on the shared connection, opening one if needed. If the connection turns out
     * to be dead (after sleep or a network change, say), it reconnects and tries once more.
     */
    private suspend fun <T> withConnection(block: suspend (IMAPStore) -> T): T {
        val account = credentials.account.value ?: throw AuthenticationFailedException("Not signed in")
        return try {
            attempt(account, block)
        } catch (e: AuthenticationFailedException) {
            throw e
        } catch (e: MessagingException) {
            dropConnection()
            attempt(account, block)
        } catch (e: IOException) {
            dropConnection()
            attempt(account, block)
        }
    }

    /**
     * One go at [block]. JavaMail reports a connection that was closed under it (by a refresh or
     * a network change starting over) as IllegalStateException ("Not connected", "Folder is not
     * Open"); here it becomes an ordinary connection error, retried and reported like any other,
     * rather than crashing whoever asked.
     */
    private suspend fun <T> attempt(account: Account, block: suspend (IMAPStore) -> T): T = try {
        using(connection(account), block)
    } catch (e: IllegalStateException) {
        throw MessagingException("The connection to iCloud was interrupted.", e)
    }

    private suspend fun <T> using(connected: IMAPStore, block: suspend (IMAPStore) -> T): T {
        users.incrementAndGet()
        try {
            return block(connected)
        } finally {
            lastUsedAt = clock()
            users.decrementAndGet()
        }
    }

    private suspend fun connection(account: Account): IMAPStore = connectionLock.withLock {
        val current = store
        // A connection left unused for a while has often died quietly (the phone slept, changed
        // networks, or a router forgot it), and checking it means waiting out a timeout. Logging in
        // again takes a second, so don't bother checking: start over.
        val fresh = users.get() > 0 || clock() - lastUsedAt < TRUST_UNUSED_MS
        // isConnected sends a NOOP, so a connection that died recently is caught here.
        if (current != null && storeAccount == account && fresh && current.isConnected) return current
        current?.let(::closeQuietly)
        store = null
        connector.connect(account.username, account.password).also {
            store = it
            storeAccount = account
            lastUsedAt = clock()
        }
    }

    private suspend fun dropConnection() = connectionLock.withLock {
        store?.let(::closeQuietly)
        store = null
        storeAccount = null
    }

    /**
     * The folder list, from a single question to the server. Message counts come separately in
     * [refreshCounts], since asking about every folder takes a while with many folders.
     */
    /**
     * Unread and total counts for every folder, one STATUS each. Runs after the spinner has
     * stopped, so the mail itself isn't kept waiting on the sidebar.
     */
    private suspend fun refreshCounts(store: IMAPStore) {
        for (folder in folderDao.getAll()) {
            if (!folder.selectable) continue
            val status = (store.getFolder(folder.fullName) as IMAPFolder).doCommand { protocol ->
                protocol.status(folder.fullName, arrayOf("MESSAGES", "UNSEEN"))
            } as? com.sun.mail.imap.protocol.Status ?: continue
            val current = folderDao.getById(folder.id) ?: continue
            if (current.unreadCount != status.unseen || current.totalCount != status.total) {
                folderDao.update(current.copy(unreadCount = maxOf(status.unseen, 0), totalCount = maxOf(status.total, 0)))
            }
        }
    }

    private suspend fun syncFolderList(store: IMAPStore) {
        val known = folderDao.getAll().associateBy { it.fullName }
        val remote = store.defaultFolder.list("*").filterIsInstance<IMAPFolder>().map { folder ->
            val attributes = folder.attributes.toList()
            val selectable = attributes.none { it.equals("\\Noselect", ignoreCase = true) } &&
                (folder.type and Folder.HOLDS_MESSAGES) != 0
            // Keep the last known counts until refreshCounts catches up.
            val unread = known[folder.fullName]?.unreadCount ?: 0
            val total = known[folder.fullName]?.totalCount ?: 0
            val separator = runCatching { folder.separator }.getOrDefault('/')
            val role = FolderRole.detect(folder.fullName, attributes)
            FolderEntity(
                fullName = folder.fullName,
                displayName = FolderRole.displayName(role, folder.name),
                role = role,
                depth = folder.fullName.count { it == separator },
                selectable = selectable,
                sortOrder = role.sortOrder,
                unreadCount = maxOf(unread, 0),
                totalCount = maxOf(total, 0),
            )
        }

        db.withTransaction {
            val local = folderDao.getAll().associateBy { it.fullName }
            for (folder in remote) {
                val existing = local[folder.fullName]
                if (existing == null) {
                    folderDao.insert(folder)
                } else {
                    folderDao.update(
                        existing.copy(
                            displayName = folder.displayName,
                            role = folder.role,
                            depth = folder.depth,
                            selectable = folder.selectable,
                            sortOrder = folder.sortOrder,
                            unreadCount = folder.unreadCount,
                            totalCount = folder.totalCount,
                        ),
                    )
                }
            }
            val remoteNames = remote.map { it.fullName }.toSet()
            val gone = local.values.filter { it.fullName !in remoteNames }.map { it.id }
            if (gone.isNotEmpty()) folderDao.deleteByIds(gone)
        }
    }

    private suspend fun syncMessages(store: IMAPStore, folder: FolderEntity) = withOpenFolder(store, folder) { remote ->
        var local = folderDao.getById(folder.id) ?: return@withOpenFolder
        val serverValidity = remote.uidValidity

        // A new UIDVALIDITY means every UID we have is meaningless, so start the folder over.
        if (local.uidValidity != serverValidity) {
            messageDao.deleteAllInFolder(local.id)
            local = local.copy(uidValidity = serverValidity, highestUid = 0)
        }

        val count = remote.messageCount
        if (count <= 0) {
            messageDao.deleteAllInFolder(local.id)
            folderDao.update(local.copy(lastSyncedAt = System.currentTimeMillis()))
            return@withOpenFolder
        }

        // 1. New mail.
        val candidates: Array<Message> = if (local.highestUid == 0L) {
            val range = SyncPlanner.initialSequenceRange(count, INITIAL_WINDOW) ?: IntRange.EMPTY
            if (range.isEmpty()) emptyArray() else remote.getMessages(range.first, range.last)
        } else {
            remote.getMessagesByUID(local.highestUid + 1, UIDFolder.LASTUID)
        }
        remote.fetch(candidates, headerProfile())
        val byUid = candidates.mapNotNull { message ->
            runCatching { remote.getUID(message) to message }.getOrNull()
        }.toMap()
        val newUids = SyncPlanner.newUids(byUid.keys, local.highestUid)
        // Mail File Sender is filing can be newer than the last sync: it's leaving, so leave it out.
        // (Undo brings it back: the newest messages are refilled below.)
        val leaving = actionDao.leavingUids(local.fullName).toSet()
        val newEntities = newUids.filter { it !in leaving }.mapNotNull { uid ->
            runCatching { byUid.getValue(uid).toEntity(local.id, uid) }.getOrNull()
        }
        messageDao.insertAll(newEntities)
        val highest = maxOf(local.highestUid, newUids.maxOrNull() ?: 0L)

        // 1b. The newest messages must all be here. Anything missing (lost to an interrupted sync,
        // say) is fetched again, so the local copy repairs itself.
        if (local.highestUid != 0L) refillNewest(remote, local, count)

        // 2. Flag changes and deletions for everything we hold.
        val localFlags = messageDao.localFlags(local.id, FLAG_WINDOW)
        if (localFlags.isNotEmpty()) {
            val oldest = localFlags.minOf { it.uid }
            val serverMessages = remote.getMessagesByUID(oldest, UIDFolder.LASTUID)
            remote.fetch(
                serverMessages,
                FetchProfile().apply {
                    add(FetchProfile.Item.FLAGS)
                    add(UIDFolder.FetchProfileItem.UID)
                },
            )
            // Every message must be accounted for. Skipping one that failed to read (say, because the
            // connection was cut) would make it look deleted, and it would be removed here.
            val serverFlags = serverMessages.associate { message ->
                remote.getUID(message) to ServerFlags(
                    isSeen = message.isSet(Flags.Flag.SEEN),
                    isFlagged = message.isSet(Flags.Flag.FLAGGED),
                    isAnswered = message.isSet(Flags.Flag.ANSWERED),
                )
            }

            val vanished = SyncPlanner.vanished(localFlags.map { it.uid }, serverFlags.keys)
            // Messages with changes still queued keep their local flags until the queue catches up.
            val pending = actionDao.pendingUids(local.fullName).toSet()
            val changed = SyncPlanner.changedFlags(localFlags.filter { it.uid !in pending }, serverFlags)
            db.withTransaction {
                vanished.chunked(500).forEach { messageDao.deleteUids(local.id, it) }
                for ((uid, flags) in changed) {
                    messageDao.updateFlags(local.id, uid, flags.isSeen, flags.isFlagged, flags.isAnswered)
                }
            }
        }

        val unread = runCatching { remote.unreadMessageCount }.getOrDefault(local.unreadCount)
        folderDao.update(
            local.copy(
                highestUid = highest,
                lastSyncedAt = System.currentTimeMillis(),
                unreadCount = maxOf(unread, 0),
                totalCount = count,
            ),
        )
    }

    private suspend fun refillNewest(remote: IMAPFolder, folder: FolderEntity, count: Int) {
        val range = SyncPlanner.initialSequenceRange(count, INITIAL_WINDOW) ?: return
        val window = remote.getMessages(range.first, range.last)
        remote.fetch(window, FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID) })
        val byUid = window.associateBy { remote.getUID(it) }
        val have = byUid.keys.toList().chunked(500).flatMap { messageDao.existingUids(folder.id, it) }.toSet()
        // Messages being moved or deleted from here are missing on purpose.
        val pending = actionDao.pendingUids(folder.fullName).toSet()
        val missing = byUid.filterKeys { it !in have && it !in pending }
        if (missing.isEmpty()) return
        remote.fetch(missing.values.toTypedArray(), headerProfile())
        messageDao.insertAll(missing.mapNotNull { (uid, message) -> runCatching { message.toEntity(folder.id, uid) }.getOrNull() })
    }

    /**
     * Replays queued actions. Flag changes go one by one, in order; moves go many to a command, so
     * filing a thousand emails from one sender takes ten commands rather than a thousand. Actions
     * that keep failing are dropped and the local copy is repaired.
     */
    private suspend fun processActions(store: IMAPStore) {
        val actions = actionDao.ready(System.currentTimeMillis())
        if (actions.isEmpty()) return
        for ((folderName, group) in actions.groupBy { it.folderName }) {
            val remote = store.getFolder(folderName) as IMAPFolder
            if (!remote.exists()) {
                group.forEach { giveUp(it) }
                continue
            }
            remote.open(Folder.READ_WRITE)
            try {
                // The folder was rebuilt since: nothing left to do for these.
                val (current, stale) = group.partition { it.uidValidity == remote.uidValidity }
                stale.map { it.id }.chunked(500).forEach { actionDao.deleteAll(it) }
                for (action in current.filter { it.type != ActionType.MOVE }) applyOne(store, remote, action)
                for ((_, sameTarget) in current.filter { it.type == ActionType.MOVE }.groupBy { it.targetFolderName }) {
                    for (batch in sameTarget.chunked(SenderFiling.CHUNK)) moveBatch(store, remote, batch)
                }
            } finally {
                runCatching { remote.close(false) }
            }
        }
    }

    /** Sends one action. A message that's already gone needs nothing more. */
    private suspend fun applyOne(store: IMAPStore, remote: IMAPFolder, action: PendingAction) {
        try {
            val message = remote.getMessageByUID(action.uid)
            if (message != null && !message.isExpunged) apply(store, remote, message, action)
            actionDao.delete(action.id)
        } catch (e: FolderClosedException) {
            throw e
        } catch (e: StoreClosedException) {
            throw e
        } catch (e: MessagingException) {
            if (action.attempts + 1 >= MAX_ATTEMPTS) giveUp(action) else actionDao.countAttempt(action.id)
        }
    }

    /**
     * Moves [batch] (one folder, one destination) with a single command. If iCloud refuses the
     * group, each is tried on its own, so one troublesome message can't hold up the rest.
     */
    private suspend fun moveBatch(store: IMAPStore, remote: IMAPFolder, batch: List<PendingAction>) {
        if (batch.size == 1) return applyOne(store, remote, batch.single())
        try {
            val targetName = batch.first().targetFolderName ?: throw MessagingException("No target folder")
            val target = store.getFolder(targetName)
            if (!target.exists()) throw MessagingException("Folder $targetName no longer exists")
            // One request finds them all; ones already gone come back as null.
            val messages = remote.getMessagesByUID(batch.map { it.uid }.toLongArray())
                .filterNotNull().filter { !it.isExpunged }.toTypedArray()
            if (messages.isNotEmpty()) move(store, remote, messages, target)
            actionDao.deleteAll(batch.map { it.id })
        } catch (e: FolderClosedException) {
            throw e
        } catch (e: StoreClosedException) {
            throw e
        } catch (e: MessagingException) {
            for (action in batch) applyOne(store, remote, action)
        }
    }

    private fun apply(store: IMAPStore, folder: IMAPFolder, message: Message, action: PendingAction) {
        when (action.type) {
            ActionType.MARK_READ -> message.setFlag(Flags.Flag.SEEN, true)
            ActionType.MARK_UNREAD -> message.setFlag(Flags.Flag.SEEN, false)
            ActionType.FLAG -> message.setFlag(Flags.Flag.FLAGGED, true)
            ActionType.UNFLAG -> message.setFlag(Flags.Flag.FLAGGED, false)
            ActionType.MOVE -> {
                val target = store.getFolder(action.targetFolderName ?: throw MessagingException("No target folder"))
                if (!target.exists()) throw MessagingException("Folder ${action.targetFolderName} no longer exists")
                move(store, folder, arrayOf(message), target)
            }
            ActionType.DELETE_PERMANENTLY -> removeForGood(store, folder, arrayOf(message))
        }
    }

    private fun move(store: IMAPStore, folder: IMAPFolder, messages: Array<Message>, target: Folder) {
        if (store.hasCapability("MOVE")) {
            folder.moveMessages(messages, target)
        } else {
            folder.copyMessages(messages, target)
            removeForGood(store, folder, messages)
        }
    }

    private fun removeForGood(store: IMAPStore, folder: IMAPFolder, messages: Array<Message>) {
        folder.setFlags(messages, Flags(Flags.Flag.DELETED), true)
        // UID EXPUNGE removes just these; plain EXPUNGE would also purge others marked deleted.
        if (store.hasCapability("UIDPLUS")) folder.expunge(messages) else folder.expunge()
    }

    private suspend fun giveUp(action: PendingAction) {
        actionDao.delete(action.id)
        if (action.type == ActionType.MOVE || action.type == ActionType.DELETE_PERMANENTLY) {
            // The message was removed locally but is still on the server: make the next sync fetch it again.
            folderDao.lowerHighestUid(action.folderName, action.uid - 1)
        }
        // Flag changes need no repair; the next sync takes the server's flags.
    }

    private suspend fun prefetchBodies(store: IMAPStore, folder: FolderEntity) {
        val pending = messageDao.withoutBody(folder.id, PREFETCH_BODIES)
        if (pending.isEmpty()) return
        withOpenFolder(store, folder) { remote -> downloadBodies(remote, pending) }
    }

    private suspend fun downloadBodies(remote: IMAPFolder, messages: List<MessageEntity>) {
        for (message in messages) {
            val serverMessage = runCatching { remote.getMessageByUID(message.uid) }.getOrNull() ?: continue
            val body = runCatching { BodyParser.parse(serverMessage) }.getOrNull() ?: continue
            runCatching { inlineImages.save(message.id, body.inlineImages) }
            db.withTransaction {
                attachmentDao.deleteFor(message.id)
                attachmentDao.insertAll(
                    body.attachments.map {
                        AttachmentEntity(
                            messageId = message.id,
                            path = it.path,
                            filename = it.filename,
                            mimeType = it.mimeType,
                            size = it.size,
                            inBody = it.inBody,
                        )
                    },
                )
                messageDao.setBody(message.id, body.text, body.html, makePreview(body.text, body.html), body.attachments.isNotEmpty())
            }
        }
    }

    private inline fun withOpenFolder(store: IMAPStore, folder: FolderEntity, block: (IMAPFolder) -> Unit) {
        val remote = store.getFolder(folder.fullName) as IMAPFolder
        if (!remote.exists()) return
        remote.open(Folder.READ_ONLY)
        try {
            block(remote)
        } finally {
            runCatching { remote.close(false) }
        }
    }

    private inline fun runCatchingMail(block: () -> Unit): SyncOutcome = try {
        block()
        SyncOutcome.Success
    } catch (e: AuthenticationFailedException) {
        SyncOutcome.AuthFailed
    } catch (e: MessagingException) {
        SyncOutcome.Failed(describe(e))
    } catch (e: IOException) {
        SyncOutcome.Failed(describe(e))
    } catch (e: IllegalStateException) {
        // The connection was closed under this work twice over; never worth crashing the app for.
        SyncOutcome.Failed("The connection to iCloud was interrupted. Try again.")
    }

    private fun describe(e: Exception): String {
        val root = generateSequence<Throwable>(e) { it.cause }.last()
        return when (root) {
            is java.net.UnknownHostException -> "No internet connection."
            is java.net.SocketTimeoutException -> "iCloud took too long to respond."
            else -> root.message?.takeIf { it.isNotBlank() } ?: "Couldn't sync with iCloud."
        }
    }

    private fun headerProfile() = FetchProfile().apply {
        add(FetchProfile.Item.ENVELOPE)
        add(FetchProfile.Item.FLAGS)
        add(FetchProfile.Item.CONTENT_INFO)
        add(UIDFolder.FetchProfileItem.UID)
    }

    private companion object {
        /** A connection unused for longer than this is replaced rather than checked. */
        const val TRUST_UNUSED_MS = 3 * 60_000L
        const val INITIAL_WINDOW = 200
        const val PREFETCH_BODIES = 25
        const val MAX_ATTEMPTS = 5

        /** How many of a folder's newest cached messages have their flags and deletions checked each sync. */
        const val FLAG_WINDOW = 1000
        private const val HEADER_BATCH = 500
        private const val TEXT_BATCH = 50
        private const val MAX_SEARCH_TEXT = 100_000
    }
}

private fun Message.toEntity(folderId: Long, uid: Long): MessageEntity {
    val sender = runCatching { from?.firstOrNull() as? InternetAddress }.getOrNull()
    val sent = runCatching { sentDate?.time }.getOrNull()
    val received = runCatching { receivedDate?.time }.getOrNull()
    return MessageEntity(
        folderId = folderId,
        uid = uid,
        messageIdHeader = runCatching { (this as? javax.mail.internet.MimeMessage)?.messageID }.getOrNull(),
        subject = runCatching { subject }.getOrNull().orEmpty(),
        fromName = sender?.personal?.takeIf { it.isNotBlank() } ?: sender?.address.orEmpty(),
        fromAddress = sender?.address.orEmpty(),
        toList = formatAddresses(runCatching { getRecipients(Message.RecipientType.TO) }.getOrNull()),
        ccList = formatAddresses(runCatching { getRecipients(Message.RecipientType.CC) }.getOrNull()),
        sentAt = sent ?: received ?: 0L,
        receivedAt = received ?: sent ?: 0L,
        isSeen = isSet(Flags.Flag.SEEN),
        isFlagged = isSet(Flags.Flag.FLAGGED),
        isAnswered = isSet(Flags.Flag.ANSWERED),
        hasAttachments = runCatching { isMimeType("multipart/mixed") }.getOrDefault(false),
    )
}

private fun formatAddresses(addresses: Array<javax.mail.Address>?): String =
    addresses.orEmpty().joinToString(", ") { address ->
        val internet = address as? InternetAddress
        when {
            internet == null -> address.toString()
            internet.personal.isNullOrBlank() -> internet.address.orEmpty()
            else -> "${internet.personal} <${internet.address}>"
        }
    }
