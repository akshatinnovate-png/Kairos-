package com.kairos.assistant.rules

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.kairos.assistant.ai.Origin
import com.kairos.assistant.ai.Tools
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.has
import com.kairos.assistant.receivers.AlarmReceiver
import com.kairos.assistant.receivers.GeofenceReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime

/** A thing that happened on the device that rules can react to. */
data class DeviceEvent(val type: String, val device: String = "", val percent: Int = -1, val prevPercent: Int = 101, val place: String = "", val app: String = "", val text: String = "")

object RuleEngine {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val triggerTypes = setOf("bt_connected", "bt_disconnected", "charger_connected", "charger_disconnected", "headphones_connected",
        "headphones_disconnected", "time", "battery_below", "arrive", "leave", "notification")

    fun validate(ctx: Context, rule: JSONObject): String? {
        val t = rule.optJSONObject("trigger") ?: return "missing trigger"
        val type = t.optString("type")
        if (type !in triggerTypes) return "unknown trigger type '$type'"
        if (type == "time" && !t.optString("time").matches(Regex("\\d{1,2}:\\d{2}"))) return "time trigger needs 'HH:mm'"
        if ((type == "arrive" || type == "leave")) {
            val p = t.optString("place")
            if (Db.get(ctx).place(p) == null) return "unknown place '$p'. Save it first with save_place."
        }
        if (type == "battery_below" && t.optInt("percent", -1) !in 1..99) return "battery_below needs percent 1-99"
        val acts = rule.optJSONArray("actions") ?: return "missing actions"
        if (acts.length() == 0) return "no actions"
        for (i in 0 until acts.length()) {
            val tool = acts.optJSONObject(i)?.optString("tool") ?: return "bad action"
            if (tool !in Tools.ruleActionTools) return "action '$tool' is not allowed in rules"
        }
        return null
    }

    fun describe(rule: JSONObject): String {
        val t = rule.optJSONObject("trigger") ?: JSONObject()
        val trig = when (t.optString("type")) {
            "bt_connected" -> "When ${t.optString("device").ifBlank { "any Bluetooth device" }} connects"
            "bt_disconnected" -> "When ${t.optString("device").ifBlank { "Bluetooth" }} disconnects"
            "charger_connected" -> "When charging starts"
            "charger_disconnected" -> "When unplugged"
            "headphones_connected" -> "When headphones connect"
            "headphones_disconnected" -> "When headphones disconnect"
            "time" -> "At ${t.optString("time")}" + (t.optJSONArray("days")?.let { d -> if (d.length() in 1..6) " on " + (0 until d.length()).joinToString(",") { DayOfWeek.of(d.getInt(it).coerceIn(1, 7)).name.take(3).lowercase() } else " daily" } ?: " daily")
            "battery_below" -> "When battery < ${t.optInt("percent")}%"
            "arrive" -> "When I arrive at ${t.optString("place")}"
            "leave" -> "When I leave ${t.optString("place")}"
            "notification" -> "When ${t.optString("app").ifBlank { "any app" }} notifies" + (t.optString("contains").takeIf { it.isNotBlank() }?.let { " with “$it”" } ?: "")
            else -> t.optString("type")
        }
        val acts = rule.optJSONArray("actions")
        val a = if (acts == null) "" else (0 until acts.length()).joinToString(" → ") { i ->
            val o = acts.getJSONObject(i); val args = o.optJSONObject("args") ?: JSONObject()
            o.optString("tool").replace('_', ' ') + (args.keys().asSequence().take(2).joinToString(", ", " (", ")") { "${args.opt(it)}" }.takeIf { args.length() > 0 } ?: "")
        }
        return "$trig: $a"
    }

    /** Called from receivers/services. Runs matching rules in the background. */
    fun onEvent(ctx: Context, e: DeviceEvent) {
        if (Prefs(ctx).paused) return
        val app = ctx.applicationContext
        scope.launch {
            Db.get(app).rules().filter { it.enabled && matches(it.json.optJSONObject("trigger") ?: JSONObject(), e) }.forEach { r -> execute(app, r.id, r.json) }
        }
    }

    private fun matches(t: JSONObject, e: DeviceEvent): Boolean {
        if (t.optString("type") != e.type) return false
        return when (e.type) {
            "bt_connected", "bt_disconnected" -> t.optString("device").isBlank() || e.device.contains(t.optString("device"), true)
            "battery_below" -> t.optInt("percent", 0).let { p -> e.percent in 0 until p && e.prevPercent >= p }
            "arrive", "leave" -> t.optString("place").equals(e.place, true)
            "notification" -> (t.optString("app").isBlank() || e.app.contains(t.optString("app"), true)) && (t.optString("contains").isBlank() || e.text.contains(t.optString("contains"), true))
            else -> true
        }
    }

    suspend fun execute(ctx: Context, id: Long, rule: JSONObject) {
        val acts = rule.optJSONArray("actions") ?: return
        val done = mutableListOf<String>()
        for (i in 0 until acts.length()) {
            val o = acts.getJSONObject(i)
            val r = Tools.run(ctx, o.optString("tool"), o.optJSONObject("args") ?: JSONObject(), Origin.AUTONOMOUS)
            done += (if (r.ok) "✓ " else "✗ ") + r.label.ifBlank { o.optString("tool") }
        }
        Db.get(ctx).log("rule", "rule#$id", "${rule.optString("name")}: ${done.joinToString()}", true)
        Notifier.post(ctx, ("rule$id").hashCode(), Notifier.builder(ctx, Notifier.CH_DIGEST, "Kairos ran “${rule.optString("name")}”", done.joinToString("\n")).build())
    }

    // ───────── scheduling: time triggers + geofences ─────────
    fun syncAll(ctx: Context) { scheduleTimeRules(ctx); syncGeofences(ctx) }

    fun scheduleTimeRules(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        Db.get(ctx).rules().forEach { r ->
            val pi = rulePi(ctx, r.id)
            am.cancel(pi)
            val t = r.json.optJSONObject("trigger") ?: return@forEach
            if (!r.enabled || t.optString("type") != "time") return@forEach
            val at = nextFire(t) ?: return@forEach
            Scheduler.setExact(ctx, at, pi)
        }
    }

    fun nextFire(t: JSONObject, from: ZonedDateTime = ZonedDateTime.now()): Long? {
        val lt = runCatching { val (h, m) = t.optString("time").split(":").map { it.toInt() }; LocalTime.of(h, m) }.getOrNull() ?: return null
        val days = t.optJSONArray("days")?.let { d -> (0 until d.length()).map { d.getInt(it) }.filter { it in 1..7 }.toSet() }?.takeIf { it.isNotEmpty() }
        for (k in 0..7) {
            val cand = from.toLocalDate().plusDays(k.toLong()).atTime(lt).atZone(from.zone)
            if (!cand.isAfter(from)) continue
            if (days == null || cand.dayOfWeek.value in days) return cand.toInstant().toEpochMilli()
        }
        return null
    }

    private fun rulePi(ctx: Context, id: Long) = PendingIntent.getBroadcast(ctx, (1_000_000 + id).toInt(),
        Intent(ctx, AlarmReceiver::class.java).setAction(AlarmReceiver.RULE).putExtra("rule_id", id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    @SuppressLint("MissingPermission")
    fun syncGeofences(ctx: Context) {
        if (!ctx.has(Manifest.permission.ACCESS_FINE_LOCATION) || !ctx.has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) return
        val db = Db.get(ctx)
        val client = LocationServices.getGeofencingClient(ctx)
        val pi = PendingIntent.getBroadcast(ctx, 77, Intent(ctx, GeofenceReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        client.removeGeofences(pi).addOnCompleteListener {
            val needed = db.rules().filter { it.enabled }.mapNotNull { it.json.optJSONObject("trigger") }
                .filter { it.optString("type") == "arrive" || it.optString("type") == "leave" }.map { it.optString("place").lowercase() }.toMutableSet()
            // Airports for upcoming flights are geofenced too (boarding pass on arrival)
            db.places().filter { it.name.startsWith("airport:") }.forEach { needed += it.name }
            val fences = db.places().filter { it.name in needed }.map { p ->
                Geofence.Builder().setRequestId(p.name).setCircularRegion(p.lat, p.lng, maxOf(p.radius, 100f))
                    .setExpirationDuration(Geofence.NEVER_EXPIRE)
                    .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
                    .setLoiteringDelay(60_000).build()
            }.take(90)
            if (fences.isEmpty()) return@addOnCompleteListener
            runCatching {
                client.addGeofences(GeofencingRequest.Builder().setInitialTrigger(0).addGeofences(fences).build(), pi)
            }
        }
    }
}

object Scheduler {
    fun setExact(ctx: Context, at: Long, pi: PendingIntent) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        try {
            if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (_: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
    }

    fun reminder(ctx: Context, at: Long, text: String) {
        val id = Db.get(ctx).addReminder(at, text)
        scheduleReminder(ctx, id, at)
    }

    fun scheduleReminder(ctx: Context, id: Long, at: Long) {
        val pi = PendingIntent.getBroadcast(ctx, (2_000_000 + id).toInt(), Intent(ctx, AlarmReceiver::class.java).setAction(AlarmReceiver.REMINDER).putExtra("reminder_id", id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        setExact(ctx, maxOf(at, System.currentTimeMillis() + 1000), pi)
    }

    fun dndOff(ctx: Context, at: Long) {
        val pi = PendingIntent.getBroadcast(ctx, 3_000_001, Intent(ctx, AlarmReceiver::class.java).setAction(AlarmReceiver.DND_OFF), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        setExact(ctx, at, pi)
    }

    fun rescheduleAll(ctx: Context) {
        Db.get(ctx).pendingReminders().forEach { scheduleReminder(ctx, it.id, it.at) }
        RuleEngine.syncAll(ctx)
    }
}
