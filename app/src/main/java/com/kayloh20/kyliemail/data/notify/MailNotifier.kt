package com.kayloh20.kyliemail.data.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.kayloh20.kyliemail.MainActivity
import com.kayloh20.kyliemail.R
import com.kayloh20.kyliemail.ui.compose.ComposeActivity
import com.kayloh20.kyliemail.data.db.FolderEntity
import com.kayloh20.kyliemail.data.db.MailDatabase
import com.kayloh20.kyliemail.data.db.MessageEntity
import com.kayloh20.kyliemail.data.filing.FolderSuggestion
import com.kayloh20.kyliemail.data.mail.FolderRole
import com.kayloh20.kyliemail.data.mail.htmlToPlainText
import com.kayloh20.kyliemail.data.sync.UserAction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class MailNotifier(
    private val context: Context,
    private val db: MailDatabase,
    /** A confident smart filing suggestion for a message, if any. */
    private val suggest: suspend (messageId: Long) -> FolderSuggestion?,
    /** Fetches the text of mail about to be announced, for its preview and any sign-in code. */
    private val loadText: suspend (messageIds: List<Long>) -> Unit = {},
) {
    private val manager = NotificationManagerCompat.from(context)
    private val prefs = context.getSharedPreferences("notifications", Context.MODE_PRIVATE)
    private val mutex = Mutex()

    fun createChannels() {
        val system = context.getSystemService(NotificationManager::class.java) ?: return
        system.createNotificationChannel(
            NotificationChannel(CHANNEL_MAIL, "New mail", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "A notification for each new email in your inbox"
            },
        )
        system.createNotificationChannel(
            NotificationChannel(CHANNEL_CONNECTION, "Connection status", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while Kylie Mail stays connected to iCloud for instant notifications. Turning it off hides it; new mail still arrives instantly."
                setShowBadge(false)
            },
        )
    }

    /** Announces new unread inbox mail and clears notifications for mail read or removed elsewhere. */
    suspend fun onInboxSynced(inbox: FolderEntity) = mutex.withLock {
        val previous = loadBaseline()
        val unread = db.messages().unreadAfter(inbox.id, previous?.highestUid ?: inbox.highestUid)
        val plan = NotificationPlanner.plan(previous, inbox.uidValidity, inbox.highestUid, unread.map { it.uid })
        saveBaseline(plan.newBaseline)

        if (canPost() && plan.notifyUids.isNotEmpty()) {
            val announced = plan.notifyUids.take(MAX_INDIVIDUAL).mapNotNull(unread.associateBy { it.uid }::get)
            // Sync only fetched headers. A moment for the text gives a preview and any sign-in code;
            // on a slow network the notification goes out without them rather than waiting.
            withTimeoutOrNull(TEXT_WAIT_MS) { runCatching { loadText(announced.map { it.id }) } }
            val fresh = db.messages().getByIds(announced.map { it.id }).associateBy { it.id }
            val canArchive = db.folders().getByRole(FolderRole.ARCHIVE) != null
            announced.map { fresh[it.id] ?: it }.forEach { message ->
                post(message, canArchive, runCatching { suggest(message.id) }.getOrNull())
            }
        }
        clearHandled()
        updateSummary()
    }

    /** Removes a message's notification, for example once it has been read. */
    fun cancel(messageId: Long) {
        manager.cancel(tag(messageId), ID_MESSAGE)
        updateSummary()
    }

    /** Tells the user a message couldn't be sent; tapping it reopens the draft. */
    @android.annotation.SuppressLint("MissingPermission") // Checked in canPost().
    fun notifySendFailed(draftId: Long, subject: String, reason: String) {
        if (!canPost()) return
        val open = PendingIntent.getActivity(
            context,
            (draftId % Int.MAX_VALUE).toInt(),
            ComposeActivity.intent(context, draftId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_MAIL)
            .setSmallIcon(R.drawable.ic_stat_mail)
            .setContentTitle("Couldn't send \"${subject.ifBlank { "(no subject)" }}\"")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setColor(ACCENT)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        manager.notify(TAG_SEND_FAILED + draftId, ID_SEND_FAILED, notification)
    }

    fun clearSendFailure(draftId: Long) {
        manager.cancel(TAG_SEND_FAILED + draftId, ID_SEND_FAILED)
    }

    fun clearAll() {
        manager.cancelAll()
        prefs.edit { clear() }
    }

    private fun canPost(): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    @android.annotation.SuppressLint("MissingPermission") // Checked in canPost().
    private fun post(message: MessageEntity, canArchive: Boolean, suggestion: FolderSuggestion?) {
        val sender = message.fromName.ifBlank { message.fromAddress.ifBlank { "Unknown sender" } }
        val subject = message.subject.ifBlank { "(no subject)" }
        val code = OtpDetector.find(message.subject, message.bodyText ?: message.bodyHtml?.let(::htmlToPlainText) ?: message.preview)
        val builder = NotificationCompat.Builder(context, CHANNEL_MAIL)
            .setSmallIcon(R.drawable.ic_stat_mail)
            .setContentTitle(sender)
            .setContentText(subject)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (message.preview.isBlank()) subject else "$subject\n${message.preview}",
                ),
            )
            .setWhen(message.receivedAt)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setColor(ACCENT)
            .setGroup(GROUP)
            .setAutoCancel(true)
            .setContentIntent(openIntent(message.id))
        if (code != null) {
            // On a lock screen that hides private content, show who it's from but not the code.
            builder.setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(
                    NotificationCompat.Builder(context, CHANNEL_MAIL)
                        .setSmallIcon(R.drawable.ic_stat_mail)
                        .setContentTitle(sender)
                        .setContentText("Sign-in code")
                        .setColor(ACCENT)
                        .build(),
                )
        }
        // Android shows three actions. A sign-in code comes first (copying it also marks the email
        // read); otherwise a confident filing suggestion takes the place of Mark as read.
        if (code != null) {
            builder.addAction(0, "Copy $code", copyCodeIntent(message.id, code))
        } else if (suggestion != null) {
            builder.addAction(0, "File to ${suggestion.displayName}", actionIntent(message.id, UserAction.MOVE, suggestion.folderId))
        } else {
            builder.addAction(0, "Mark as read", actionIntent(message.id, UserAction.MARK_READ))
        }
        if (canArchive) builder.addAction(0, "Archive", actionIntent(message.id, UserAction.ARCHIVE))
        builder.addAction(0, "Delete", actionIntent(message.id, UserAction.DELETE))
        manager.notify(tag(message.id), ID_MESSAGE, builder.build())
    }

    private suspend fun clearHandled() {
        val shown = activeMessageIds()
        if (shown.isEmpty()) return
        val unread = db.messages().seenStates(shown).filter { !it.isSeen }.map { it.id }.toSet()
        shown.filter { it !in unread }.forEach { manager.cancel(tag(it), ID_MESSAGE) }
    }

    @android.annotation.SuppressLint("MissingPermission") // Checked in canPost().
    private fun updateSummary() {
        val count = activeMessageIds().size
        if (count < 2 || !canPost()) {
            manager.cancel(ID_SUMMARY)
            return
        }
        val summary = NotificationCompat.Builder(context, CHANNEL_MAIL)
            .setSmallIcon(R.drawable.ic_stat_mail)
            .setContentTitle("$count new messages")
            .setGroup(GROUP)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setContentIntent(openIntent(null))
            .build()
        manager.notify(ID_SUMMARY, summary)
    }

    private fun activeMessageIds(): List<Long> {
        val system = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        return system.activeNotifications
            .filter { it.id == ID_MESSAGE && it.tag?.startsWith(TAG_PREFIX) == true }
            .mapNotNull { it.tag.removePrefix(TAG_PREFIX).toLongOrNull() }
    }

    private fun openIntent(messageId: Long?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(MainActivity.ACTION_OPEN_MESSAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (messageId != null) intent.putExtra(MainActivity.EXTRA_MESSAGE_ID, messageId)
        return PendingIntent.getActivity(
            context,
            messageId?.toInt() ?: 0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun actionIntent(messageId: Long, action: UserAction, targetFolderId: Long? = null): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java)
            .setAction("$ACTION_PREFIX${action.name}")
            .putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, messageId)
            .putExtra(NotificationActionReceiver.EXTRA_ACTION, action.name)
        if (targetFolderId != null) intent.putExtra(NotificationActionReceiver.EXTRA_TARGET_FOLDER, targetFolderId)
        return PendingIntent.getBroadcast(
            context,
            (messageId * 8 + action.ordinal).toInt(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun copyCodeIntent(messageId: Long, code: String): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java)
            .setAction(NotificationActionReceiver.ACTION_COPY_CODE)
            .putExtra(NotificationActionReceiver.EXTRA_MESSAGE_ID, messageId)
            .putExtra(NotificationActionReceiver.EXTRA_CODE, code)
        return PendingIntent.getBroadcast(
            context,
            // Past every UserAction's slot in actionIntent's numbering.
            (messageId * 8 + 7).toInt(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun loadBaseline(): NotificationPlanner.Baseline? {
        if (!prefs.contains(KEY_VALIDITY)) return null
        return NotificationPlanner.Baseline(prefs.getLong(KEY_VALIDITY, 0), prefs.getLong(KEY_HIGHEST, 0))
    }

    private fun saveBaseline(baseline: NotificationPlanner.Baseline) {
        prefs.edit {
            putLong(KEY_VALIDITY, baseline.uidValidity)
            putLong(KEY_HIGHEST, baseline.highestUid)
        }
    }

    private fun tag(messageId: Long) = TAG_PREFIX + messageId

    companion object {
        const val CHANNEL_MAIL = "new_mail"
        private const val ACCENT = 0xFF9271DB.toInt()
        const val CHANNEL_CONNECTION = "connection"
        const val ID_CONNECTION = 100
        private const val ID_MESSAGE = 1
        private const val ID_SUMMARY = 2
        private const val ID_SEND_FAILED = 3
        private const val TAG_SEND_FAILED = "send-failed:"
        private const val TAG_PREFIX = "message:"
        private const val GROUP = "inbox"
        private const val MAX_INDIVIDUAL = 5
        private const val TEXT_WAIT_MS = 4_000L
        private const val ACTION_PREFIX = "com.kayloh20.kyliemail.notification."
        private const val KEY_VALIDITY = "inbox_uid_validity"
        private const val KEY_HIGHEST = "inbox_highest_uid"
    }
}
