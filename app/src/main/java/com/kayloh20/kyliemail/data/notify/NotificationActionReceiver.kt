package com.kayloh20.kyliemail.data.notify

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import com.kayloh20.kyliemail.KylieMailApp
import com.kayloh20.kyliemail.data.sync.UserAction
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Handles Copy code, Mark as read, Archive and Delete tapped on a notification. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val messageId = intent.getLongExtra(EXTRA_MESSAGE_ID, -1)
        if (intent.action == ACTION_COPY_CODE) {
            val code = intent.getStringExtra(EXTRA_CODE)
            if (messageId < 0 || code.isNullOrBlank()) return
            copy(context, code)
            // The code is what the email was for, so it's done with: same as Mark as read.
            handle(context, messageId, UserAction.MARK_READ, null)
            return
        }
        val action = intent.getStringExtra(EXTRA_ACTION)?.let { name -> UserAction.entries.firstOrNull { it.name == name } }
        val target = intent.getLongExtra(EXTRA_TARGET_FOLDER, -1).takeIf { it >= 0 }
        if (messageId < 0 || action == null || (action == UserAction.MOVE && target == null)) return
        handle(context, messageId, action, target)
    }

    private fun handle(context: Context, messageId: Long, action: UserAction, target: Long?) {
        val container = (context.applicationContext as KylieMailApp).container
        container.notifier.cancel(messageId)
        val pending = goAsync()
        container.appScope.launch {
            try {
                if (action == UserAction.MOVE) {
                    // No undo bar on a notification, so the move goes straight to the server.
                    container.repository.performAll(listOf(messageId), action, target, undoable = false)
                } else {
                    container.repository.perform(messageId, action)
                }
                // Send it now: the app may not be running to send it later.
                withTimeoutOrNull(8_000) { container.syncEngine.flushActions() }
            } finally {
                pending.finish()
            }
        }
    }

    private fun copy(context: Context, code: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("Sign-in code", code).apply {
            // Keeps the code out of the clipboard preview and keyboard suggestions.
            description.extras = PersistableBundle().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                } else {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
            }
        }
        clipboard.setPrimaryClip(clip)
        // Android 13 and newer confirm the copy themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, "Code copied", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val ACTION_COPY_CODE = "com.kayloh20.kyliemail.notification.COPY_CODE"
        const val EXTRA_MESSAGE_ID = "message_id"
        const val EXTRA_ACTION = "action"
        const val EXTRA_TARGET_FOLDER = "target_folder"
        const val EXTRA_CODE = "code"
    }
}
