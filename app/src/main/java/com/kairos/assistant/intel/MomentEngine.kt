package com.kairos.assistant.intel

import android.content.Context
import com.kairos.assistant.core.Db
import com.kairos.assistant.device.Calendar
import com.kairos.assistant.device.Status
import com.kairos.assistant.device.Wx
import com.kairos.assistant.device.fmtClock
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime

/** One card that deserves attention right now. */
data class Moment(
    val id: String,
    val kind: String,          // flight, meeting, code, delivery, battery, scam, bill, request, weather, brief, recap, clear
    val title: String,
    val subtitle: String,
    val priority: Int,
    val accent: Long,
    val link: String? = null,  // URL / deep link to open
    val copy: String? = null,  // text to copy (codes)
    val data: JSONObject = JSONObject(),
)

/**
 * The "right moment" brain: cheap, deterministic ranking over local signals (no network, no AI).
 * Called by widgets, the home screen and the periodic worker.
 */
object MomentEngine {
    fun compute(ctx: Context): List<Moment> {
        val db = Db.get(ctx)
        val now = System.currentTimeMillis()
        val out = mutableListOf<Moment>()
        val today = LocalDate.now()
        val hour = LocalTime.now().hour

        // ✈ Flights today (boarding passes)
        db.items("flight", 20, activeOnly = true).forEach { f ->
            val d = f.data
            val date = d.optString("date").takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val recentUpdate = now - f.ts < 18 * 3_600_000L && d.optString("status").isNotBlank()
            if (date == today || recentUpdate) {
                val sub = listOfNotNull(
                    d.optString("from").ifBlank { null }?.let { "$it → ${d.optString("to")}" },
                    d.optString("seat").ifBlank { null }?.let { "Seat $it" },
                    d.optString("gate").ifBlank { null }?.let { "Gate $it" },
                    d.optString("status").ifBlank { null }).joinToString(" · ")
                out += Moment("flight:${f.id}", "flight", "Boarding pass · ${d.optString("flight", f.title)}", sub.ifBlank { f.subtitle }, if (date == today) 96 else 84, 0xFF00C2FF, data = d)
            }
        }

        // 📅 Meetings / events
        Calendar.upcoming(ctx, 6).firstOrNull { !it.allDay && it.begin > now - 5 * 60_000 }?.let { e ->
            val mins = ((e.begin - now) / 60_000).toInt()
            if (mins <= 90) {
                val link = Extractors.meetingLink(e.description + " " + e.location)
                val whenTxt = if (mins <= 0) "now" else if (mins < 60) "in $mins min" else "at ${fmtClock(e.begin)}"
                val where = when { link != null -> "Tap to join"; e.location.isNotBlank() -> e.location.take(40); else -> fmtClock(e.begin) + "–" + fmtClock(e.end) }
                val navLink = if (link == null && e.location.isNotBlank()) "google.navigation:q=" + android.net.Uri.encode(e.location) else null
                out += Moment("event:${e.id}:${e.begin}", "meeting", "${e.title} $whenTxt", where, if (mins <= 15) 92 else 72, 0xFFFF9F0A, link ?: navLink, data = JSONObject().put("begin", e.begin))
            }
        }

        // 🔑 Fresh code
        db.items("otp", 1).firstOrNull { now - it.ts < 5 * 60_000 }?.let {
            out += Moment("otp:${it.title}", "code", "Code ${it.title}", "From ${it.subtitle} · tap to copy", 88, 0xFF30D158, copy = it.title)
        }

        // ⚠ Scam
        db.items("scam", 1, activeOnly = true).firstOrNull { now - it.ts < 3 * 3_600_000L }?.let {
            out += Moment("scam:${it.id}", "scam", "Possible scam message", it.subtitle.take(90), 86, 0xFFFF453A)
        }

        // 🔋 Battery foresight
        val b = Status.battery(ctx)
        if (!b.charging) {
            val laterEvents = Calendar.upcoming(ctx, 10).count { !it.allDay && it.begin > now }
            if (b.percent <= 15) out += Moment("battery:crit", "battery", "Battery ${b.percent}% — charge now", if (laterEvents > 0) "$laterEvents event(s) still ahead today" else "Consider battery saver", 90, 0xFFFF453A)
            else if (b.percent <= 30 && (laterEvents > 0 || hour in 7..18)) out += Moment("battery:low", "battery", "Charge soon · ${b.percent}%", if (laterEvents > 0) "$laterEvents event(s) ahead — you may run out" else "Long day ahead", 74, 0xFFFFD60A)
        }

        // 📦 Deliveries
        db.items("delivery", 10, activeOnly = true).filter { it.data.optString("status") == "OUT_FOR_DELIVERY" && now - it.ts < 12 * 3_600_000L }.take(1).forEach {
            out += Moment("del:${it.id}", "delivery", "${it.title} · out for delivery", it.subtitle.substringAfter("· ").take(70), 76, 0xFFBF5AF2)
        }

        // 💳 Bills
        db.items("bill", 5, activeOnly = true).firstOrNull()?.let {
            out += Moment("bill:${it.id}", "bill", "Bill: ${it.title.take(40)}", it.subtitle, 58, 0xFFFF9F0A)
        }

        // 🙋 Someone asked you something
        db.items("request", 3, activeOnly = true).firstOrNull()?.let {
            out += Moment("req:${it.id}", "request", it.title.take(70), "via ${it.subtitle}", 52, 0xFF64D2FF)
        }

        // ☔ Weather heads-up
        Wx.cached(ctx)?.let { w ->
            if (w.rainChance >= 60 && hour in 6..17) out += Moment("rain:$today", "weather", "Rain likely today · ${w.rainChance}%", "Carry an umbrella · ${w.temp}° now", 56, 0xFF0A84FF)
        }

        // 🌅 Brief / 🌙 recap
        val events = Calendar.upcoming(ctx, 16).filter { java.time.Instant.ofEpochMilli(it.begin).atZone(java.time.ZoneId.systemDefault()).toLocalDate() == today || it.begin > now }
        if (hour in 5..11) {
            val w = Wx.cached(ctx)
            out += Moment("brief:$today", "brief", greeting(), listOfNotNull(
                if (events.isEmpty()) "Clear calendar" else "${events.size} event${if (events.size > 1) "s" else ""} · first ${fmtClock(events.first().begin)}",
                w?.let { "${it.temp}° ${it.description}" }).joinToString(" · "), 30, 0xFF7B61FF)
        } else if (hour >= 20) {
            val needed = db.notifs("needs_you", sinceTs = now - 14 * 3_600_000L, limit = 200).size
            val tomorrow = Calendar.upcoming(ctx, 30).firstOrNull { it.begin > now && !it.allDay }
            out += Moment("recap:$today", "recap", "Today: $needed message${if (needed == 1) "" else "s"} needed you", tomorrow?.let { "Next: ${it.title} · ${com.kairos.assistant.device.fmtTime(it.begin)}" } ?: "Nothing scheduled next", 28, 0xFF5E5CE6)
        }

        if (out.isEmpty()) out += Moment("clear", "clear", "All clear", events.firstOrNull()?.let { "Next: ${it.title} at ${fmtClock(it.begin)}" } ?: "Nothing needs you right now", 0, 0xFF7B61FF)
        return out.sortedByDescending { it.priority }
    }

    fun greeting(): String = when (LocalTime.now().hour) { in 5..11 -> "Good morning"; in 12..16 -> "Good afternoon"; in 17..21 -> "Good evening"; else -> "Good night" }
}
