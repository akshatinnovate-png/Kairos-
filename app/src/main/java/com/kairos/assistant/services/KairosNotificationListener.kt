package com.kairos.assistant.services

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.core.Place
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.Contacts
import com.kairos.assistant.device.Where
import com.kairos.assistant.intel.Extractors
import com.kairos.assistant.rules.DeviceEvent
import com.kairos.assistant.rules.RuleEngine
import com.kairos.assistant.widgets.Widgets
import com.kairos.assistant.work.MomentWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The always-bound system listener. Android keeps it alive cheaply, so it doubles as Kairos's event hub:
 * notifications → triage/extraction, plus charger/headphone/battery/unlock events (no polling, no extra service).
 */
class KairosNotificationListener : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastBattery = -1
    private var registered = false

    private val events = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> { RuleEngine.onEvent(c, DeviceEvent("charger_connected")); Widgets.refreshSoon(c) }
                Intent.ACTION_POWER_DISCONNECTED -> { RuleEngine.onEvent(c, DeviceEvent("charger_disconnected")); Widgets.refreshSoon(c) }
                Intent.ACTION_HEADSET_PLUG -> if (!isInitialStickyBroadcast) RuleEngine.onEvent(c, DeviceEvent(if (i.getIntExtra("state", 0) == 1) "headphones_connected" else "headphones_disconnected"))
                Intent.ACTION_BATTERY_CHANGED -> {
                    val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / maxOf(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
                    if (lastBattery < 0) { lastBattery = lvl; return } // first (sticky) value: baseline only
                    if (lvl != lastBattery && lvl >= 0) {
                        val prev = lastBattery
                        lastBattery = lvl
                        if (lvl < prev) RuleEngine.onEvent(c, DeviceEvent("battery_below", percent = lvl, prevPercent = prev))
                        Widgets.refreshBattery(c)
                    }
                }
                Intent.ACTION_USER_PRESENT -> MomentWorker.kick(c, unlock = true)
            }
        }
    }

    override fun onListenerConnected() {
        if (!registered) {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_HEADSET_PLUG); addAction(Intent.ACTION_BATTERY_CHANGED); addAction(Intent.ACTION_USER_PRESENT)
            }
            androidx.core.content.ContextCompat.registerReceiver(this, events, f, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        }
    }

    override fun onListenerDisconnected() { unregister() }
    override fun onDestroy() { unregister(); scope.cancel(); super.onDestroy() }
    private fun unregister() { if (registered) { runCatching { unregisterReceiver(events) }; registered = false } }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        if (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0) return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras ?: return
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = bestText(ex)
        if (title.isBlank() && text.isBlank()) return
        val key = sbn.key
        val pkg = sbn.packageName
        val ts = sbn.postTime
        scope.launch { runCatching { handle(key, pkg, title, text, ts, n.category) } }
    }

    private fun bestText(ex: Bundle): String {
        val big = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val txt = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val msgs = runCatching {
            @Suppress("DEPRECATION")
            ex.getParcelableArray(Notification.EXTRA_MESSAGES)?.mapNotNull { (it as? Bundle)?.getCharSequence("text")?.toString() }?.takeLast(3)?.joinToString("\n")
        }.getOrNull()
        val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n") { it.toString() }
        return listOfNotNull(msgs, big, lines, txt).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    private suspend fun handle(key: String, pkg: String, title: String, text: String, ts: Long, category: String?) {
        val ctx = applicationContext
        val prefs = Prefs(ctx)
        val db = Db.get(ctx)
        val app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        val all = "$title\n$text"
        val cls = Extractors.classify(pkg, title, text, category)
        val hide = prefs.autoHideNoise && !prefs.paused && cls == Extractors.Cls.NOISE
        if (db.insertNotif(key, pkg, app, title, text, ts, cls.name.lowercase(), hide) <= 0) return // duplicate update
        if (hide) runCatching { cancelNotification(key) }

        // One-time codes
        Extractors.otp(all)?.let { code ->
            db.upsertItem("otp:$code", "otp", code, app, JSONObject().put("text", text.take(200)), ts, ts + 10 * 60_000, pkg)
            if (prefs.otpAlerts && !prefs.paused) {
                val id = ("otp$code").hashCode()
                Notifier.post(ctx, id, Notifier.builder(ctx, Notifier.CH_CODES, "Code $code", "From $app · tap Copy")
                    .setTimeoutAfter(10 * 60_000)
                    .addAction(0, "Copy $code", Notifier.actionIntent(ctx, "copy", id, mapOf("text" to code))).build())
            }
        }
        // Money
        Extractors.transaction(all)?.let { t ->
            db.upsertItem("txn:${(all + ts).hashCode()}", "txn", "${if (t.debit) "−" else "+"}${money(t.amount)}", t.merchant ?: app,
                JSONObject().put("amount", t.amount).put("debit", t.debit).put("merchant", t.merchant ?: ""), ts, 0, pkg)
        }
        Extractors.bill(all)?.let { b ->
            db.upsertItem("bill:$pkg:${title.hashCode()}", "bill", title.ifBlank { app }, listOfNotNull(b.amount?.let { money(it) }, b.dueText?.let { "due $it" }).joinToString(" · ").ifBlank { text.take(80) },
                JSONObject().put("amount", b.amount ?: 0).put("due", b.dueText ?: ""), ts, ts + 20L * 86_400_000, pkg)
        }
        // Deliveries
        Extractors.delivery(all)?.let { s ->
            val label = when (s) { Extractors.Ship.ORDERED -> "Ordered"; Extractors.Ship.SHIPPED -> "Shipped"; Extractors.Ship.ARRIVING -> "Arriving"; Extractors.Ship.OUT_FOR_DELIVERY -> "Out for delivery"; Extractors.Ship.DELIVERED -> "Delivered" }
            val ttl = if (s == Extractors.Ship.DELIVERED) 86_400_000L else 7 * 86_400_000L
            db.upsertItem("del:$pkg:${orderKey(all)}", "delivery", app, "$label · ${title.take(60)}", JSONObject().put("status", s.name).put("text", text.take(200)), ts, ts + ttl, pkg)
        }
        // Flights
        Extractors.flight(all)?.let { f ->
            val uid = "flight:" + (f.flight ?: f.pnr)
            val prev = db.items("flight", 50).firstOrNull { it.data.optString("uid") == uid }?.data ?: JSONObject()
            val data = prev.put("uid", uid).apply {
                f.flight?.let { put("flight", it) }; f.pnr?.let { put("pnr", it) }; f.gate?.let { put("gate", it) }; f.seat?.let { put("seat", it) }
                f.from?.let { put("from", it) }; f.to?.let { put("to", it) }; f.status?.let { put("status", it) }; put("app", pkg); put("last", text.take(240))
            }
            db.upsertItem(uid, "flight", listOfNotNull(data.optString("flight").ifBlank { null }, data.optString("from").ifBlank { null }?.let { "$it→${data.optString("to")}" }).joinToString(" · ").ifBlank { "Flight" },
                listOfNotNull(f.status, f.gate?.let { "Gate $it" }, f.seat?.let { "Seat $it" }).joinToString(" · ").ifBlank { title.take(80) }, data, ts, ts + 3L * 86_400_000, pkg)
            f.from?.let { iata -> registerAirport(iata) }
            if (f.status != null && !prefs.paused) {
                Notifier.post(ctx, uid.hashCode(), Notifier.builder(ctx, Notifier.CH_ALERTS, "${data.optString("flight", "Flight")}: ${f.status}", text.take(200))
                    .setPriority(NotificationCompat.PRIORITY_HIGH).build())
            }
        }
        // Scam shield (messages & SMS only)
        if (prefs.scamShield && cls != Extractors.Cls.CODE && isMessaging(pkg)) {
            val known = Contacts.isKnownName(ctx, title)
            val v = Extractors.scam(all, known)
            if (v.isScam) {
                db.upsertItem("scam:${all.hashCode()}", "scam", "Likely scam · $app", "${title.take(40)}: ${v.reasons.joinToString()}", JSONObject().put("text", text.take(300)).put("score", v.score), ts, ts + 7L * 86_400_000, pkg)
                Notifier.post(ctx, all.hashCode(), Notifier.builder(ctx, Notifier.CH_ALERTS, "⚠ Possible scam from ${title.ifBlank { app }}",
                    "Kairos flagged this message: ${v.reasons.joinToString()}. Don't click links or share codes.").setPriority(NotificationCompat.PRIORITY_HIGH).build())
            }
        }
        // Things people asked you to do
        if (cls == Extractors.Cls.NEEDS_YOU && isMessaging(pkg)) Extractors.request(text)?.let { r ->
            db.upsertItem("req:${(title + r).hashCode()}", "request", "${title.take(30)}: $r", app, JSONObject().put("text", text.take(200)), ts, ts + 3L * 86_400_000, pkg)
        }
        RuleEngine.onEvent(ctx, DeviceEvent("notification", app = "$app $pkg", text = all))
        Widgets.refreshSoon(ctx)
    }

    private suspend fun registerAirport(iata: String) {
        val db = Db.get(applicationContext)
        val name = "airport:${iata.lowercase()}"
        if (db.place(name) != null) return
        val coords = Where.geocode(applicationContext, "$iata airport") ?: return
        db.savePlace(Place(name, coords.first, coords.second, 1500f))
        RuleEngine.syncGeofences(applicationContext)
    }

    private fun isMessaging(pkg: String) = listOf("whatsapp", "messag", "mms", "sms", "telegram", "signal", "truecaller", "orca").any { pkg.contains(it, true) }
    private fun orderKey(t: String) = Regex("(?i)(order|awb|tracking)[^A-Z0-9]{0,6}([A-Z0-9-]{6,})").find(t)?.groupValues?.get(2) ?: t.take(24).hashCode().toString()
    private val sym = runCatching { java.util.Currency.getInstance(java.util.Locale.getDefault()).symbol }.getOrDefault("₹").let { if (it == "INR") "₹" else it }
    private fun money(v: Double) = sym + if (v % 1.0 == 0.0) "%,.0f".format(v) else "%,.2f".format(v)
}
