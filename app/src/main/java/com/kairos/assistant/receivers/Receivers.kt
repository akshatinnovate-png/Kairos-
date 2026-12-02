package com.kairos.assistant.receivers

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.Controls
import com.kairos.assistant.device.has
import com.kairos.assistant.rules.DeviceEvent
import com.kairos.assistant.rules.RuleEngine
import com.kairos.assistant.rules.Scheduler
import com.kairos.assistant.services.WakeWordService
import com.kairos.assistant.widgets.Widgets
import com.kairos.assistant.work.MomentWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pr = goAsync()
        RuleEngine.scope.launchSafely(pr) {
            Scheduler.rescheduleAll(ctx)
            MomentWorker.kick(ctx)
            // Android 14+ forbids starting a microphone service from boot; ask with a one-tap notification instead.
            if (Prefs(ctx).wakeEnabled) WakeWordService.offerResume(ctx)
        }
    }
}

class BluetoothReceiver : BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(ctx: Context, intent: Intent) {
        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        val name = if (ctx.has(Manifest.permission.BLUETOOTH_CONNECT)) runCatching { dev?.name }.getOrNull() ?: "" else ""
        val type = if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) "bt_connected" else "bt_disconnected"
        RuleEngine.onEvent(ctx, DeviceEvent(type, device = name))
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pr = goAsync()
        RuleEngine.scope.launchSafely(pr) {
            val db = Db.get(ctx)
            when (intent.action) {
                REMINDER -> {
                    val id = intent.getLongExtra("reminder_id", -1)
                    val r = db.reminder(id) ?: return@launchSafely
                    db.completeReminder(id)
                    val n = Notifier.builder(ctx, Notifier.CH_ALERTS, "Reminder", r.text)
                        .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_REMINDER)
                        .addAction(0, "Snooze 10 min", Notifier.actionIntent(ctx, "snooze", id.toInt(), mapOf("text" to r.text))).build()
                    Notifier.post(ctx, (5000 + id).toInt(), n)
                }
                RULE -> {
                    val id = intent.getLongExtra("rule_id", -1)
                    val rule = db.rule(id)
                    if (rule != null && rule.enabled && !Prefs(ctx).paused) RuleEngine.execute(ctx, id, rule.json)
                    RuleEngine.scheduleTimeRules(ctx)
                }
                DND_OFF -> Controls.setDnd(ctx, false)
            }
        }
    }
    companion object { const val REMINDER = "kairos.REMINDER"; const val RULE = "kairos.RULE"; const val DND_OFF = "kairos.DND_OFF" }
}

class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val ev = GeofencingEvent.fromIntent(intent) ?: return
        if (ev.hasError()) return
        val type = when (ev.geofenceTransition) { Geofence.GEOFENCE_TRANSITION_ENTER -> "arrive"; Geofence.GEOFENCE_TRANSITION_EXIT -> "leave"; else -> return }
        ev.triggeringGeofences?.forEach { g ->
            if (g.requestId.startsWith("airport:") && type == "arrive") MomentWorker.kick(ctx, airportArrival = true)
            else RuleEngine.onEvent(ctx, DeviceEvent(type, place = g.requestId))
        }
    }
}

/** Notification / widget button actions. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val nid = intent.getIntExtra("nid", 0)
        when (intent.action) {
            "copy" -> {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Kairos", intent.getStringExtra("text") ?: ""))
                Notifier.cancel(ctx, nid)
            }
            "snooze" -> { Scheduler.reminder(ctx, System.currentTimeMillis() + 10 * 60_000, intent.getStringExtra("text") ?: "Reminder"); Notifier.cancel(ctx, nid) }
            "dismiss" -> Notifier.cancel(ctx, nid)
            "done_item" -> { Db.get(ctx).markItemDone(intent.getStringExtra("item")?.toLongOrNull() ?: -1); Notifier.cancel(ctx, nid); Widgets.refreshSoon(ctx) }
            "toggle_dnd" -> { if (!Controls.setDnd(ctx, !Controls.isDnd(ctx))) Widgets.openPermissions(ctx); Widgets.refreshSoon(ctx) }
            "toggle_torch" -> { Controls.torch(ctx, !Controls.torchOn); Widgets.refreshSoon(ctx) }
            "copy_otp" -> {
                val o = Db.get(ctx).items("otp", 1).firstOrNull { System.currentTimeMillis() - it.ts < 15 * 60_000 }
                if (o != null) ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Kairos", o.title))
                android.widget.Toast.makeText(ctx, if (o != null) "Copied code ${o.title}" else "No recent code", android.widget.Toast.LENGTH_SHORT).show()
            }
            "assist" -> Widgets.launchAssistant(ctx, select = false)
            "assist_select" -> Widgets.launchAssistant(ctx, select = true)
            "wake_resume" -> { Notifier.cancel(ctx, nid) }
        }
    }
}

/** goAsync helper: run suspend work and always finish the PendingResult. */
fun CoroutineScope.launchSafely(pr: BroadcastReceiver.PendingResult, block: suspend () -> Unit) {
    launch(Dispatchers.IO) {
        try { block() } catch (_: Exception) { } finally { pr.finish() }
    }
}
