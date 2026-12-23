package com.kayloh20.kyliemail.data

import androidx.room.withTransaction
import com.kayloh20.kyliemail.data.db.ActionType
import com.kayloh20.kyliemail.data.db.AttachmentEntity
import com.kayloh20.kyliemail.data.db.MailDatabase
import com.kayloh20.kyliemail.data.db.MessageEntity
import com.kayloh20.kyliemail.data.db.PendingAction
import com.kayloh20.kyliemail.data.filing.FilingEngine
import com.kayloh20.kyliemail.data.mail.SenderFiling
import com.kayloh20.kyliemail.data.sync.ActionPlanner
import com.kayloh20.kyliemail.data.sync.SenderFilingProblem
import com.kayloh20.kyliemail.data.sync.SenderSearch
import com.kayloh20.kyliemail.data.sync.SyncEngine
import com.kayloh20.kyliemail.data.sync.SyncOutcome
import com.kayloh20.kyliemail.data.sync.UserAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.io.IOException
import javax.mail.AuthenticationFailedException
import javax.mail.MessagingException

/** What [MailActions.undo] needs to put things back. */
class UndoToken internal constructor(
    internal val actionIds: List<Long>,
    internal val removed: List<MessageEntity>,
    internal val filingExampleIds: List<Long> = emptyList(),
    internal val attachments: List<AttachmentEntity> = emptyList(),
    /** Unread counts to give back, by folder id; when null, worked out from [removed]. */
    internal val unread: Map<Long, Int>? = null,
)

data class ActionResult(
    /** How many messages the action applied to. */
    val applied: Int,
    /** Present when the action removed messages and can still be undone. */
    val undo: UndoToken?,
    /** Where the messages went, for moves and archives. */
    val targetName: String? = null,
)

/** A File Sender's moves in the queue: actions numbered [first] to [last], queued together. */
data class SenderBatch(val first: Long, val last: Long, val total: Int)

/** What File Sender did. */
sealed interface SenderFilingResult {
    /** Queued, held for Undo, then sent in groups. */
    data class Queued(
        val count: Int,
        val targetName: String,
        val undo: UndoToken,
        val batch: SenderBatch,
    ) : SenderFilingResult

    data class Failed(val message: String) : SenderFilingResult
}

/**
 * Applies a user's change to the local database right away and queues it for the server,
 * so it works offline and the UI never waits on the network. Moves and deletes made in the
 * app are held for [UNDO_WINDOW_MS] before they are sent, so they can be undone.
 */
class MailActions(
    private val db: MailDatabase,
    private val syncEngine: SyncEngine,
    private val scope: CoroutineScope,
    private val moveHistory: MoveHistory,
    private val filing: FilingEngine,
    private val onMessageHandled: (messageId: Long) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val folderDao = db.folders()
    private val messageDao = db.messages()
    private val actionDao = db.actions()
    private val attachmentDao = db.attachments()
    private var flushJob: Job? = null
    @Volatile private var flushAgain = false

    suspend fun perform(messageId: Long, action: UserAction): Boolean =
        perform(listOf(messageId), action, undoable = false).applied > 0

    /**
     * Applies [action] to [messageIds]. For [UserAction.MOVE], [targetFolderId] names the destination.
     * With [undoable], removals are held back so the returned token can undo them.
     */
    suspend fun perform(
        messageIds: List<Long>,
        action: UserAction,
        targetFolderId: Long? = null,
        undoable: Boolean = true,
    ): ActionResult {
        val folders = folderDao.getAll()
        val roles = folders.filter { it.selectable }.map { it.role }.toSet()
        val chosenTarget = targetFolderId?.let { id -> folders.firstOrNull { it.id == id && it.selectable } }
        if (action == UserAction.MOVE && chosenTarget == null) return ActionResult(0, null)

        val actionIds = mutableListOf<Long>()
        val removed = mutableListOf<MessageEntity>()
        val removedAttachments = mutableListOf<AttachmentEntity>()
        val handled = mutableListOf<Long>()
        var targetName: String? = null
        var targetFullName: String? = null
        val now = clock()

        db.withTransaction {
            for (message in messageDao.getByIds(messageIds)) {
                val folder = folders.firstOrNull { it.id == message.folderId } ?: continue
                val plan = ActionPlanner.plan(action, folder.role, roles) ?: continue
                val target = chosenTarget ?: plan.targetRole?.let { role -> folders.firstOrNull { it.role == role } }
                if (plan.type == ActionType.MOVE && (target == null || target.id == folder.id)) continue

                // Skip flag changes that are already true.
                val noOp = when (plan.type) {
                    ActionType.MARK_READ -> message.isSeen
                    ActionType.MARK_UNREAD -> !message.isSeen
                    ActionType.FLAG -> message.isFlagged
                    ActionType.UNFLAG -> !message.isFlagged
                    else -> false
                }
                if (noOp) continue

                when (plan.type) {
                    ActionType.MARK_READ -> {
                        messageDao.setSeen(message.id, true)
                        folderDao.adjustUnread(folder.id, -1)
                        handled += message.id
                    }
                    ActionType.MARK_UNREAD -> {
                        messageDao.setSeen(message.id, false)
                        folderDao.adjustUnread(folder.id, 1)
                    }
                    ActionType.FLAG -> messageDao.setFlagged(message.id, true)
                    ActionType.UNFLAG -> messageDao.setFlagged(message.id, false)
                    ActionType.MOVE, ActionType.DELETE_PERMANENTLY -> {
                        // Kept for Undo: deleting the message also deletes its attachment list.
                        removedAttachments += attachmentDao.forMessage(message.id)
                        messageDao.deleteById(message.id)
                        if (!message.isSeen) folderDao.adjustUnread(folder.id, -1)
                        removed += message
                        handled += message.id
                    }
                }
                targetName = target?.displayName
                if (plan.type == ActionType.MOVE && action != UserAction.DELETE) targetFullName = target?.fullName
                actionIds += actionDao.insert(
                    PendingAction(
                        type = plan.type,
                        folderName = folder.fullName,
                        uidValidity = folder.uidValidity,
                        uid = message.uid,
                        targetFolderName = target?.fullName,
                        createdAt = now,
                        notBefore = if (undoable && plan.removesFromFolder) now + UNDO_WINDOW_MS else 0,
                    ),
                )
            }
        }

        if (actionIds.isEmpty()) return ActionResult(0, null)
        handled.forEach(onMessageHandled)
        if (action == UserAction.MOVE) chosenTarget?.let { moveHistory.record(it.fullName) }
        // Filing a message teaches smart filing where this kind of mail goes.
        val learned = targetFullName?.let { filing.recordMoves(removed, it) }.orEmpty()

        val held = undoable && removed.isNotEmpty()
        if (held) {
            // Send once the undo window has passed. If the app is closed first, the next sync sends it.
            scope.launch {
                delay(UNDO_WINDOW_MS + 250)
                requestFlush()
            }
        } else {
            requestFlush()
        }
        return ActionResult(actionIds.size, if (held) UndoToken(actionIds, removed, learned, removedAttachments) else null, targetName)
    }

    /**
     * File Sender: files every email in [messageId]'s folder from its sender into [targetFolderId].
     * iCloud finds them, so mail that was never downloaded goes too. Like any move it happens on
     * the device at once, waits [UNDO_WINDOW_MS] for Undo, then goes to iCloud in groups; follow it
     * with [remaining].
     *
     * Safe alongside everything else: the search is a snapshot, so mail arriving afterwards stays;
     * mail already on its way somewhere is left to that; and syncs leave queued mail out of the
     * folder until it has gone.
     */
    suspend fun fileSender(messageId: Long, targetFolderId: Long): SenderFilingResult {
        val message = messageDao.getById(messageId) ?: return SenderFilingResult.Failed("That email is gone.")
        val address = message.fromAddress.trim()
        if (address.isEmpty()) return SenderFilingResult.Failed("This email has no sender address to file by.")
        val folders = folderDao.getAll()
        val folder = folders.firstOrNull { it.id == message.folderId } ?: return SenderFilingResult.Failed("That email's folder is gone.")
        val target = folders.firstOrNull { it.id == targetFolderId && it.selectable } ?: return SenderFilingResult.Failed("That folder is gone.")
        if (target.id == folder.id) return SenderFilingResult.Failed("They're already in ${target.displayName}.")
        val sender = message.fromName.ifBlank { address }

        val found: SenderSearch = try {
            syncEngine.findFromSender(folder, address)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SenderFilingProblem) {
            return SenderFilingResult.Failed(e.message ?: "Couldn't file mail from $sender.")
        } catch (e: AuthenticationFailedException) {
            return SenderFilingResult.Failed("iCloud rejected your password.")
        } catch (e: MessagingException) {
            return SenderFilingResult.Failed("Couldn't reach iCloud to find mail from $sender. Try again in a moment.")
        } catch (e: IOException) {
            return SenderFilingResult.Failed("Couldn't reach iCloud to find mail from $sender. Try again in a moment.")
        }

        val now = clock()
        val removed = mutableListOf<MessageEntity>()
        val removedAttachments = mutableListOf<AttachmentEntity>()
        var actionIds = emptyList<Long>()
        var unread = 0
        db.withTransaction {
            // Mail already on its way somewhere (moved or deleted a moment ago) is left to that.
            val busy = actionDao.pendingUids(folder.fullName).toSet()
            val uids = found.uids.filter { it !in busy }
            if (uids.isEmpty()) return@withTransaction
            for (chunk in uids.chunked(SQL_BATCH)) {
                for (local in messageDao.getByUids(folder.id, chunk)) {
                    // Kept for Undo: deleting the message also deletes its attachment list.
                    removedAttachments += attachmentDao.forMessage(local.id)
                    removed += local
                }
                messageDao.deleteUids(folder.id, chunk)
            }
            // iCloud's count includes mail that isn't on the device, so take off what iCloud said was unread.
            unread = uids.count { it in found.unread }
            if (unread > 0) folderDao.adjustUnread(folder.id, -unread)
            actionIds = actionDao.insertAll(
                uids.map { uid ->
                    PendingAction(
                        type = ActionType.MOVE,
                        folderName = folder.fullName,
                        uidValidity = found.uidValidity,
                        uid = uid,
                        targetFolderName = target.fullName,
                        createdAt = now,
                        notBefore = now + UNDO_WINDOW_MS,
                    )
                },
            )
        }
        if (actionIds.isEmpty()) {
            return SenderFilingResult.Failed(
                if (found.uids.isEmpty()) "iCloud has no mail from $sender in ${folder.displayName}. It may have been moved on another device."
                else "Everything from $sender in ${folder.displayName} is already on its way somewhere.",
            )
        }

        removed.forEach { onMessageHandled(it.id) }
        moveHistory.record(target.fullName)
        // A lesson for smart filing, from the newest few: a thousand alike teach it no more.
        val learned = filing.recordMoves(removed.sortedByDescending { it.receivedAt }.take(SenderFiling.LESSONS), target.fullName)
        scope.launch {
            delay(UNDO_WINDOW_MS + 250)
            requestFlush()
        }
        val token = UndoToken(actionIds, removed, learned, removedAttachments, unread = mapOf(folder.id to unread))
        return SenderFilingResult.Queued(actionIds.size, target.displayName, token, SenderBatch(actionIds.min(), actionIds.max(), actionIds.size))
    }

    /** How many of [batch]'s moves haven't reached iCloud yet. */
    fun remaining(batch: SenderBatch): Flow<Int> = actionDao.observeCountBetween(batch.first, batch.last)

    /** Sends every ready change now and says how it went. */
    suspend fun sendNow(): SyncOutcome = syncEngine.flushActions()

    /**
     * Puts removed messages back if none of their actions has been sent yet. Returns false if it was
     * too late, and then changes nothing: the rest still go, rather than being half taken back.
     */
    suspend fun undo(token: UndoToken): Boolean {
        val restored = db.withTransaction {
            val chunks = token.actionIds.chunked(SQL_BATCH)
            if (chunks.sumOf { actionDao.countIds(it) } != token.actionIds.size) return@withTransaction false
            chunks.forEach { actionDao.deleteAll(it) }
            messageDao.insertAll(token.removed)
            if (token.attachments.isNotEmpty()) attachmentDao.insertAll(token.attachments)
            val unread = token.unread ?: token.removed.filter { !it.isSeen }.groupingBy { it.folderId }.eachCount()
            unread.forEach { (folderId, count) -> if (count > 0) folderDao.adjustUnread(folderId, count) }
            true
        }
        // An undone move isn't a lesson.
        if (restored) filing.forgetMoves(token.filingExampleIds)
        return restored
    }

    /** Sends ready changes now. An action queued while a send is running gets another round right after. */
    fun requestFlush() {
        synchronized(this) {
            if (flushJob?.isActive == true) {
                flushAgain = true
                return
            }
            flushJob = scope.launch {
                do {
                    flushAgain = false
                    syncEngine.flushActions()
                } while (flushAgain)
            }
        }
    }

    companion object {
        const val UNDO_WINDOW_MS = 6_000L

        /** Ids per query: older Android versions allow 999 values in one. */
        private const val SQL_BATCH = 500
    }
}
