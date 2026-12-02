package com.kairos.assistant.core

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.kairos.assistant.R
import com.kairos.assistant.receivers.ActionReceiver
import com.kairos.assistant.ui.MainActivity

object Notifier {
    const val CH_MOMENTS = "moments"
    const val CH_ALERTS = "alerts"
    const val CH_DRAFTS = "drafts"
    const val CH_DIGEST = "digest"
    const val CH_SERVICE = "service"
    const val CH_CODES = "codes"
    const val CH_WAKE = "wake_launch"

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        listOf(
            NotificationChannel(CH_MOMENTS, "Moments", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Proactive cards at the right time" },
            NotificationChannel(CH_ALERTS, "Alerts", NotificationManager.IMPORTANCE_HIGH).apply { description = "Scam warnings, reminders, flights" },
            NotificationChannel(CH_DRAFTS, "Drafts & confirmations", NotificationManager.IMPORTANCE_HIGH).apply { description = "Messages Kairos drafted for you" },
            NotificationChannel(CH_CODES, "Codes", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "One-time codes ready to copy"; setSound(null, null) },
            NotificationChannel(CH_DIGEST, "Digest", NotificationManager.IMPORTANCE_LOW).apply { description = "Briefs and held-back notifications" },
            NotificationChannel(CH_SERVICE, "Wake word", NotificationManager.IMPORTANCE_MIN).apply { description = "Shown while “Hey Kairo” listening is on" },
            NotificationChannel(CH_WAKE, "Assistant launch", NotificationManager.IMPORTANCE_HIGH).apply { description = "Used to open Kairos after the wake word"; setSound(null, null) },
        ).forEach { nm.createNotificationChannel(it) }
    }

    fun canPost(ctx: Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 33) ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        else NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    fun openAppIntent(ctx: Context, tab: String = "home"): PendingIntent =
        PendingIntent.getActivity(ctx, tab.hashCode(), Intent(ctx, MainActivity::class.java).putExtra("tab", tab).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun actionIntent(ctx: Context, action: String, id: Int, extras: Map<String, String> = emptyMap()): PendingIntent {
        val i = Intent(ctx, ActionReceiver::class.java).setAction(action).putExtra("nid", id)
        extras.forEach { (k, v) -> i.putExtra(k, v) }
        return PendingIntent.getBroadcast(ctx, (action + id + extras.hashCode()).hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun builder(ctx: Context, channel: String, title: String, text: String): NotificationCompat.Builder =
        NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_notif)
            .setColor(0xFF7B61FF.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(ctx))

    /** Post respecting pause + optional daily interruption budget. */
    fun post(ctx: Context, id: Int, n: Notification, proactive: Boolean = false): Boolean {
        val prefs = Prefs(ctx)
        if (prefs.paused && proactive) return false
        if (!canPost(ctx)) return false
        if (proactive && !prefs.tryConsumeInterruption()) return false
        return try { NotificationManagerCompat.from(ctx).notify(id, n); true } catch (_: SecurityException) { false }
    }

    fun cancel(ctx: Context, id: Int) = NotificationManagerCompat.from(ctx).cancel(id)
}
