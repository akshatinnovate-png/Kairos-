package com.kairos.assistant.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kairos.assistant.ai.Agent
import com.kairos.assistant.ai.Groq
import com.kairos.assistant.ai.SpeechRecorder
import com.kairos.assistant.ai.Step
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.has
import kotlinx.coroutines.launch

data class ChatMsg(val fromUser: Boolean, val text: String, val steps: List<Step> = emptyList(), val error: Boolean = false)

class ChatState {
    val msgs = mutableStateListOf<ChatMsg>()
    val live = mutableStateListOf<Step>()
    var busy by mutableStateOf(false)
    var listening by mutableStateOf(false)
    var level by mutableFloatStateOf(0f)
    var recorder: SpeechRecorder? = null
}

val suggestions = listOf(
    "What's on my calendar today?", "Message Mom that I'll be late", "Turn on Do Not Disturb for 1 hour",
    "When I connect to my car, open Maps and play music", "Find the Wi-Fi password someone sent me",
    "How healthy is my phone?", "What's the weather tomorrow?", "Remind me to call the bank at 5pm",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AskScreen(agent: Agent, st: ChatState) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    val prefs = remember { Prefs(ctx) }

    fun send(text: String) {
        val t = text.trim(); if (t.isEmpty() || st.busy) return
        st.msgs += ChatMsg(true, t); input = ""; st.busy = true; st.live.clear()
        scope.launch {
            try {
                val r = agent.ask(t, onStep = { s -> scope.launch { val i = st.live.indexOfFirst { it.tool == s.tool && it.state == Step.State.RUNNING }; if (i >= 0) st.live[i] = s else st.live += s } })
                st.msgs += ChatMsg(false, r.text, r.steps)
            } catch (e: Exception) {
                st.msgs += ChatMsg(false, e.message ?: "Something went wrong.", error = true)
            } finally { st.busy = false; st.live.clear() }
        }
    }

    fun listen() {
        if (st.listening) { st.recorder?.stopRequested = true; return }
        st.listening = true
        scope.launch {
            try {
                val rec = SpeechRecorder().also { st.recorder = it }
                val wav = rec.record(onLevel = { st.level = it })
                if (wav != null) { st.busy = true; val text = Groq(prefs.apiKey, prefs.model).transcribe(wav); st.busy = false; send(text) }
            } catch (e: Exception) { st.busy = false; st.msgs += ChatMsg(false, e.message ?: "Voice failed.", error = true) }
            finally { st.listening = false; st.level = 0f }
        }
    }

    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) listen() }

    LaunchedEffect(st.msgs.size, st.live.size) { if (st.msgs.isNotEmpty()) list.animateScrollToItem(maxOf(0, st.msgs.size + (if (st.busy) 1 else 0) - 1)) }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            KairosOrb(44.dp, st.level, st.busy)
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Kairos", style = K.h2)
                Text(when { st.listening -> "Listening…"; st.busy -> "Working…"; else -> prefs.model.substringAfter('/') + " · Groq" }, style = K.small)
            }
            if (st.msgs.isNotEmpty()) Icon(Icons.Rounded.Refresh, "New chat", tint = K.dim, modifier = Modifier.clip(CircleShape).clickable { st.msgs.clear(); agent.reset() }.padding(8.dp))
        }

        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (st.msgs.isEmpty()) item {
                Column(Modifier.padding(top = 30.dp)) {
                    Text("What should I do?", style = K.hero)
                    Spacer(Modifier.height(8.dp))
                    Text("I can call, draft messages, run your phone, remember things, search everything you've received, and automate your routines.", style = K.body.copy(color = K.dim))
                    Spacer(Modifier.height(22.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        suggestions.forEach { s -> Pill(s, onClick = { send(s) }) }
                    }
                }
            }
            items(st.msgs) { m -> Bubble(m) }
            if (st.busy) item { LiveSteps(st.live) }
            item { Spacer(Modifier.height(90.dp)) }
        }

        // Composer
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 14.dp, end = 14.dp, bottom = 84.dp)
                .clip(RoundedCornerShape(28.dp)).background(Color(0xE6141420)).background(Brush.verticalGradient(listOf(Color(0x1FFFFFFF), Color(0x08FFFFFF))))
                .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
                if (input.isEmpty()) Text(if (st.listening) "Listening…" else "Message Kairos", color = K.faint, fontSize = 16.sp)
                BasicTextField(input, { input = it }, textStyle = TextStyle(color = K.text, fontSize = 16.sp), cursorBrush = SolidColor(K.violet), maxLines = 5,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send(input) }), modifier = Modifier.fillMaxWidth())
            }
            val canSend = input.isNotBlank()
            Box(
                Modifier.size(44.dp).clip(CircleShape)
                    .background(if (st.listening) Brush.linearGradient(listOf(K.red, K.pink)) else Brush.linearGradient(listOf(K.violet, K.cyan)))
                    .clickable {
                        when {
                            canSend -> send(input)
                            ctx.has(Manifest.permission.RECORD_AUDIO) -> listen()
                            else -> micPerm.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(when { canSend -> Icons.AutoMirrored.Rounded.Send; st.listening -> Icons.Rounded.Stop; else -> Icons.Rounded.Mic }, null, tint = Color.White, modifier = Modifier.size(22.dp))
            }
        }
    }
}

@Composable
fun Bubble(m: ChatMsg) {
    if (m.fromUser) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Text(m.text, color = Color.White, fontSize = 16.sp, modifier = Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp))
                .background(Brush.linearGradient(listOf(Color(0xFF5B45E0), Color(0xFF3A5BFF)))).padding(horizontal = 16.dp, vertical = 11.dp))
        }
    } else {
        Column {
            if (m.steps.isNotEmpty()) { StepList(m.steps); Spacer(Modifier.height(8.dp)) }
            Text(m.text, style = K.body.copy(fontSize = 17.sp, lineHeight = 24.sp, color = if (m.error) K.red else K.text))
        }
    }
}

@Composable
fun LiveSteps(steps: List<Step>) {
    val t = rememberInfiniteTransition(label = "dots")
    val a by t.animateFloat(0.3f, 1f, infiniteRepeatable(tween(700, easing = LinearEasing), androidx.compose.animation.core.RepeatMode.Reverse), label = "a")
    Column {
        if (steps.isNotEmpty()) StepList(steps)
        Text("Thinking…", style = K.small.copy(color = K.violet), modifier = Modifier.padding(top = 6.dp).alpha(a))
    }
}

@Composable
fun StepList(steps: List<Step>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEach { s ->
            AnimatedVisibility(true, enter = fadeIn() + slideInVertically { it / 2 }) {
                Row(Modifier.clip(RoundedCornerShape(14.dp)).background(Color(0x14FFFFFF)).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    when (s.state) {
                        Step.State.RUNNING -> CircularProgressIndicator(Modifier.size(14.dp), color = K.cyan, strokeWidth = 2.dp)
                        Step.State.DONE -> Icon(Icons.Rounded.CheckCircle, null, tint = K.green, modifier = Modifier.size(16.dp))
                        Step.State.FAILED -> Icon(Icons.Rounded.Error, null, tint = K.amber, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.size(8.dp))
                    Text(s.label, color = K.text, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
        }
    }
}
