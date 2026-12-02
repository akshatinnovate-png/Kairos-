package com.kairos.assistant.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Flight
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LocalShipping
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.Receipt
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Item
import com.kairos.assistant.core.NotifRow
import com.kairos.assistant.device.fmtTime
import com.kairos.assistant.intel.Vision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId

private data class Seg(val id: String, val label: String, val icon: ImageVector, val color: Color)
private val segs = listOf(
    Seg("needs_you", "Needs you", Icons.Rounded.PriorityHigh, Color(0xFF64D2FF)),
    Seg("otp", "Codes", Icons.Rounded.Key, Color(0xFF30D158)),
    Seg("flight", "Travel", Icons.Rounded.Flight, Color(0xFF00C2FF)),
    Seg("delivery", "Deliveries", Icons.Rounded.LocalShipping, Color(0xFFBF5AF2)),
    Seg("txn", "Money", Icons.Rounded.Payments, Color(0xFFFF9F0A)),
    Seg("bill", "Bills", Icons.Rounded.Receipt, Color(0xFFFFD60A)),
    Seg("request", "Asked of you", Icons.Rounded.RecordVoiceOver, Color(0xFF5E5CE6)),
    Seg("scam", "Shield", Icons.Rounded.Shield, Color(0xFFFF453A)),
    Seg("noise", "Noise", Icons.AutoMirrored.Rounded.VolumeOff, Color(0xFF8E8E93)),
)

private sealed interface Row2 { data class N(val n: NotifRow) : Row2; data class I(val i: Item) : Row2 }

@Composable
fun FeedScreen() {
    val ctx = LocalContext.current
    var seg by remember { mutableStateOf(segs.first()) }
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    val rows by produceState(emptyList<Row2>(), seg, tick) {
        value = withContext(Dispatchers.IO) {
            val db = Db.get(ctx)
            when (seg.id) {
                "needs_you", "noise" -> db.notifs(seg.id, limit = 150, sinceTs = System.currentTimeMillis() - 3L * 86_400_000).map { Row2.N(it) }
                else -> db.items(seg.id, 150).map { Row2.I(it) }
            }
        }
    }
    val monthSpend by produceState(0.0 to 0.0, tick) {
        value = withContext(Dispatchers.IO) {
            val start = LocalDate.now().withDayOfMonth(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val t = Db.get(ctx).items("txn", 1000).filter { it.ts >= start }
            t.filter { it.data.optBoolean("debit") }.sumOf { it.data.optDouble("amount", 0.0) } to t.filter { !it.data.optBoolean("debit") }.sumOf { it.data.optDouble("amount", 0.0) }
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Text("Feed", style = K.h1, modifier = Modifier.padding(start = 18.dp, top = 18.dp))
        Text("Everything your phone told you, sorted by Kairos.", style = K.small, modifier = Modifier.padding(start = 18.dp, top = 2.dp))
        Spacer(Modifier.height(14.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            segs.forEach { s ->
                val sel = s == seg
                Pill(s.label, s.icon, if (sel) Color.White else s.color, if (sel) s.color.copy(alpha = 0.55f) else Color(0x14FFFFFF)) { seg = s }
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 130.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (seg.id == "txn") item {
                Glass(tint = K.amber) {
                    Text("THIS MONTH", style = K.caps)
                    Spacer(Modifier.height(6.dp))
                    Row {
                        Column(Modifier.weight(1f)) { Text(money(monthSpend.first), style = K.h1); Text("spent", style = K.small) }
                        Column(Modifier.weight(1f)) { Text(money(monthSpend.second), style = K.h1.copy(color = K.green)); Text("received", style = K.small) }
                    }
                }
            }
            if (rows.isEmpty()) item { Empty(seg) }
            items(rows) { r ->
                when (r) {
                    is Row2.N -> NotifCard(ctx, r.n, seg.color)
                    is Row2.I -> ItemCard(ctx, r.i, seg) { tick++ }
                }
            }
        }
    }
}

@Composable
private fun Empty(seg: Seg) {
    Column(Modifier.fillMaxWidth().padding(top = 60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(seg.icon, null, tint = seg.color.copy(alpha = 0.6f), modifier = Modifier.size(42.dp))
        Spacer(Modifier.height(10.dp))
        Text("Nothing here yet", style = K.h2)
        Text(when (seg.id) {
            "flight" -> "Share a boarding pass (PDF/screenshot) to Kairos, or it appears automatically from airline messages."
            "needs_you", "noise" -> "Needs notification access (You → Permissions)."
            else -> "Kairos fills this from your notifications as they arrive."
        }, style = K.small, modifier = Modifier.padding(horizontal = 30.dp, vertical = 6.dp))
    }
}

@Composable
private fun NotifCard(ctx: Context, n: NotifRow, color: Color) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Color(0x12FFFFFF)).clickable {
        ctx.packageManager.getLaunchIntentForPackage(n.pkg)?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }.padding(14.dp)) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(color.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
            Text(n.app.take(1).uppercase(), color = color, fontWeight = FontWeight.Black)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row {
                Text(n.app, style = K.caps, modifier = Modifier.weight(1f))
                Text(fmtTime(n.ts), style = K.small.copy(fontSize = 11.sp))
            }
            Text(n.title, color = K.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(n.text, style = K.small, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (n.hidden) Text("Held back by Kairos", style = K.small.copy(color = K.amber, fontSize = 11.sp))
        }
    }
}

@Composable
private fun ItemCard(ctx: Context, it: Item, seg: Seg, onChange: () -> Unit) {
    val expired = it.expires in 1 until System.currentTimeMillis()
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Color(0x12FFFFFF)).clickable {
        if (it.kind == "otp") copy(ctx, it.title)
        else ctx.packageManager.getLaunchIntentForPackage(it.pkg)?.let { i -> ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }.padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(seg.icon, null, tint = seg.color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(fmtTime(it.ts), style = K.small.copy(fontSize = 11.sp), modifier = Modifier.weight(1f))
            if (expired || it.done) Text(if (it.done) "Done" else "Past", style = K.small.copy(fontSize = 11.sp))
            else if (it.kind in setOf("bill", "request", "delivery", "scam")) Icon(Icons.Rounded.Check, "Mark done", tint = K.dim, modifier = Modifier.clip(CircleShape).clickable {
                Db.get(ctx).markItemDone(it.id); onChange()
            }.padding(4.dp).size(18.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text(it.title, color = if (it.kind == "txn" && !it.data.optBoolean("debit")) K.green else K.text, fontSize = if (it.kind in setOf("otp", "txn")) 26.sp else 17.sp, fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(it.subtitle, style = K.small, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (it.kind == "flight") {
            val code = it.data.optString("barcode")
            if (code.isNotBlank()) {
                val bmp = remember(code) { Vision.encode(code, it.data.optInt("format"), 900, 300) }
                bmp?.let { b ->
                    Spacer(Modifier.height(12.dp))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White).padding(12.dp)) {
                        Image(b.asImageBitmap(), "Barcode", Modifier.fillMaxWidth().aspectRatio(3f), contentScale = ContentScale.FillBounds)
                    }
                }
            }
            it.data.optString("last").takeIf { s -> s.isNotBlank() }?.let { s -> Text(s, style = K.small.copy(fontSize = 12.sp), maxLines = 3, modifier = Modifier.padding(top = 6.dp)) }
        }
        if (it.kind == "scam") it.data.optString("text").takeIf { s -> s.isNotBlank() }?.let { s -> Text("“$s”", style = K.small.copy(color = K.faint), maxLines = 4, modifier = Modifier.padding(top = 6.dp)) }
    }
}

