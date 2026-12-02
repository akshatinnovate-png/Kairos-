package com.kairos.assistant.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.AddLocationAlt
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kairos.assistant.ai.Agent
import com.kairos.assistant.ai.Origin
import com.kairos.assistant.ai.Tools
import com.kairos.assistant.core.Db
import com.kairos.assistant.rules.RuleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val ruleIdeas = listOf(
    "When I connect to my car, open Google Maps and play my driving playlist",
    "Every weekday at 10pm turn on Do Not Disturb",
    "When battery drops below 20%, lower brightness to 30%",
    "When I arrive at work, set ringer to vibrate",
    "When I leave home, remind me to lock the door",
    "When headphones connect, set media volume to 40%",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RulesScreen(agent: Agent) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var reply by remember { mutableStateOf("") }
    val rules by produceState(emptyList<com.kairos.assistant.core.RuleRow>(), tick) { value = withContext(Dispatchers.IO) { Db.get(ctx).rules() } }
    val places by produceState(emptyList<com.kairos.assistant.core.Place>(), tick) { value = withContext(Dispatchers.IO) { Db.get(ctx).places().filterNot { it.name.startsWith("airport:") } } }

    fun create(text: String) {
        if (text.isBlank() || busy) return
        busy = true; reply = ""
        scope.launch {
            reply = try { agent.ask("Create this automation (use save_place first if it needs a place I haven't saved and I said it's my current location; otherwise ask): $text").text }
            catch (e: Exception) { e.message ?: "Failed" }
            busy = false; input = ""; tick++
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
        Spacer(Modifier.height(18.dp))
        Text("Automations", style = K.h1)
        Text("Describe it in plain words. Kairos builds the rule and runs it in the background — event-driven, near-zero battery.", style = K.small)
        Spacer(Modifier.height(16.dp))
        Glass(tint = K.violet) {
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0x14FFFFFF)).padding(14.dp)) {
                if (input.isEmpty()) Text("When … do …", color = K.faint, fontSize = 16.sp)
                BasicTextField(input, { input = it }, textStyle = TextStyle(color = K.text, fontSize = 16.sp), cursorBrush = SolidColor(K.violet), modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(12.dp))
            GradientButton(if (busy) "Building…" else "Create automation", Modifier.fillMaxWidth(), Icons.Rounded.AutoAwesome, enabled = !busy && input.isNotBlank()) { create(input) }
            if (reply.isNotBlank()) { Spacer(Modifier.height(10.dp)); Text(reply, style = K.body.copy(color = K.dim, fontSize = 14.sp)) }
        }
        Spacer(Modifier.height(14.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ruleIdeas.forEach { s -> Pill(s.take(42) + if (s.length > 42) "…" else "", onClick = { input = s }) }
        }

        Spacer(Modifier.height(24.dp))
        Text("ACTIVE (${rules.count { it.enabled }})", style = K.caps)
        Spacer(Modifier.height(10.dp))
        if (rules.isEmpty()) Text("No automations yet.", style = K.small)
        rules.forEach { r ->
            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(RoundedCornerShape(20.dp)).background(Color(0x12FFFFFF)).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(CircleShape).background(K.violet.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Bolt, null, tint = K.violet) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(r.json.optString("name"), color = K.text, fontWeight = FontWeight.Bold)
                    Text(RuleEngine.describe(r.json), style = K.small)
                    Text("Run now", style = K.small.copy(color = K.cyan, fontWeight = FontWeight.Bold), modifier = Modifier.padding(top = 4.dp).clickable {
                        scope.launch(Dispatchers.IO) { RuleEngine.execute(ctx.applicationContext, r.id, r.json) }
                    })
                }
                Switch(r.enabled, { on -> Db.get(ctx).setRuleEnabled(r.id, on); RuleEngine.syncAll(ctx); tick++ },
                    colors = SwitchDefaults.colors(checkedTrackColor = K.violet))
                Icon(Icons.Rounded.Delete, "Delete", tint = K.faint, modifier = Modifier.clip(CircleShape).clickable { Db.get(ctx).deleteRule(r.id); RuleEngine.syncAll(ctx); tick++ }.padding(8.dp))
            }
        }

        Spacer(Modifier.height(24.dp))
        Text("PLACES", style = K.caps)
        Spacer(Modifier.height(10.dp))
        places.forEach { p ->
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Place, null, tint = K.cyan, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                Text(p.name.replaceFirstChar { it.uppercase() }, color = K.text, fontWeight = FontWeight.SemiBold)
                Text("  %.4f, %.4f · %dm".format(p.lat, p.lng, p.radius.toInt()), style = K.small)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("home", "work", "gym").forEach { n ->
                Pill("I'm at $n", Icons.Rounded.AddLocationAlt, onClick = {
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { Tools.run(ctx.applicationContext, "save_place", JSONObject().put("name", n), Origin.USER) }
                        reply = r.output; tick++
                    }
                })
            }
        }
        Spacer(Modifier.height(140.dp))
    }
}
