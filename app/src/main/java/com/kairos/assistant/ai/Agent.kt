package com.kairos.assistant.ai

import android.content.Context
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.Calendar
import com.kairos.assistant.device.Status
import com.kairos.assistant.device.fmtClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A visible step of the agent's work, rendered as a chip/card in the UI. */
data class Step(val tool: String, val label: String, val state: State, val detail: String = "") {
    enum class State { RUNNING, DONE, FAILED }
}

data class AgentReply(val text: String, val steps: List<Step>, val launchedApp: Boolean)

/**
 * Tool-using agent loop on Groq (OpenAI-compatible function calling).
 * Keeps a short rolling history so follow-ups ("message him too") work.
 */
class Agent(private val ctx: Context) {
    private val prefs = Prefs(ctx)
    private val history = JSONArray()

    fun reset() { while (history.length() > 0) history.remove(0) }

    suspend fun ask(
        userText: String,
        origin: Origin = Origin.USER,
        screenContext: String? = null,
        selection: String? = null,
        onStep: (Step) -> Unit = {},
    ): AgentReply {
        val groq = Groq(prefs.apiKey, prefs.model)
        val sys = withContext(Dispatchers.IO) { systemPrompt(screenContext, selection) }
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", sys))
        for (i in 0 until history.length()) messages.put(history.get(i))
        val userMsg = JSONObject().put("role", "user").put("content", userText)
        messages.put(userMsg)

        val steps = mutableListOf<Step>()
        var launched = false
        var finalText = ""
        for (round in 0 until MAX_ROUNDS) {
            val msg = groq.chat(messages, Tools.schemas)
            val calls = msg.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0) {
                finalText = msg.optString("content").trim().ifBlank { if (steps.isNotEmpty()) "Done." else "…" }
                break
            }
            val assistant = JSONObject().put("role", "assistant").put("tool_calls", calls)
            msg.optString("content").takeIf { it.isNotBlank() && it != "null" }?.let { assistant.put("content", it) }
            messages.put(assistant)
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                val fn = call.getJSONObject("function")
                val name = fn.getString("name")
                val args = runCatching { JSONObject(fn.optString("arguments").ifBlank { "{}" }) }.getOrDefault(JSONObject())
                val pretty = prettyName(name, args)
                onStep(Step(name, pretty, Step.State.RUNNING))
                val res = withContext(Dispatchers.IO) { Tools.run(ctx, name, args, origin) }
                if (res.launched) launched = true
                val step = Step(name, res.label.ifBlank { pretty }, if (res.ok) Step.State.DONE else Step.State.FAILED, res.output.take(240))
                steps += step; onStep(step)
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.optString("id")).put("content", res.output.take(6000)))
            }
            if (round == MAX_ROUNDS - 1) finalText = "I did what I could: " + steps.joinToString { it.label }
        }

        // Rolling memory: keep user + final assistant text only (tool chatter is not needed for follow-ups)
        history.put(userMsg)
        history.put(JSONObject().put("role", "assistant").put("content", finalText))
        while (history.length() > 12) history.remove(0)
        return AgentReply(finalText, steps, launched)
    }

    private fun systemPrompt(screen: String?, selection: String?): String {
        val db = Db.get(ctx)
        val now = ZonedDateTime.now()
        val facts = db.facts().joinToString("\n") { "- ${it.second}" }.ifBlank { "(none yet)" }
        val places = db.places().joinToString { it.name }.ifBlank { "(none)" }
        val next = Calendar.upcoming(ctx, 12).take(3).joinToString("; ") { "${fmtClock(it.begin)} ${it.title}" }.ifBlank { "nothing in the next 12h" }
        val status = runCatching { Status.summary(ctx) }.getOrNull()
        return buildString {
            appendLine("You are Kairos, the user's personal phone intelligence on Android. You act; you don't just talk.")
            appendLine("Now: ${now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, HH:mm", Locale.ENGLISH))} (${now.zone.id}). ISO date today: ${now.toLocalDate()}.")
            if (prefs.userName.isNotBlank()) appendLine("User's name: ${prefs.userName}.")
            status?.let { appendLine("Phone: battery ${it.optInt("battery_percent")}%${if (it.optBoolean("charging")) " charging" else ""}, network ${it.optString("network")}, DND ${if (it.optBoolean("do_not_disturb")) "on" else "off"}, ringer ${it.optString("ringer")}.") }
            appendLine("Next on calendar: $next. Saved places: $places.")
            appendLine("What you know about the user:\n$facts")
            appendLine()
            appendLine("RULES:")
            appendLine("- Use tools to actually do things. Chain several tools when needed (e.g. find_contact → draft_whatsapp; weather → reply).")
            appendLine("- Messaging is draft-only: draft_whatsapp / draft_sms / draft_email open the app with text ready; the user presses send. Never claim a message was sent.")
            appendLine("- 'Message/text X' means WhatsApp unless the user says SMS. Write messages naturally in the user's voice and language (Hindi/Hinglish if they use it).")
            appendLine("- Calls: call_phone places the call directly when the user asks.")
            appendLine("- 'When/whenever/every time …' → create_rule. 'Remind me' → set_reminder. 'Remember …' → remember.")
            appendLine("- For personal info (what someone sent, a code, a password, a booking), use search_memory / recent_notifications / read_sms / feed before saying you don't know.")
            appendLine("- For live facts (news, prices, scores), use web_search.")
            appendLine("- Wi-Fi/Bluetooth/mobile data/airplane can't be toggled by apps on modern Android: use system_panel and say one tap is needed.")
            appendLine("- Never make payments, delete data, or share the user's location with others.")
            appendLine("- Reply in 1-2 short sentences, plain text, no markdown, same language as the user. After an action, just confirm what happened.")
            if (!screen.isNullOrBlank()) appendLine("\nTEXT CURRENTLY ON THE USER'S SCREEN (from the assist capture):\n\"\"\"\n${screen.take(6000)}\n\"\"\"")
            if (!selection.isNullOrBlank()) appendLine("\nTHE USER SELECTED THIS ON SCREEN (focus on it):\n\"\"\"\n${selection.take(4000)}\n\"\"\"")
        }
    }

    companion object {
        private const val MAX_ROUNDS = 6

        fun prettyName(tool: String, a: JSONObject): String = when (tool) {
            "call_phone" -> "Calling ${a.optString("contact")}"
            "draft_whatsapp" -> "Drafting WhatsApp to ${a.optString("contact")}"
            "draft_sms" -> "Drafting SMS to ${a.optString("contact")}"
            "draft_email" -> "Drafting email"
            "find_contact" -> "Finding ${a.optString("query")}"
            "open_app" -> "Opening ${a.optString("app_name")}"
            "web_search" -> "Searching the web"
            "navigate" -> "Route to ${a.optString("destination")}"
            "weather" -> "Checking weather"
            "search_memory" -> "Searching memory"
            "recent_notifications" -> "Reading notifications"
            "calendar_events" -> "Reading calendar"
            "create_event" -> "Adding to calendar"
            "create_rule" -> "Creating automation"
            "set_reminder" -> "Setting reminder"
            "set_dnd" -> "Do Not Disturb"
            "flashlight" -> "Flashlight"
            "phone_health" -> "Scanning phone health"
            else -> tool.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
    }
}
