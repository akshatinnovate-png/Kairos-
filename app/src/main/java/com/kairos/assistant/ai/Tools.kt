package com.kairos.assistant.ai

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.core.Place
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.Calendar
import com.kairos.assistant.device.Contacts
import com.kairos.assistant.device.Controls
import com.kairos.assistant.device.Guardian
import com.kairos.assistant.device.Sms
import com.kairos.assistant.device.Status
import com.kairos.assistant.device.Where
import com.kairos.assistant.device.Wx
import com.kairos.assistant.device.fmtTime
import com.kairos.assistant.device.has
import com.kairos.assistant.rules.RuleEngine
import com.kairos.assistant.rules.Scheduler
import com.kairos.assistant.widgets.Widgets
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Who triggered an action. USER = the person asked just now. AUTONOMOUS = a rule/moment fired in the background. */
enum class Origin { USER, AUTONOMOUS }

data class ToolResult(val output: String, val ok: Boolean = true, val launched: Boolean = false, val label: String = "")

object Tools {

    // ───────────────────────── Schema DSL ─────────────────────────
    private class P(val name: String, val type: String, val desc: String, val enum: List<String>? = null, val items: JSONObject? = null, val props: JSONObject? = null)

    private fun fn(name: String, desc: String, required: List<String>, vararg ps: P): JSONObject {
        val props = JSONObject()
        ps.forEach { p ->
            val o = JSONObject().put("type", p.type).put("description", p.desc)
            p.enum?.let { o.put("enum", JSONArray(it)) }
            p.items?.let { o.put("items", it) }
            p.props?.let { o.put("properties", it) }
            props.put(p.name, o)
        }
        return JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required))))
    }

    /** Tools that rules can run on their own. */
    val ruleActionTools = listOf("set_dnd", "set_ringer", "set_volume", "set_brightness", "flashlight", "media_control", "play_media",
        "open_app", "navigate", "draft_whatsapp", "draft_sms", "call_phone", "notify_me", "open_url", "system_panel")

    val schemas: JSONArray by lazy {
        JSONArray(listOf(
            fn("call_phone", "Place a phone call to a contact name or number.", listOf("contact"),
                P("contact", "string", "Contact name as saved, or a phone number")),
            fn("draft_whatsapp", "Prepare a WhatsApp message to a contact. Opens WhatsApp with the text typed in; the user presses send. Use this for 'message/text/WhatsApp X' requests.", listOf("contact", "message"),
                P("contact", "string", "Contact name or phone number"), P("message", "string", "The message text, written in the user's voice")),
            fn("draft_sms", "Prepare an SMS to a contact in the SMS app; the user presses send.", listOf("contact", "message"),
                P("contact", "string", "Contact name or number"), P("message", "string", "Message text")),
            fn("draft_email", "Prepare an email in the user's mail app.", listOf("to", "subject", "body"),
                P("to", "string", "Email address(es), comma separated, or empty"), P("subject", "string", "Subject"), P("body", "string", "Body text")),
            fn("find_contact", "Look up contacts and their phone numbers.", listOf("query"), P("query", "string", "Name or part of it")),
            fn("open_app", "Open an installed app by name (e.g. 'Spotify', 'Camera', 'Settings', 'Uber').", listOf("app_name"), P("app_name", "string", "App name")),
            fn("open_url", "Open a web page or deep link.", listOf("url"), P("url", "string", "Full URL")),
            fn("web_search", "Search the live web for current information (news, prices, scores, facts after your knowledge cutoff).", listOf("query"), P("query", "string", "Search query")),
            fn("navigate", "Start turn-by-turn navigation in Google Maps.", listOf("destination"),
                P("destination", "string", "Address, place name, or a saved place like 'home'"),
                P("mode", "string", "Travel mode", listOf("driving", "walking", "bicycling", "two-wheeler", "transit"))),
            fn("set_alarm", "Set an alarm in the clock app.", listOf("hour", "minute"),
                P("hour", "integer", "0-23"), P("minute", "integer", "0-59"), P("label", "string", "Optional label"),
                P("days", "array", "Optional repeat days 1=Sun..7=Sat", items = JSONObject().put("type", "integer"))),
            fn("set_timer", "Start a countdown timer.", listOf("seconds"), P("seconds", "integer", "Duration in seconds"), P("label", "string", "Optional label")),
            fn("set_reminder", "Remind the user with a notification at a time.", listOf("text"),
                P("text", "string", "What to remind"), P("at", "string", "Local date-time ISO like 2026-12-02T18:30 (optional)"),
                P("in_minutes", "integer", "Alternatively minutes from now")),
            fn("calendar_events", "Read the user's upcoming calendar events.", listOf(), P("days_ahead", "integer", "How many days ahead (default 1)")),
            fn("create_event", "Create a calendar event.", listOf("title", "start"),
                P("title", "string", "Title"), P("start", "string", "Local ISO date-time e.g. 2026-12-05T15:00"),
                P("end", "string", "Local ISO end (default +1h)"), P("location", "string", "Optional"), P("description", "string", "Optional")),
            fn("set_dnd", "Turn Do Not Disturb on or off.", listOf("enabled"), P("enabled", "boolean", "true = on"),
                P("minutes", "integer", "Optional: auto turn off after N minutes")),
            fn("set_ringer", "Set ringer mode.", listOf("mode"), P("mode", "string", "Mode", listOf("normal", "vibrate", "silent"))),
            fn("set_volume", "Set a volume level.", listOf("stream", "percent"), P("stream", "string", "Which", listOf("media", "ring", "alarm", "notification", "call")), P("percent", "integer", "0-100")),
            fn("set_brightness", "Set screen brightness or auto.", listOf(), P("percent", "integer", "1-100"), P("auto", "boolean", "Use adaptive brightness")),
            fn("flashlight", "Turn the flashlight on or off.", listOf("on"), P("on", "boolean", "true = on")),
            fn("media_control", "Control whatever media is playing.", listOf("action"), P("action", "string", "Action", listOf("play", "pause", "toggle", "next", "previous", "stop"))),
            fn("play_media", "Play a song, artist, playlist or podcast in the user's music app.", listOf("query"), P("query", "string", "What to play")),
            fn("system_panel", "Show the quick panel for a setting Android does not let apps toggle directly.", listOf("panel"),
                P("panel", "string", "Which", listOf("wifi", "bluetooth", "mobile_data", "internet", "nfc", "volume", "airplane", "location", "hotspot", "battery_saver", "display", "settings"))),
            fn("device_status", "Battery, charging, network, storage, DND, ringer, current time.", listOf()),
            fn("get_location", "Current location as a place name and coordinates.", listOf()),
            fn("weather", "Current weather and today's forecast.", listOf(), P("place", "string", "City; omit for current location")),
            fn("recent_notifications", "Read recent notifications the phone received (messages, emails, apps).", listOf(),
                P("app", "string", "Optional app name filter e.g. WhatsApp, Gmail"), P("category", "string", "Optional", listOf("needs_you", "code", "fyi", "noise")),
                P("limit", "integer", "Default 15")),
            fn("search_memory", "Search everything Kairos has seen on this phone: past notifications/messages, screenshots text, saved vault items.", listOf("query"),
                P("query", "string", "Keywords, e.g. 'wifi password rahul'")),
            fn("latest_otp", "Get the most recent one-time code received.", listOf()),
            fn("read_sms", "Search SMS messages.", listOf(), P("query", "string", "Optional text/sender filter"), P("limit", "integer", "Default 10")),
            fn("feed", "Kairos's structured feed: deliveries, bills, flights, spending, scam alerts.", listOf(),
                P("kind", "string", "Which", listOf("delivery", "bill", "flight", "txn", "scam", "request", "otp"))),
            fn("vault", "List or save private notes/documents in the encrypted vault.", listOf("action"),
                P("action", "string", "list or save", listOf("list", "save")), P("title", "string", "For save"), P("content", "string", "For save"),
                P("type", "string", "e.g. note, id, ticket, warranty, password")),
            fn("remember", "Store a long-term fact about the user (preferences, people, routines). Use when the user says 'remember…' or shares a stable preference.", listOf("fact"), P("fact", "string", "One short fact")),
            fn("save_place", "Save a named place (home, work, gym) for rules and navigation.", listOf("name"),
                P("name", "string", "Place name"), P("address", "string", "Address; omit to use the current location"), P("radius_m", "integer", "Geofence radius, default 150")),
            fn("create_rule", "Create a background automation that runs on its own. Use for 'when/whenever/every time …' requests.", listOf("name", "trigger", "actions"),
                P("name", "string", "Short rule name"),
                P("trigger", "object", "type: bt_connected|bt_disconnected|charger_connected|charger_disconnected|headphones_connected|headphones_disconnected|time|battery_below|arrive|leave|notification. " +
                    "Fields: device (bluetooth name contains), time ('HH:mm'), days ([1..7], 1=Mon), percent, place (saved place name), app, contains.",
                    props = JSONObject()
                        .put("type", JSONObject().put("type", "string"))
                        .put("device", JSONObject().put("type", "string"))
                        .put("time", JSONObject().put("type", "string"))
                        .put("days", JSONObject().put("type", "array").put("items", JSONObject().put("type", "integer")))
                        .put("percent", JSONObject().put("type", "integer"))
                        .put("place", JSONObject().put("type", "string"))
                        .put("app", JSONObject().put("type", "string"))
                        .put("contains", JSONObject().put("type", "string"))),
                P("actions", "array", "Ordered actions; each {tool, args}. Allowed tools: ${ruleActionTools.joinToString()}.",
                    items = JSONObject().put("type", "object").put("properties", JSONObject()
                        .put("tool", JSONObject().put("type", "string").put("enum", JSONArray(ruleActionTools)))
                        .put("args", JSONObject().put("type", "object"))).put("required", JSONArray(listOf("tool", "args"))))),
            fn("list_rules", "List the user's automations.", listOf()),
            fn("delete_rule", "Delete an automation by id.", listOf("id"), P("id", "integer", "Rule id")),
            fn("phone_health", "Phone guardian report: battery health, storage, screen time, apps with sensitive permissions.", listOf()),
            fn("copy_to_clipboard", "Copy text to the clipboard.", listOf("text"), P("text", "string", "Text")),
            fn("notify_me", "Post a notification to the user.", listOf("title", "text"), P("title", "string", "Title"), P("text", "string", "Body")),
        ))
    }

    // ───────────────────────── Execution ─────────────────────────
    private val iso = DateTimeFormatter.ISO_LOCAL_DATE_TIME

    suspend fun run(ctx: Context, name: String, args: JSONObject, origin: Origin): ToolResult {
        val db = Db.get(ctx)
        val res = try { exec(ctx, name, args, origin) } catch (e: Exception) { ToolResult("Error: ${e.message ?: e.javaClass.simpleName}", ok = false) }
        if (name !in readOnly) db.log(origin.name.lowercase(), name, res.label.ifBlank { res.output.take(160) }, res.ok)
        return res
    }

    private val readOnly = setOf("find_contact", "calendar_events", "device_status", "get_location", "weather", "recent_notifications",
        "search_memory", "latest_otp", "read_sms", "feed", "list_rules", "phone_health", "web_search")

    private suspend fun exec(ctx: Context, name: String, a: JSONObject, origin: Origin): ToolResult {
        val db = Db.get(ctx)
        return when (name) {
            "call_phone" -> {
                val c = Contacts.resolve(ctx, a.getString("contact")) ?: return ToolResult("No contact found for '${a.optString("contact")}'. Ask the user for the number.", false)
                val direct = ctx.has(Manifest.permission.CALL_PHONE)
                val intent = Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(c.number)))
                if (origin == Origin.USER) launch(ctx, intent, origin, "Call ${c.name}", c.number)
                    .then(output = "Calling ${c.name} (${c.number}).", label = "Calling ${c.name}")
                else launch(ctx, intent, origin, "Call ${c.name}?", "Tap to call ${c.number}").then(output = "Asked the user to confirm calling ${c.name}.", label = "Call ${c.name} — waiting for tap")
            }
            "draft_whatsapp" -> {
                val c = Contacts.resolve(ctx, a.getString("contact")) ?: return ToolResult("No contact found for '${a.optString("contact")}'.", false)
                val msg = a.getString("message")
                val pkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { installed(ctx, it) }
                val uri = Uri.parse("https://api.whatsapp.com/send?phone=${Contacts.e164(ctx, c.number)}&text=${URLEncoder.encode(msg, "UTF-8").replace("+", "%20")}")
                val intent = Intent(Intent.ACTION_VIEW, uri).apply { pkg?.let { setPackage(it) } }
                draftNotification(ctx, "WhatsApp draft for ${c.name}", msg, intent)
                if (origin == Origin.USER) launch(ctx, intent, origin, "", "").then(output = "Opened WhatsApp chat with ${c.name} with the message typed in. The user must press send.", label = "WhatsApp draft → ${c.name}")
                else ToolResult("Draft for ${c.name} is waiting in notifications.", label = "WhatsApp draft → ${c.name}")
            }
            "draft_sms" -> {
                val c = Contacts.resolve(ctx, a.getString("contact")) ?: return ToolResult("No contact found.", false)
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(c.number))).putExtra("sms_body", a.getString("message"))
                draftNotification(ctx, "SMS draft for ${c.name}", a.getString("message"), intent)
                if (origin == Origin.USER) launch(ctx, intent, origin, "", "").then(output = "Opened SMS to ${c.name} with text ready; the user presses send.", label = "SMS draft → ${c.name}")
                else ToolResult("SMS draft waiting in notifications.", label = "SMS draft → ${c.name}")
            }
            "draft_email" -> {
                val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
                    putExtra(Intent.EXTRA_EMAIL, a.optString("to").split(",").map { it.trim() }.filter { it.isNotEmpty() }.toTypedArray())
                    putExtra(Intent.EXTRA_SUBJECT, a.optString("subject")); putExtra(Intent.EXTRA_TEXT, a.optString("body"))
                }
                draftNotification(ctx, "Email draft: ${a.optString("subject")}", a.optString("body"), intent)
                launch(ctx, intent, origin, "", "").then(output = "Email draft opened in the mail app.", label = "Email draft")
            }
            "find_contact" -> {
                val list = Contacts.search(ctx, a.getString("query"))
                if (!ctx.has(Manifest.permission.READ_CONTACTS)) ToolResult("Contacts permission not granted.", false)
                else ToolResult(JSONArray(list.map { JSONObject().put("name", it.name).put("number", it.number).put("type", it.type) }).toString())
            }
            "open_app" -> {
                val app = findApp(ctx, a.getString("app_name")) ?: return ToolResult("No installed app matches '${a.optString("app_name")}'.", false)
                launch(ctx, app.second, origin, "Open ${app.first}", "Tap to open").then(output = "Opened ${app.first}.", label = "Opened ${app.first}")
            }
            "open_url" -> {
                var u = a.getString("url"); if (!u.contains("://")) u = "https://$u"
                launch(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(u)), origin, "Open link", u).then(output = "Opened $u", label = "Opened link")
            }
            "web_search" -> {
                val p = Prefs(ctx)
                try { ToolResult(Groq(p.apiKey, p.model).webSearch(a.getString("query")).ifBlank { "No results." }) }
                catch (e: Exception) {
                    launch(ctx, Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, a.getString("query")), origin, "Search", a.getString("query"))
                    ToolResult("Live search unavailable (${e.message}); opened a browser search instead.", ok = false, launched = origin == Origin.USER)
                }
            }
            "navigate" -> {
                val dest = a.getString("destination")
                val place = db.place(dest)
                val q = place?.let { "${it.lat},${it.lng}" } ?: dest
                val mode = when (a.optString("mode")) { "walking" -> "w"; "bicycling" -> "b"; "two-wheeler" -> "l"; "transit" -> "r"; else -> "d" }
                val intent = if (mode == "r") Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&travelmode=transit&destination=" + Uri.encode(q)))
                else Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(q)}&mode=$mode")).setPackage("com.google.android.apps.maps")
                val final = if (intent.`package` != null && !installed(ctx, "com.google.android.apps.maps")) Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(q))) else intent
                launch(ctx, final, origin, "Navigate to $dest", "Tap to start").then(output = "Navigation to $dest started.", label = "Navigate → $dest")
            }
            "set_alarm" -> {
                val i = Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, a.getInt("hour")).putExtra(AlarmClock.EXTRA_MINUTES, a.getInt("minute"))
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                a.optString("label").takeIf { it.isNotBlank() }?.let { i.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
                a.optJSONArray("days")?.let { d -> i.putExtra(AlarmClock.EXTRA_DAYS, ArrayList((0 until d.length()).map { d.getInt(it) })) }
                if (origin == Origin.USER) { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); ToolResult("Alarm set for %02d:%02d.".format(a.getInt("hour"), a.getInt("minute")), label = "Alarm %02d:%02d".format(a.getInt("hour"), a.getInt("minute"))) }
                else { val at = nextTime(a.getInt("hour"), a.getInt("minute")); Scheduler.reminder(ctx, at, a.optString("label").ifBlank { "Alarm" }); ToolResult("Reminder alarm scheduled.") }
            }
            "set_timer" -> {
                val s = a.getInt("seconds")
                if (origin == Origin.USER) {
                    ctx.startActivity(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        .apply { a.optString("label").takeIf { it.isNotBlank() }?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) } }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else Scheduler.reminder(ctx, System.currentTimeMillis() + s * 1000L, a.optString("label").ifBlank { "Timer done" })
                ToolResult("Timer started for ${s / 60} min ${s % 60} s.", label = "Timer ${s / 60}m${s % 60}s")
            }
            "set_reminder" -> {
                val at = when {
                    a.has("in_minutes") -> System.currentTimeMillis() + a.getInt("in_minutes") * 60_000L
                    a.optString("at").isNotBlank() -> parseLocal(a.getString("at"))
                    else -> return ToolResult("Need 'at' or 'in_minutes'.", false)
                }
                if (at < System.currentTimeMillis() - 60_000) return ToolResult("That time is in the past.", false)
                Scheduler.reminder(ctx, at, a.getString("text"))
                ToolResult("Reminder set for ${fmtTime(at)}: ${a.getString("text")}", label = "Reminder ${fmtTime(at)}")
            }
            "calendar_events" -> {
                if (!ctx.has(Manifest.permission.READ_CALENDAR)) return ToolResult("Calendar permission not granted.", false)
                val ev = Calendar.upcoming(ctx, 24 * a.optInt("days_ahead", 1).coerceIn(1, 31))
                ToolResult(if (ev.isEmpty()) "No events." else JSONArray(ev.take(25).map {
                    JSONObject().put("title", it.title).put("start", fmtTime(it.begin)).put("end", fmtTime(it.end)).put("location", it.location).put("all_day", it.allDay)
                }).toString())
            }
            "create_event" -> {
                val start = parseLocal(a.getString("start"))
                val end = a.optString("end").takeIf { it.isNotBlank() }?.let { parseLocal(it) } ?: (start + 3_600_000)
                val id = Calendar.create(ctx, a.getString("title"), start, end, a.optString("location").ifBlank { null }, a.optString("description").ifBlank { null })
                if (id != null) ToolResult("Event '${a.getString("title")}' created for ${fmtTime(start)}.", label = "Event: ${a.getString("title")}")
                else {
                    val i = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end).putExtra(CalendarContract.Events.TITLE, a.getString("title"))
                        .putExtra(CalendarContract.Events.EVENT_LOCATION, a.optString("location"))
                    launch(ctx, i, origin, "Add event", a.getString("title")).then(output = "Opened the calendar to add the event (no write access).")
                }
            }
            "set_dnd" -> {
                val on = a.getBoolean("enabled")
                if (!Controls.setDnd(ctx, on)) return ToolResult("Do Not Disturb access not granted. Ask the user to enable it in Kairos → Settings → Permissions.", false)
                val mins = a.optInt("minutes", 0)
                if (on && mins > 0) Scheduler.dndOff(ctx, System.currentTimeMillis() + mins * 60_000L)
                ToolResult("Do Not Disturb ${if (on) "on" else "off"}${if (on && mins > 0) " for $mins min" else ""}.", label = "DND ${if (on) "on" else "off"}")
            }
            "set_ringer" -> if (Controls.setRinger(ctx, a.getString("mode"))) ToolResult("Ringer set to ${a.getString("mode")}.", label = "Ringer ${a.getString("mode")}") else ToolResult("Needs Do Not Disturb access.", false)
            "set_volume" -> if (Controls.setVolume(ctx, a.getString("stream"), a.getInt("percent"))) ToolResult("${a.getString("stream")} volume ${a.getInt("percent")}%.", label = "Volume ${a.getInt("percent")}%") else ToolResult("Could not change volume (DND may block it).", false)
            "set_brightness" -> if (Controls.setBrightness(ctx, a.optInt("percent", 50), a.optBoolean("auto", false))) ToolResult("Brightness updated.", label = "Brightness") else ToolResult("Needs 'Modify system settings' permission.", false)
            "flashlight" -> if (Controls.torch(ctx, a.getBoolean("on"))) ToolResult("Flashlight ${if (a.getBoolean("on")) "on" else "off"}.", label = "Torch ${if (a.getBoolean("on")) "on" else "off"}") else ToolResult("No flashlight available.", false)
            "media_control" -> { Controls.media(ctx, a.getString("action")); ToolResult("Media: ${a.getString("action")}.", label = "Media ${a.getString("action")}") }
            "play_media" -> {
                val q = a.getString("query")
                val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, q).putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                val target = if (i.resolveActivity(ctx.packageManager) != null) i else Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=" + Uri.encode(q)))
                launch(ctx, target, origin, "Play $q", "Tap to play").then(output = "Playing $q.", label = "Play $q")
            }
            "system_panel" -> {
                val action = when (a.getString("panel")) {
                    "wifi" -> Settings.Panel.ACTION_WIFI; "internet", "mobile_data" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
                    "nfc" -> Settings.Panel.ACTION_NFC; "volume" -> Settings.Panel.ACTION_VOLUME
                    "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS; "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
                    "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS; "hotspot" -> Settings.ACTION_WIRELESS_SETTINGS
                    "battery_saver" -> Settings.ACTION_BATTERY_SAVER_SETTINGS; "display" -> Settings.ACTION_DISPLAY_SETTINGS
                    else -> Settings.ACTION_SETTINGS
                }
                launch(ctx, Intent(action), origin, "Open ${a.getString("panel")} controls", "Tap to open").then(output = "Opened the ${a.getString("panel")} panel; Android requires the user to tap the toggle.", label = "Panel: ${a.getString("panel")}")
            }
            "device_status" -> ToolResult(Status.summary(ctx).toString())
            "get_location" -> {
                val l = Where.current(ctx) ?: return ToolResult("Location unavailable (permission or GPS off).", false)
                ToolResult(JSONObject().put("place", Where.reverse(ctx, l.latitude, l.longitude) ?: "unknown").put("lat", l.latitude).put("lng", l.longitude).put("accuracy_m", l.accuracy.toInt()).toString())
            }
            "weather" -> {
                val w = Wx.get(ctx, a.optString("place").ifBlank { null }, 10 * 60_000) ?: return ToolResult("Weather unavailable.", false)
                ToolResult(JSONObject().put("place", w.place).put("now", "${w.temp}°C ${w.description}").put("feels_like", w.feels).put("high", w.hi).put("low", w.lo)
                    .put("rain_chance_pct", w.rainChance).put("next_hours", w.nextHours).toString())
            }
            "recent_notifications" -> {
                val cls = a.optString("category").ifBlank { null }
                val rows = db.notifs(cls = cls, pkgLike = a.optString("app").ifBlank { null }, limit = a.optInt("limit", 15).coerceIn(1, 50))
                ToolResult(if (rows.isEmpty()) "None (is notification access granted?)" else JSONArray(rows.map { JSONObject().put("app", it.app).put("title", it.title).put("text", it.text.take(300)).put("time", fmtTime(it.ts)).put("class", it.cls) }).toString())
            }
            "search_memory" -> {
                val q = a.getString("query")
                val hits = db.searchMemory(q, 15).map { JSONObject().put("source", it.src).put("title", it.title).put("text", it.body.take(400)).put("time", if (it.ts > 0) fmtTime(it.ts) else "") }
                val vault = db.vault().filter { v -> q.lowercase().split(" ").filter { it.length > 2 }.any { (v.title + " " + v.content).lowercase().contains(it) } }
                    .take(5).map { JSONObject().put("source", "vault:${it.type}").put("title", it.title).put("text", it.content.take(400)) }
                val sms = Sms.search(ctx, q.split(" ").maxByOrNull { it.length }, 5)
                val all = hits + vault + sms
                ToolResult(if (all.isEmpty()) "Nothing found in memory for '$q'." else JSONArray(all).toString())
            }
            "latest_otp" -> {
                val o = db.items("otp", 1).firstOrNull() ?: return ToolResult("No recent code.")
                ToolResult("Code ${o.title} from ${o.subtitle}, received ${fmtTime(o.ts)}.")
            }
            "read_sms" -> if (!ctx.has(Manifest.permission.READ_SMS)) ToolResult("SMS permission not granted.", false)
                else ToolResult(JSONArray(Sms.search(ctx, a.optString("query").ifBlank { null }, a.optInt("limit", 10).coerceIn(1, 30))).toString())
            "feed" -> {
                val items = db.items(a.optString("kind").ifBlank { null }, 20)
                ToolResult(if (items.isEmpty()) "Empty." else JSONArray(items.map { JSONObject().put("kind", it.kind).put("title", it.title).put("detail", it.subtitle).put("time", fmtTime(it.ts)).put("data", it.data) }).toString())
            }
            "vault" -> if (a.getString("action") == "save") {
                db.addVault(a.optString("type").ifBlank { "note" }, a.optString("title").ifBlank { "Note" }, a.optString("content"))
                ToolResult("Saved to the encrypted vault.", label = "Vault: ${a.optString("title")}")
            } else ToolResult(JSONArray(db.vault().take(30).map { JSONObject().put("type", it.type).put("title", it.title).put("content", it.content.take(300)) }).toString())
            "remember" -> { db.addFact(a.getString("fact")); ToolResult("Remembered.", label = "Remembered: ${a.getString("fact").take(40)}") }
            "save_place" -> {
                val nm = a.getString("name")
                val coords = a.optString("address").takeIf { it.isNotBlank() }?.let { Where.geocode(ctx, it) }
                    ?: Where.current(ctx)?.let { it.latitude to it.longitude } ?: return ToolResult("Couldn't get a location for '$nm'.", false)
                db.savePlace(Place(nm, coords.first, coords.second, a.optInt("radius_m", 150).toFloat()))
                RuleEngine.syncGeofences(ctx)
                ToolResult("Saved place '$nm'.", label = "Place: $nm")
            }
            "create_rule" -> {
                val rule = JSONObject().put("name", a.getString("name")).put("trigger", a.getJSONObject("trigger")).put("actions", a.getJSONArray("actions"))
                RuleEngine.validate(ctx, rule)?.let { return ToolResult("Rule not created: $it", false) }
                val id = db.addRule(rule)
                RuleEngine.syncAll(ctx)
                ToolResult("Rule #$id '${a.getString("name")}' is active: ${RuleEngine.describe(rule)}", label = "Rule: ${a.getString("name")}")
            }
            "list_rules" -> ToolResult(JSONArray(db.rules().map { JSONObject().put("id", it.id).put("enabled", it.enabled).put("rule", RuleEngine.describe(it.json)) }).toString())
            "delete_rule" -> { db.deleteRule(a.getLong("id")); RuleEngine.syncAll(ctx); ToolResult("Rule deleted.", label = "Rule deleted") }
            "phone_health" -> ToolResult(Guardian.report(ctx).toString())
            "copy_to_clipboard" -> {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Kairos", a.getString("text")))
                ToolResult("Copied.", label = "Copied")
            }
            "notify_me" -> {
                Notifier.post(ctx, ("n" + a.getString("title")).hashCode(), Notifier.builder(ctx, Notifier.CH_ALERTS, a.getString("title"), a.getString("text")).build())
                ToolResult("Notified.", label = "Notification")
            }
            else -> ToolResult("Unknown tool $name", false)
        }.also { if (it.ok) Widgets.refreshSoon(ctx) }
    }

    // ───────────────────────── Helpers ─────────────────────────
    /** USER origin → start now. AUTONOMOUS → Android blocks background launches, so offer it as a one-tap notification. */
    fun launch(ctx: Context, intent: Intent, origin: Origin, title: String, text: String): ToolResult {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (origin == Origin.USER) {
            try { ctx.startActivity(intent); ToolResult("ok", launched = true) }
            catch (e: Exception) { ToolResult("Couldn't open: ${e.message}", ok = false) }
        } else {
            val pi = PendingIntent.getActivity(ctx, (title + text).hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notifier.builder(ctx, Notifier.CH_DRAFTS, title, text).setContentIntent(pi).setPriority(NotificationCompat.PRIORITY_HIGH).build()
            Notifier.post(ctx, (title + text).hashCode(), n)
            ToolResult("Offered as a notification.")
        }
    }

    private fun draftNotification(ctx: Context, title: String, msg: String, intent: Intent) {
        val id = (title + msg).hashCode()
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(ctx, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notifier.builder(ctx, Notifier.CH_DRAFTS, title, msg)
            .setContentIntent(pi)
            .addAction(0, "Open & send", pi)
            .addAction(0, "Copy", Notifier.actionIntent(ctx, "copy", id, mapOf("text" to msg)))
            .build()
        Notifier.post(ctx, id, n)
    }

    private fun installed(ctx: Context, pkg: String) = runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    fun findApp(ctx: Context, name: String): Pair<String, Intent>? {
        val q = name.lowercase().trim()
        special(q)?.let { return name to it }
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val best = apps.map { it to it.loadLabel(pm).toString() }
            .minByOrNull { (_, label) -> val l = label.lowercase(); when { l == q -> 0; l.startsWith(q) -> 1; l.contains(q) -> 2; q.contains(l) -> 3; else -> 99 } }
            ?.takeIf { (_, label) -> val l = label.lowercase(); l == q || l.startsWith(q) || l.contains(q) || q.contains(l) } ?: return null
        val launch = pm.getLaunchIntentForPackage(best.first.activityInfo.packageName) ?: return null
        return best.second to launch
    }

    private fun special(q: String): Intent? = when (q) {
        "camera" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        "video camera", "video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
        "settings" -> Intent(Settings.ACTION_SETTINGS)
        "dialer", "phone" -> Intent(Intent.ACTION_DIAL)
        else -> null
    }

    fun parseLocal(s: String): Long {
        val t = s.trim().replace(" ", "T")
        return runCatching { ZonedDateTime.parse(t).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(if (t.length == 16) "$t:00" else t, iso).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull()
            ?: throw IllegalArgumentException("Bad date-time '$s' (use YYYY-MM-DDTHH:MM)")
    }

    fun nextTime(h: Int, m: Int): Long {
        var t = ZonedDateTime.now().withHour(h).withMinute(m).withSecond(0).withNano(0)
        if (!t.isAfter(ZonedDateTime.now())) t = t.plusDays(1)
        return t.toInstant().toEpochMilli()
    }

}

/** Replace the output only when the underlying action succeeded. */
fun ToolResult.then(output: String, label: String = this.label): ToolResult = if (ok) copy(output = output, label = label) else this
