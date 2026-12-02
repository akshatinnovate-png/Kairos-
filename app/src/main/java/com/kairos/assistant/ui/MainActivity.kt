package com.kairos.assistant.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LocalShipping
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kairos.assistant.ai.Agent
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.Battery
import com.kairos.assistant.device.CalEvent
import com.kairos.assistant.device.Calendar
import com.kairos.assistant.device.Controls
import com.kairos.assistant.device.Status
import com.kairos.assistant.device.Weather
import com.kairos.assistant.device.Wx
import com.kairos.assistant.device.fmtClock
import com.kairos.assistant.intel.Moment
import com.kairos.assistant.intel.MomentEngine
import com.kairos.assistant.intel.Vision
import com.kairos.assistant.services.WakeWordService
import com.kairos.assistant.widgets.Widgets
import com.kairos.assistant.work.MomentWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : ComponentActivity() {
    private val startTab = mutableStateOf("home")

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handle(intent)
        setContent { KairosTheme { AppShell(startTab.value) { startTab.value = it } } }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }

    private fun handle(i: Intent?) {
        i?.getStringExtra("tab")?.let { startTab.value = if (it == "guardian") "you" else if (it == "settings") "you" else it }
        if (i?.getStringExtra("action") == "resume_wake") { WakeWordService.start(this); startTab.value = "you" }
    }

    override fun onResume() { super.onResume(); MomentWorker.kick(this); Widgets.refreshSoon(this) }
}

private data class Tab(val id: String, val label: String, val icon: ImageVector)
private val tabs = listOf(
    Tab("home", "Now", Icons.Rounded.Home), Tab("ask", "Ask", Icons.Rounded.AutoAwesome), Tab("feed", "Feed", Icons.Rounded.Inbox),
    Tab("rules", "Rules", Icons.Rounded.Bolt), Tab("you", "You", Icons.Rounded.Person),
)

@Composable
fun AppShell(tab: String, onTab: (String) -> Unit) {
    val ctx = LocalContext.current
    val agent = remember { Agent(ctx.applicationContext) }
    val chat = remember { ChatState() }
    Box(Modifier.fillMaxSize()) {
        Aurora()
        AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "tab", modifier = Modifier.fillMaxSize()) { t ->
            when (t) {
                "home" -> HomeScreen(onAsk = { onTab("ask") }, onTab = onTab)
                "ask" -> AskScreen(agent, chat)
                "feed" -> FeedScreen()
                "rules" -> RulesScreen(agent)
                else -> SettingsScreen()
            }
        }
        // Floating glass tab bar
        Row(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 10.dp)
                .clip(RoundedCornerShape(30.dp)).background(Color(0xCC111118))
                .background(Brush.verticalGradient(listOf(Color(0x22FFFFFF), Color(0x08FFFFFF))))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            tabs.forEach { tb ->
                val sel = tb.id == tab
                Column(
                    Modifier.clip(RoundedCornerShape(22.dp)).background(if (sel) Color(0x26FFFFFF) else Color.Transparent)
                        .clickable { onTab(tb.id) }.padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(tb.icon, tb.label, tint = if (sel) Color.White else K.faint, modifier = Modifier.size(22.dp))
                    Text(tb.label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = if (sel) Color.White else K.faint)
                }
            }
        }
    }
}

// ───────────────────────── Home ─────────────────────────
private data class HomeData(val moments: List<Moment>, val battery: Battery, val weather: Weather?, val next: CalEvent?, val otp: String?, val otpFrom: String,
                            val deliveries: Int, val delivTop: String, val spendToday: Double, val scams: Int, val rules: Int, val net: String, val dnd: Boolean)

@Composable
fun HomeScreen(onAsk: () -> Unit, onTab: (String) -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    LaunchedEffect(Unit) { while (true) { delay(30_000); tick++ } }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { Wx.get(ctx) } }; tick++ }
    val data by produceState<HomeData?>(null, tick) { value = withContext(Dispatchers.IO) { loadHome(ctx) } }
    val hasKey = remember(tick) { prefs.apiKey.isNotBlank() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp)) {
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault())).uppercase(), style = K.caps)
                Spacer(Modifier.height(4.dp))
                Text(MomentEngine.greeting() + (prefs.userName.takeIf { it.isNotBlank() }?.let { ",\n$it" } ?: ""), style = K.hero)
            }
            KairosOrb(64.dp, modifier = Modifier.clickable { ctx.startActivity(Intent(ctx, OverlayActivity::class.java).putExtra("voice", true)) })
        }
        Spacer(Modifier.height(14.dp))
        data?.let { d ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("${d.battery.percent}%", Icons.Rounded.Bolt, if (d.battery.charging) K.green else if (d.battery.percent <= 20) K.red else K.text)
                Pill(d.net.replaceFirstChar { it.uppercase() }, Icons.Rounded.Wifi)
                if (d.dnd) Pill("Focus", Icons.Rounded.DoNotDisturbOn, K.violet)
                if (prefs.paused) Pill("Paused", Icons.Rounded.PauseCircle, K.amber)
            }
        }
        Spacer(Modifier.height(18.dp))

        if (!hasKey) {
            Glass(tint = K.amber, onClick = { onTab("you") }) {
                Text("Finish setup", style = K.h2)
                Spacer(Modifier.height(4.dp))
                Text("Add your Groq API key and grant access so Kairos can act for you.", style = K.small)
                Spacer(Modifier.height(12.dp))
                GradientButton("Open setup", icon = Icons.Rounded.ChevronRight) { onTab("you") }
            }
            Spacer(Modifier.height(14.dp))
        }

        data?.moments?.firstOrNull()?.let { m -> NowHero(m) }
        Spacer(Modifier.height(14.dp))

        // Ask bar
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Color(0x14FFFFFF)).clickable(onClick = onAsk).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Rounded.AutoAwesome, null, tint = K.violet)
            Spacer(Modifier.width(10.dp))
            Text("Ask or tell Kairos anything…", color = K.dim, modifier = Modifier.weight(1f))
            Icon(Icons.Rounded.Mic, "Talk", tint = Color.White, modifier = Modifier.clip(CircleShape).background(K.violet).clickable {
                ctx.startActivity(Intent(ctx, OverlayActivity::class.java).putExtra("voice", true))
            }.padding(8.dp).size(20.dp))
        }
        Spacer(Modifier.height(18.dp))

        data?.let { d ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ClockTile(Modifier.weight(1f))
                BatteryTile(d.battery, Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                WeatherTile(d.weather, Modifier.weight(1f))
                NextTile(d.next, Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MiniTile("Codes", d.otp ?: "—", if (d.otp != null) "from ${d.otpFrom} · tap to copy" else "No recent code", Icons.Rounded.Key, K.green, Modifier.weight(1f)) {
                    d.otp?.let { copy(ctx, it) }
                }
                MiniTile("Deliveries", if (d.deliveries == 0) "None" else "${d.deliveries} active", d.delivTop.ifBlank { "Tracked from your notifications" }, Icons.Rounded.LocalShipping, Color(0xFFBF5AF2), Modifier.weight(1f)) { onTab("feed") }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MiniTile("Spent today", money(d.spendToday), "From bank alerts", Icons.Rounded.Payments, K.amber, Modifier.weight(1f)) { onTab("feed") }
                MiniTile("Shield", if (d.scams == 0) "Clear" else "${d.scams} flagged", "${d.rules} automation${if (d.rules == 1) "" else "s"} running", Icons.Rounded.Shield, K.cyan, Modifier.weight(1f)) { onTab("feed") }
            }
            if (d.moments.size > 1) {
                Spacer(Modifier.height(22.dp))
                Text("ALSO ON YOUR RADAR", style = K.caps)
                Spacer(Modifier.height(10.dp))
                d.moments.drop(1).take(5).forEach { m ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(RoundedCornerShape(18.dp)).background(Color(0x0FFFFFFF)).clickable { openMoment(ctx, m) }.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Dot(Color(m.accent), 10.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(m.title, color = K.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(m.subtitle, style = K.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Rounded.ChevronRight, null, tint = K.faint)
                    }
                }
            }
        }
        Spacer(Modifier.height(120.dp))
    }
}

private fun loadHome(ctx: Context): HomeData {
    val db = Db.get(ctx)
    val now = System.currentTimeMillis()
    val otp = db.items("otp", 1).firstOrNull { now - it.ts < 15 * 60_000 }
    val dels = db.items("delivery", 20, activeOnly = true).filter { it.data.optString("status") != "DELIVERED" }
    val startOfDay = LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    val spend = db.items("txn", 200).filter { it.ts >= startOfDay && it.data.optBoolean("debit") }.sumOf { it.data.optDouble("amount", 0.0) }
    return HomeData(
        MomentEngine.compute(ctx), Status.battery(ctx), Wx.cached(ctx), Calendar.upcoming(ctx, 36).firstOrNull { it.end > now },
        otp?.title, otp?.subtitle ?: "", dels.size, dels.firstOrNull()?.let { "${it.title}: ${it.subtitle}" } ?: "", spend,
        db.items("scam", 50, activeOnly = true).size, db.rules().count { it.enabled }, Status.network(ctx), Controls.isDnd(ctx)
    )
}

fun copy(ctx: Context, s: String) {
    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Kairos", s))
    Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
}

fun money(v: Double): String {
    val sym = runCatching { java.util.Currency.getInstance(Locale.getDefault()).symbol }.getOrDefault("₹").let { if (it == "INR") "₹" else it }
    return sym + "%,.0f".format(v)
}

fun openMoment(ctx: Context, m: Moment) {
    when {
        m.copy != null -> copy(ctx, m.copy)
        m.link != null -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        else -> ctx.startActivity(Intent(ctx, OverlayActivity::class.java).putExtra("prompt", "Tell me more about: ${m.title} — ${m.subtitle}"))
    }
}

@Composable
private fun NowHero(m: Moment) {
    val ctx = LocalContext.current
    val accent = Color(m.accent)
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(Brush.linearGradient(listOf(accent.copy(alpha = 0.55f), Color(0xFF1A1A28), Color(0xFF0E0E14)), start = Offset(900f, 0f), end = Offset(0f, 900f)))
        .clickable { openMoment(ctx, m) }.padding(22.dp)) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(accent); Spacer(Modifier.width(8.dp))
                Text("RIGHT NOW · ${m.kind.uppercase()}", style = K.caps.copy(color = Color.White.copy(alpha = 0.8f)))
            }
            Spacer(Modifier.height(14.dp))
            Text(m.title, style = K.h1)
            Spacer(Modifier.height(6.dp))
            Text(m.subtitle, style = K.body.copy(color = K.dim))
            val code = m.data.optString("barcode")
            if (m.kind == "flight" && code.isNotBlank()) {
                val bmp = remember(code) { Vision.encode(code, m.data.optInt("format"), 900, 300) }
                bmp?.let {
                    Spacer(Modifier.height(16.dp))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.White).padding(14.dp)) {
                        Image(it.asImageBitmap(), "Boarding pass barcode", Modifier.fillMaxWidth().aspectRatio(3f), contentScale = ContentScale.FillBounds)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Pill(when { m.copy != null -> "Copy"; m.link?.startsWith("http") == true -> "Join"; m.link != null -> "Navigate"; else -> "Ask Kairos" }, Icons.Rounded.ChevronRight, Color.White, Color(0x33FFFFFF)) { openMoment(ctx, m) }
        }
    }
}

// ───────────────────────── Tiles (macOS-style) ─────────────────────────
@Composable
private fun Tile(modifier: Modifier, bg: Brush, onClick: (() -> Unit)? = null, content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    var m = modifier.aspectRatio(1f).clip(RoundedCornerShape(30.dp)).background(bg)
    if (onClick != null) m = m.clickable(onClick = onClick)
    Box(m, content = content)
}

@Composable
private fun ClockTile(modifier: Modifier) {
    val ctx = LocalContext.current
    val now by produceState(LocalTime.now()) { while (true) { value = LocalTime.now(); delay(1000) } }
    Tile(modifier, Brush.verticalGradient(listOf(Color(0xFFF8F8FA), Color(0xFFE9E9EE))), onClick = {
        runCatching { ctx.startActivity(Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }) {
        Canvas(Modifier.fillMaxSize().padding(14.dp)) {
            val r = size.minDimension / 2; val c = center
            for (i in 0 until 60) {
                val a = Math.toRadians(i * 6.0 - 90).toFloat(); val major = i % 5 == 0
                val r1 = r * (if (major) 0.82f else 0.88f)
                drawLine(if (major) Color(0xFF1C1C1E) else Color(0xFFC7C7CC), Offset(c.x + cos(a) * r1, c.y + sin(a) * r1), Offset(c.x + cos(a) * r * 0.94f, c.y + sin(a) * r * 0.94f),
                    strokeWidth = if (major) r * 0.035f else r * 0.012f, cap = StrokeCap.Round)
            }
            val h = (now.hour % 12) * 30f + now.minute * 0.5f; val mi = now.minute * 6f + now.second * 0.1f; val s = now.second * 6f
            rotate(h) { drawLine(Color(0xFF1C1C1E), c, Offset(c.x, c.y - r * 0.5f), r * 0.075f, StrokeCap.Round) }
            rotate(mi) { drawLine(Color(0xFF1C1C1E), c, Offset(c.x, c.y - r * 0.74f), r * 0.05f, StrokeCap.Round) }
            rotate(s) { drawLine(Color(0xFFFF7A1A), Offset(c.x, c.y + r * 0.15f), Offset(c.x, c.y - r * 0.8f), r * 0.02f, StrokeCap.Round) }
            drawCircle(Color(0xFFFF7A1A), r * 0.05f, c); drawCircle(Color.White, r * 0.02f, c)
        }
    }
}

@Composable
private fun BatteryTile(b: Battery, modifier: Modifier) {
    val col = when { b.charging -> K.green; b.percent <= 15 -> K.red; b.percent <= 30 -> K.yellow; else -> K.green }
    Tile(modifier, Brush.verticalGradient(listOf(Color(0xFF1C1C22), Color(0xFF0C0C10)))) {
        Canvas(Modifier.fillMaxSize().padding(26.dp)) {
            val sw = size.minDimension * 0.12f
            drawArc(Color(0x22FFFFFF), -90f, 360f, false, style = Stroke(sw))
            drawArc(Brush.sweepGradient(listOf(col.copy(alpha = 0.6f), col, col.copy(alpha = 0.6f))), -90f, 360f * b.percent / 100f, false, style = Stroke(sw, cap = StrokeCap.Round))
        }
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            if (b.charging) Icon(Icons.Rounded.Bolt, null, tint = col, modifier = Modifier.size(22.dp))
            Text("${b.percent}%", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Black)
            Text(when { b.charging && b.chargeTimeMin > 0 -> "${b.chargeTimeMin}m to full"; b.charging -> "Charging"; else -> "${b.tempC.toInt()}°C" }, style = K.small)
        }
    }
}

@Composable
private fun WeatherTile(w: Weather?, modifier: Modifier) {
    val bg = when {
        w == null -> listOf(Color(0xFF2C2C3A), Color(0xFF121218))
        !w.isDay -> listOf(Color(0xFF1B1E4B), Color(0xFF07070F))
        w.code >= 51 -> listOf(Color(0xFF4A5A70), Color(0xFF1D2430))
        w.code >= 2 -> listOf(Color(0xFF5B7DA8), Color(0xFF2B4466))
        w.temp >= 33 -> listOf(Color(0xFFFF8A3D), Color(0xFFC2410C))
        else -> listOf(Color(0xFF2F8CFF), Color(0xFF0B4FB3))
    }
    Tile(modifier, Brush.verticalGradient(bg)) {
        if (w != null && w.isDay && w.code < 3) Canvas(Modifier.fillMaxSize()) {
            drawCircle(Brush.radialGradient(listOf(Color(0xCCFFE08A), Color.Transparent), Offset(size.width * 0.85f, size.height * 0.15f), size.width * 0.5f), size.width * 0.5f, Offset(size.width * 0.85f, size.height * 0.15f))
        }
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text(w?.place ?: "Weather", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(w?.let { "${it.temp}°" } ?: "—", color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Light, letterSpacing = (-2).sp)
            Spacer(Modifier.weight(1f))
            Text(w?.description ?: "Allow location", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Text(w?.let { "H:${it.hi}° L:${it.lo}°" + if (it.rainChance >= 30) " · ☂${it.rainChance}%" else "" } ?: "", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
        }
    }
}

@Composable
private fun NextTile(ev: CalEvent?, modifier: Modifier) {
    val today = LocalDate.now()
    Tile(modifier, Brush.verticalGradient(listOf(Color(0xFFF8F8FA), Color(0xFFEDEDF1)))) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text(today.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.getDefault()).uppercase(), color = Color(0xFFFF3B30), fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.sp)
            Text("${today.dayOfMonth}", color = Color(0xFF1C1C1E), fontSize = 40.sp, fontWeight = FontWeight.Light, letterSpacing = (-1).sp)
            Spacer(Modifier.weight(1f))
            if (ev == null) Text("No more events", color = Color(0xFF8E8E93), fontSize = 13.sp, fontWeight = FontWeight.Medium)
            else Row {
                Box(Modifier.width(4.dp).height(36.dp).clip(RoundedCornerShape(2.dp)).background(K.violet))
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(ev.title, color = Color(0xFF1C1C1E), fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (ev.allDay) "All day" else fmtClock(ev.begin) + "–" + fmtClock(ev.end), color = Color(0xFF8E8E93), fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun MiniTile(label: String, value: String, sub: String, icon: ImageVector, color: Color, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(26.dp)).background(Brush.verticalGradient(listOf(Color(0xFF1C1C24), Color(0xFF101016)))).clickable(onClick = onClick).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(label.uppercase(), style = K.caps)
        }
        Spacer(Modifier.height(10.dp))
        Text(value, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sub, style = K.small, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

