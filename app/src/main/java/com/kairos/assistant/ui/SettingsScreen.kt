package com.kairos.assistant.ui

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kairos.assistant.BuildConfig
import com.kairos.assistant.ai.Groq
import com.kairos.assistant.assist.KairosVoiceService
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.Guardian
import com.kairos.assistant.device.fmtTime
import com.kairos.assistant.device.has
import com.kairos.assistant.rules.RuleEngine
import com.kairos.assistant.services.WakeWordService
import com.kairos.assistant.services.WakeBus
import com.kairos.assistant.work.IndexWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class Perm(val title: String, val why: String, val granted: Boolean, val action: () -> Unit)

private fun runtimePerms(): Array<String> = buildList {
    add(Manifest.permission.RECORD_AUDIO); add(Manifest.permission.READ_CONTACTS); add(Manifest.permission.CALL_PHONE)
    add(Manifest.permission.READ_CALENDAR); add(Manifest.permission.WRITE_CALENDAR); add(Manifest.permission.READ_SMS)
    add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= 33) { add(Manifest.permission.POST_NOTIFICATIONS); add(Manifest.permission.READ_MEDIA_IMAGES) } else add(Manifest.permission.READ_EXTERNAL_STORAGE)
    if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
}.toTypedArray()

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    val reqMany = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++; RuleEngine.syncAll(ctx) }
    val reqOne = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++; RuleEngine.syncAll(ctx) }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            KairosOrb(52.dp)
            Spacer(Modifier.width(12.dp))
            Column { Text("You & Kairos", style = K.h1); Text("Brain, voice, access, privacy", style = K.small) }
        }
        Spacer(Modifier.height(20.dp))

        // ── Brain
        Section("BRAIN")
        Glass {
            var key by remember { mutableStateOf(prefs.apiKey) }
            var model by remember { mutableStateOf(prefs.model) }
            var show by remember { mutableStateOf(false) }
            var test by remember { mutableStateOf("") }
            Label("Groq API key")
            Field(key, { key = it }, "gsk_…", if (show) VisualTransformation.None else PasswordVisualTransformation())
            Text(if (show) "Hide" else "Show", style = K.small.copy(color = K.cyan), modifier = Modifier.padding(top = 4.dp).clickable { show = !show })
            Spacer(Modifier.height(10.dp))
            Label("Model")
            Field(model, { model = it }, Prefs.DEFAULT_MODEL)
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GradientButton("Save & test", Modifier.weight(1f), Icons.Rounded.Key) {
                    prefs.apiKey = key; prefs.model = model; test = "Testing…"
                    scope.launch {
                        test = try {
                            val r = Groq(prefs.apiKey, prefs.model).chat(JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with exactly: Kairos online")), null, maxTokens = 800)
                            "✓ " + r.optString("content").take(80)
                        } catch (e: Exception) { "✗ " + (e.message ?: "failed") }
                    }
                }
            }
            if (test.isNotBlank()) Text(test, style = K.small.copy(color = if (test.startsWith("✓")) K.green else if (test.startsWith("✗")) K.red else K.dim), modifier = Modifier.padding(top = 8.dp))
            Text("Stored encrypted with the Android Keystore. Get a key at console.groq.com.", style = K.small.copy(fontSize = 11.sp), modifier = Modifier.padding(top = 8.dp))
        }

        // ── Profile
        Section("ABOUT YOU")
        Glass {
            var name by remember { mutableStateOf(prefs.userName) }
            var cc by remember { mutableStateOf(prefs.countryCode) }
            Label("Your name"); Field(name, { name = it; prefs.userName = it }, "Name")
            Spacer(Modifier.height(10.dp))
            Label("Country calling code (for WhatsApp)"); Field(cc, { cc = it.filter(Char::isDigit); prefs.countryCode = cc }, "91")
            val facts by produceState(emptyList<Pair<Long, String>>(), tick) { value = withContext(Dispatchers.IO) { Db.get(ctx).facts() } }
            if (facts.isNotEmpty()) {
                Spacer(Modifier.height(14.dp)); Label("What Kairos remembers")
                facts.forEach { (id, f) ->
                    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("• $f", style = K.small.copy(color = K.text), modifier = Modifier.weight(1f))
                        Icon(Icons.Rounded.Close, "Forget", tint = K.faint, modifier = Modifier.size(28.dp).clip(CircleShape).clickable { Db.get(ctx).deleteFact(id); tick++ }.padding(6.dp))
                    }
                }
            }
        }

        // ── Voice
        Section("VOICE")
        Glass {
            var voice by remember { mutableStateOf(prefs.voiceReplies) }
            Toggle("Speak replies", "When you talk to Kairos, it answers out loud", voice) { voice = it; prefs.voiceReplies = it }
            val running by WakeBus.running.collectAsState()
            var wake by remember { mutableStateOf(prefs.wakeEnabled) }
            var progress by remember { mutableFloatStateOf(-1f) }
            var err by remember { mutableStateOf("") }
            Toggle("“Hey Kairo”", if (running) "Listening on-device (nothing leaves the phone until you speak to it)" else "Wake Kairos hands-free. Offline detector, ~40 MB download.", wake) { on ->
                err = ""
                if (!on) { wake = false; prefs.wakeEnabled = false; WakeWordService.stop(ctx); return@Toggle }
                if (!ctx.has(Manifest.permission.RECORD_AUDIO)) { reqOne.launch(Manifest.permission.RECORD_AUDIO); return@Toggle }
                if (!WakeWordService.modelReady(ctx)) {
                    progress = 0f
                    scope.launch {
                        val e = WakeWordService.downloadModel(ctx) { p -> progress = p }
                        progress = -1f
                        if (e == null) { wake = true; prefs.wakeEnabled = true; WakeWordService.start(ctx) } else err = e
                    }
                } else { wake = true; prefs.wakeEnabled = true; WakeWordService.start(ctx) }
            }
            if (progress >= 0f) { LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth().padding(vertical = 8.dp), color = K.violet, trackColor = Color(0x22FFFFFF)); Text("Downloading wake-word model… ${(progress * 100).toInt()}%", style = K.small) }
            if (err.isNotBlank()) Text(err, style = K.small.copy(color = K.red))
            var screenOnly by remember { mutableStateOf(prefs.wakeScreenOnOnly) }
            Toggle("Only while screen is on", "Saves battery: mic is fully off when the screen is off", screenOnly) { screenOnly = it; prefs.wakeScreenOnOnly = it }
        }

        // ── Autonomy
        Section("AUTONOMY")
        Glass {
            var paused by remember { mutableStateOf(prefs.paused) }
            Toggle("Pause Kairos", "Stops rules, alerts and listening until you resume", paused) {
                paused = it; prefs.paused = it
                if (it) WakeWordService.stop(ctx) else if (prefs.wakeEnabled) WakeWordService.start(ctx)
            }
            var budget by remember { mutableFloatStateOf(prefs.interruptionBudget.toFloat()) }
            Spacer(Modifier.height(6.dp))
            Text("Proactive interruptions per day: ${budget.toInt()}", color = K.text, fontWeight = FontWeight.SemiBold)
            Text("Silence is a feature. Scam warnings, reminders and flights always come through.", style = K.small)
            Slider(budget, { budget = it; prefs.interruptionBudget = it.toInt() }, valueRange = 0f..10f, steps = 9, colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = K.violet))
            var noise by remember { mutableStateOf(prefs.autoHideNoise) }
            Toggle("Hold back noise", "Hide promos & spam notifications; see them in Feed → Noise", noise) { noise = it; prefs.autoHideNoise = it }
            var scam by remember { mutableStateOf(prefs.scamShield) }
            Toggle("Scam shield", "Warn about suspicious SMS/WhatsApp messages", scam) { scam = it; prefs.scamShield = it }
            var otp by remember { mutableStateOf(prefs.otpAlerts) }
            Toggle("One-tap codes", "Copy OTPs straight from a Kairos notification", otp) { otp = it; prefs.otpAlerts = it }
            var brief by remember { mutableStateOf(prefs.morningBrief) }
            Toggle("Morning brief", "A quiet summary on your first unlock after 6 am", brief) { brief = it; prefs.morningBrief = it }
            Spacer(Modifier.height(8.dp))
            Text("Rules: reversible actions run on their own (DND, volume, brightness, torch, media). Calls and app launches from background rules wait for your tap. Messages are always drafts — you press send.", style = K.small.copy(fontSize = 12.sp))
        }

        // ── Permissions
        Section("ACCESS")
        val perms = remember(tick) { permissions(ctx) { p -> reqOne.launch(p) } }
        val granted = perms.count { it.granted }
        Glass(tint = if (granted == perms.size) K.green else K.amber) {
            Text("$granted of ${perms.size} granted", style = K.h2)
            Text("Kairos only works as well as what it can see and do.", style = K.small)
            Spacer(Modifier.height(10.dp))
            GradientButton("Grant all basic permissions", Modifier.fillMaxWidth(), Icons.Rounded.Security) { reqMany.launch(runtimePerms()) }
            Spacer(Modifier.height(10.dp))
            perms.forEach { p ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(enabled = !p.granted) { p.action() }.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (p.granted) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, null, tint = if (p.granted) K.green else K.amber, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.title, color = K.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(p.why, style = K.small.copy(fontSize = 12.sp))
                    }
                    if (!p.granted) Text("Grant", color = K.cyan, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Android 13+ blocks Notification access for apps installed from an APK. If you see “Restricted setting”: App info → ⋮ (top-right) → Allow restricted settings, then try again.",
                style = K.small.copy(color = K.amber, fontSize = 12.sp))
            Text("Open App info", style = K.small.copy(color = K.cyan, fontWeight = FontWeight.Bold), modifier = Modifier.padding(top = 6.dp).clickable {
                open(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
            })
        }

        // ── Guardian
        Section("PHONE GUARDIAN")
        var report by remember { mutableStateOf<JSONObject?>(null) }
        Glass(tint = K.cyan) {
            if (report == null) GradientButton("Run health check", Modifier.fillMaxWidth()) { scope.launch { report = withContext(Dispatchers.IO) { Guardian.report(ctx) } } }
            report?.let { r ->
                KV("Battery", r.optString("battery")); KV("Storage", r.optString("storage"))
                r.optString("note").takeIf { it.isNotBlank() }?.let { Text(it, style = K.small.copy(color = K.amber)) }
                r.optJSONObject("screen_time_24h_min")?.let { o -> Spacer(Modifier.height(8.dp)); Label("Screen time (24 h)"); o.keys().forEach { k -> KV(k, "${o.optInt(k)} min") } }
                r.optJSONObject("largest_apps_mb")?.let { o -> Spacer(Modifier.height(8.dp)); Label("Largest apps"); o.keys().forEach { k -> KV(k, "${o.optInt(k)} MB") } }
                r.optJSONObject("apps_with_sensitive_access")?.let { o -> Spacer(Modifier.height(8.dp)); Label("Apps with sensitive access"); o.keys().forEach { k -> KV(k, o.optString(k)) } }
                Spacer(Modifier.height(8.dp))
                Text("Refresh", style = K.small.copy(color = K.cyan, fontWeight = FontWeight.Bold), modifier = Modifier.clickable { report = null })
            }
        }

        // ── Memory & activity
        Section("MEMORY & ACTIVITY")
        Glass {
            var indexed by remember { mutableStateOf(false) }
            Text(if (indexed) "Indexing screenshots in the background…" else "Index new screenshots now", style = K.body.copy(color = K.cyan, fontWeight = FontWeight.Bold),
                modifier = Modifier.clickable(enabled = !indexed) { IndexWorker.runNow(ctx); indexed = true }.padding(vertical = 6.dp))
            Text("Normally runs on-device only while charging.", style = K.small.copy(fontSize = 12.sp))
            val logs by produceState(emptyList<com.kairos.assistant.core.LogRow>(), tick) { value = withContext(Dispatchers.IO) { Db.get(ctx).logs(40) } }
            Spacer(Modifier.height(10.dp)); Label("Recent actions")
            if (logs.isEmpty()) Text("Nothing yet.", style = K.small)
            logs.forEach { l ->
                Row(Modifier.padding(vertical = 3.dp)) {
                    Box(Modifier.padding(top = 6.dp)) { Dot(if (l.ok) K.green else K.red, 6.dp) }
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(l.summary, color = K.text, fontSize = 13.sp)
                        Text("${fmtTime(l.ts)} · ${l.origin} · ${l.tool}", style = K.small.copy(fontSize = 11.sp))
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("Kairos ${BuildConfig.VERSION_NAME} · Your data stays on this phone. Only your requests (and the context needed to answer them) are sent to Groq.", style = K.small.copy(fontSize = 11.sp, color = K.faint))
        Spacer(Modifier.height(140.dp))
    }
}

private fun permissions(ctx: Context, ask: (String) -> Unit): List<Perm> {
    val pkg = ctx.packageName
    val nm = ctx.getSystemService(NotificationManager::class.java)
    val listenerOn = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(pkg)
    val list = mutableListOf(
        Perm("Notification access", "Triage, codes, flights, deliveries, memory, scam shield", listenerOn) {
            open(ctx, if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(ctx, com.kairos.assistant.services.KairosNotificationListener::class.java).flattenToString()) else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        },
        Perm("Default digital assistant", "Long-press Home to summon Kairos, see & select your screen", KairosVoiceService.isDefault(ctx)) {
            open(ctx, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS), Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        },
        Perm("Microphone", "Talk to Kairos", ctx.has(Manifest.permission.RECORD_AUDIO)) { ask(Manifest.permission.RECORD_AUDIO) },
        Perm("Contacts", "Call and message people by name", ctx.has(Manifest.permission.READ_CONTACTS)) { ask(Manifest.permission.READ_CONTACTS) },
        Perm("Phone calls", "Place calls directly", ctx.has(Manifest.permission.CALL_PHONE)) { ask(Manifest.permission.CALL_PHONE) },
        Perm("Calendar", "Meetings, leave-now alerts, add events", ctx.has(Manifest.permission.READ_CALENDAR) && ctx.has(Manifest.permission.WRITE_CALENDAR)) { ask(Manifest.permission.READ_CALENDAR) },
        Perm("SMS (read)", "Search messages, bank alerts, OTP history", ctx.has(Manifest.permission.READ_SMS)) { ask(Manifest.permission.READ_SMS) },
        Perm("Location", "Weather, places, navigation", ctx.has(Manifest.permission.ACCESS_FINE_LOCATION)) { ask(Manifest.permission.ACCESS_FINE_LOCATION) },
        Perm("Location all the time", "Arrive/leave rules, airport boarding pass", ctx.has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            if (!ctx.has(Manifest.permission.ACCESS_FINE_LOCATION)) ask(Manifest.permission.ACCESS_FINE_LOCATION) else ask(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        },
        Perm("Photos", "Read screenshots & saved passes (on-device)", ctx.has(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)) {
            ask(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)
        },
        Perm("Do Not Disturb control", "Silence, focus, ringer modes", nm.isNotificationPolicyAccessGranted) { open(ctx, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) },
        Perm("Modify system settings", "Brightness control", Settings.System.canWrite(ctx)) { open(ctx, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$pkg"))) },
        Perm("Display over other apps", "Open instantly after “Hey Kairo”", Settings.canDrawOverlays(ctx)) { open(ctx, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg"))) },
        Perm("Usage access", "Phone guardian: screen time, app sizes", Guardian.usageAccess(ctx)) { open(ctx, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
        Perm("Keep permissions forever", "Stop Android removing access if unused", Build.VERSION.SDK_INT < 30 || runCatching { ctx.packageManager.isAutoRevokeWhitelisted }.getOrDefault(true)) {
            open(ctx, Intent(Intent.ACTION_AUTO_REVOKE_PERMISSIONS, Uri.fromParts("package", pkg, null)))
        },
    )
    if (Build.VERSION.SDK_INT >= 33) list.add(2, Perm("Notifications", "Drafts, alerts, codes", ctx.has(Manifest.permission.POST_NOTIFICATIONS)) { ask(Manifest.permission.POST_NOTIFICATIONS) })
    if (Build.VERSION.SDK_INT >= 31) list += Perm("Nearby devices", "Know which Bluetooth device connected (car, earbuds)", ctx.has(Manifest.permission.BLUETOOTH_CONNECT)) { ask(Manifest.permission.BLUETOOTH_CONNECT) }
    if (Build.VERSION.SDK_INT >= 34) list += Perm("Full-screen alerts", "Fallback to open Kairos on wake word", nm.canUseFullScreenIntent()) {
        open(ctx, Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$pkg")))
    }
    list += Perm("Exact alarms", "Reminders and timed rules on time", Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()) {
        if (Build.VERSION.SDK_INT >= 31) open(ctx, Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$pkg")))
    }
    return list
}

private fun open(ctx: Context, vararg intents: Intent) {
    for (i in intents) if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable private fun Section(t: String) { Spacer(Modifier.height(22.dp)); Text(t, style = K.caps); Spacer(Modifier.height(10.dp)) }
@Composable private fun Label(t: String) { Text(t, style = K.small.copy(fontWeight = FontWeight.Bold)); Spacer(Modifier.height(6.dp)) }
@Composable private fun KV(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(k, color = K.text, fontSize = 14.sp, modifier = Modifier.weight(1f)); Spacer(Modifier.width(10.dp))
        Text(v, style = K.small, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Field(v: String, on: (String) -> Unit, hint: String, vt: VisualTransformation = VisualTransformation.None) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0x14FFFFFF)).padding(horizontal = 14.dp, vertical = 12.dp)) {
        if (v.isEmpty()) Text(hint, color = K.faint, fontSize = 15.sp)
        BasicTextField(v, on, textStyle = TextStyle(color = K.text, fontSize = 15.sp), cursorBrush = SolidColor(K.violet), singleLine = true, visualTransformation = vt, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun Toggle(title: String, sub: String, value: Boolean, on: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { on(!value) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = K.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(sub, style = K.small.copy(fontSize = 12.sp))
        }
        Spacer(Modifier.width(10.dp))
        Switch(value, on, colors = SwitchDefaults.colors(checkedTrackColor = K.violet, checkedThumbColor = Color.White))
    }
}

