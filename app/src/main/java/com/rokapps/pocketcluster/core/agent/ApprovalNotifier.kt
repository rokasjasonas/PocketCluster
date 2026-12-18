package com.rokapps.pocketcluster.core.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.rokapps.pocketcluster.MainActivity
import com.rokapps.pocketcluster.PocketApp

/** Heads-up notification with Allow / Deny for a pending tool call. */
class ApprovalNotifier(private val ctx: Context) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    fun show(tool: String, summary: String) {
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Agent approvals", NotificationManager.IMPORTANCE_HIGH))
        fun action(what: String, code: Int) = PendingIntent.getBroadcast(
            ctx, code, Intent(ctx, ApprovalReceiver::class.java).setAction(what),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Agent wants to run $tool")
            .setContentText(summary.lineSequence().first().take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary.take(600)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, "Allow", action(ALLOW, 1))
            .addAction(0, "Deny", action(DENY, 2))
            .addAction(0, "Allow all", action(ALLOW_ALL, 3))
            .build()
        runCatching { nm.notify(ID, n) } // no POST_NOTIFICATIONS: the in-app prompt still works
    }

    fun cancel() = nm.cancel(ID)

    companion object {
        private const val CHANNEL = "agent"
        private const val ID = 7
        const val ALLOW = "com.rokapps.pocketcluster.agent.ALLOW"
        const val DENY = "com.rokapps.pocketcluster.agent.DENY"
        const val ALLOW_ALL = "com.rokapps.pocketcluster.agent.ALLOW_ALL"
    }
}

class ApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val agent = (context.applicationContext as PocketApp).agent
        when (intent.action) {
            ApprovalNotifier.ALLOW -> agent.answer(true)
            ApprovalNotifier.DENY -> agent.answer(false)
            ApprovalNotifier.ALLOW_ALL -> agent.allowAll()
        }
    }
}
