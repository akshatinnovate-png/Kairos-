package com.kairos.assistant.ui

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Gesture
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Summarize
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.kairos.assistant.ai.Agent
import com.kairos.assistant.ai.Groq
import com.kairos.assistant.ai.Origin
import com.kairos.assistant.ai.SpeechRecorder
import com.kairos.assistant.ai.Step
import com.kairos.assistant.ai.Speech
import com.kairos.assistant.assist.AssistHolder
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.has
import com.kairos.assistant.intel.Vision
import com.kairos.assistant.services.WakeBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OverlayState {
    var phase by mutableStateOf(Phase.IDLE)
    var level by mutableFloatStateOf(0f)
    var heard by mutableStateOf("")
    var reply by mutableStateOf("")
    var error by mutableStateOf(false)
    val steps = mutableStateListOf<Step>()
    var shot by mutableStateOf<Bitmap?>(null)
    var screenText: String? = null
    var selectMode by mutableStateOf(false)
    var selection by mutableStateOf<String?>(null)
    var selecting by mutableStateOf(false)
    var typing by mutableStateOf(false)
    var spoken = false
    enum class Phase { IDLE, LISTENING, TRANSCRIBING, THINKING, ANSWER }
}

class OverlayActivity : ComponentActivity() {
    private val st = OverlayState()
    private lateinit var agent: Agent
    private var recorder: SpeechRecorder? = null
    private var job: Job? = null
    private val mic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) listen() else { st.reply = "Microphone permission is needed to talk. You can still type."; st.typing = true } }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        agent = Agent(applicationContext)
        WakeBus.paused.value = true
        load(intent)
        setContent { KairosTheme { OverlayUI(st, ::listen, ::stopListening, { t, sel -> ask(t, sel) }, ::finish, ::cropAndRead) } }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); load(intent) }

    private fun load(i: Intent?) {
        Speech.stop()
        job?.cancel(); recorder?.stopRequested = true
        st.phase = OverlayState.Phase.IDLE; st.reply = ""; st.heard = ""; st.steps.clear(); st.error = false; st.selection = null; st.typing = false
        if (AssistHolder.fresh) {
            st.shot = AssistHolder.screenshot; st.screenText = AssistHolder.screenText; st.selectMode = AssistHolder.select && st.shot != null
            AssistHolder.fresh = false
        } else { st.shot = null; st.screenText = null; st.selectMode = false }
        val prompt = i?.getStringExtra("prompt")
        val sel = i?.getStringExtra("selection")
        when {
            sel != null -> { st.selection = sel; st.selectMode = false }
            prompt != null -> ask(prompt, null)
            st.selectMode -> Unit
            else -> listen()
        }
    }

    private fun listen() {
        if (!has(Manifest.permission.RECORD_AUDIO)) { mic.launch(Manifest.permission.RECORD_AUDIO); return }
        val prefs = Prefs(this)
        if (prefs.apiKey.isBlank()) { st.reply = "Add your Groq API key in Kairos → You to start."; st.error = true; st.phase = OverlayState.Phase.ANSWER; return }
        Speech.stop()
        job?.cancel()
        st.selectMode = false; st.typing = false; st.error = false
        st.phase = OverlayState.Phase.LISTENING; st.heard = ""; st.reply = ""; st.steps.clear()
        job = lifecycleScope.launch {
            try {
                val rec = SpeechRecorder().also { recorder = it }
                val wav = rec.record(onLevel = { st.level = it })
                st.level = 0f
                if (wav == null) { st.phase = OverlayState.Phase.IDLE; st.reply = "I didn't catch that. Tap the orb and speak."; return@launch }
                st.phase = OverlayState.Phase.TRANSCRIBING
                val text = Groq(prefs.apiKey, prefs.model).transcribe(wav)
                if (text.isBlank()) { st.phase = OverlayState.Phase.IDLE; st.reply = "I didn't catch that."; return@launch }
                st.spoken = true
                runAgent(text, st.selection)
            } catch (e: Exception) {
                st.phase = OverlayState.Phase.ANSWER; st.error = true; st.reply = e.message ?: "Voice failed."
            }
        }
    }

    private fun stopListening() { recorder?.stopRequested = true }

    private fun ask(text: String, selection: String?) {
        Speech.stop(); job?.cancel(); st.spoken = false
        job = lifecycleScope.launch { runAgent(text, selection) }
    }

    private suspend fun runAgent(text: String, selection: String?) {
        st.heard = text; st.reply = ""; st.steps.clear(); st.error = false; st.selectMode = false
        st.phase = OverlayState.Phase.THINKING
        try {
            val r = agent.ask(text, Origin.USER, st.screenText, selection) { s ->
                val i = st.steps.indexOfFirst { it.tool == s.tool && it.state == Step.State.RUNNING }
                if (i >= 0) st.steps[i] = s else st.steps += s
            }
            st.reply = r.text; st.phase = OverlayState.Phase.ANSWER
            if (st.spoken && Prefs(this).voiceReplies) Speech.say(this, r.text)
            if (r.launchedApp) { delay(1400); finish() }
        } catch (e: Exception) {
            st.reply = e.message ?: "Something went wrong."; st.error = true; st.phase = OverlayState.Phase.ANSWER
        }
    }

    /** Crop the lasso's bounds from the screenshot and read it on-device. */
    private fun cropAndRead(l: Float, t: Float, r: Float, b: Float, viewW: Int, viewH: Int) {
        val bmp = st.shot ?: return
        st.selecting = true
        lifecycleScope.launch {
            val text = withContext(Dispatchers.Default) {
                val sx = bmp.width / viewW.toFloat(); val sy = bmp.height / viewH.toFloat()
                val x0 = (l * sx).toInt().coerceIn(0, bmp.width - 1); val y0 = (t * sy).toInt().coerceIn(0, bmp.height - 1)
                val x1 = (r * sx).toInt().coerceIn(x0 + 1, bmp.width); val y1 = (b * sy).toInt().coerceIn(y0 + 1, bmp.height)
                val pad = 12
                val crop = Bitmap.createBitmap(bmp, maxOf(0, x0 - pad), maxOf(0, y0 - pad), minOf(bmp.width, x1 + pad) - maxOf(0, x0 - pad), minOf(bmp.height, y1 + pad) - maxOf(0, y0 - pad))
                Vision.ocr(crop).trim()
            }
            st.selecting = false
            st.selection = text.ifBlank { null }
            if (text.isBlank()) { st.reply = "No readable text in that area. Try circling some text."; st.phase = OverlayState.Phase.ANSWER }
        }
    }

    override fun onDestroy() {
        recorder?.stopRequested = true
        job?.cancel()
        WakeBus.paused.value = false
        AssistHolder.clear()
        super.onDestroy()
    }
}

@Composable
private fun OverlayUI(
    st: OverlayState, listen: () -> Unit, stop: () -> Unit, ask: (String, String?) -> Unit, close: () -> Unit,
    crop: (Float, Float, Float, Float, Int, Int) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    var viewSize by remember { mutableStateOf(IntSize(1, 1)) }
    val path = remember { mutableStateListOf<Offset>() }
    var done by remember { mutableStateOf(false) }
    var shown by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(st.reply) { shown = 0; while (shown < st.reply.length) { shown = minOf(st.reply.length, shown + 3); delay(14) } }
    LaunchedEffect(st.typing) { if (st.typing) runCatching { focus.requestFocus() } }
    val thinking = st.phase == OverlayState.Phase.THINKING || st.phase == OverlayState.Phase.TRANSCRIBING || st.selecting

    Box(Modifier.fillMaxSize().onSizeChanged { viewSize = it }) {
        // Frozen screen (from the assist screenshot) or the live app underneath
        st.shot?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
        Scrim(onTap = { if (!st.selectMode) close() }) {
            Box(Modifier.fillMaxSize().background(
                if (st.selectMode) Brush.verticalGradient(listOf(Color(0x59000000), Color(0x59000000)))
                else Brush.verticalGradient(0f to Color.Transparent, 0.35f to Color(0x33000000), 1f to Color(0xF2050508))))
        }
        EdgeGlow(st.level, thinking)

        // AI select: draw around anything
        if (st.selectMode) {
            Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { o -> path.clear(); done = false; path += o; st.selection = null },
                    onDrag = { c, _ -> path += c.position },
                    onDragEnd = {
                        done = true
                        if (path.size > 3) {
                            val l = path.minOf { it.x }; val r = path.maxOf { it.x }; val t = path.minOf { it.y }; val b = path.maxOf { it.y }
                            if (r - l > 20 && b - t > 12) crop(l, t, r, b, viewSize.width, viewSize.height)
                        }
                    })
            }) {
                if (path.size > 1) {
                    val p = Path().apply { moveTo(path[0].x, path[0].y); path.drop(1).forEach { lineTo(it.x, it.y) }; if (done) this.close() }
                    if (done) drawPath(p, Color.White.copy(alpha = 0.10f))
                    drawPath(p, Brush.linearGradient(K.spectrum), style = Stroke(26.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round), alpha = 0.25f)
                    drawPath(p, Brush.linearGradient(K.spectrum), style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
            if (path.isEmpty()) Text("Circle or scribble over anything", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 40.dp).clip(CircleShape).background(Color(0x99000000)).padding(horizontal = 18.dp, vertical = 10.dp))
        }

        // Bottom panel
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().imePadding().padding(14.dp)
            .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) { /* swallow taps */ },
            horizontalAlignment = Alignment.CenterHorizontally) {
            st.selection?.let { sel ->
                Glass(Modifier.fillMaxWidth(), corner = 26.dp, padding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                    Text("SELECTED", style = K.caps)
                    Text(sel, color = K.text, fontSize = 14.sp, maxLines = 3, modifier = Modifier.padding(top = 4.dp))
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Act("Explain", Icons.Rounded.Lightbulb) { ask("Explain this simply.", sel) }
                        Act("Summarize", Icons.Rounded.Summarize) { ask("Summarize this in 2 lines.", sel) }
                        Act("Translate", Icons.Rounded.Translate) { ask("Translate this to English (or to Hindi if it is already English).", sel) }
                        Act("Search", Icons.Rounded.Search) { ask("Search the web about this and tell me what matters.", sel) }
                        Act("Act on it", Icons.Rounded.Gesture) { ask("Do the obvious useful action for this (add event, save contact/address, navigate, call, etc.).", sel) }
                        Act("Copy", Icons.Rounded.ContentCopy) { ask("Copy this text to my clipboard exactly.", sel) }
                        Act("Save", Icons.Rounded.Save) { ask("Save this to my vault with a good title.", sel) }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            AnimatedVisibility(st.heard.isNotBlank() || st.reply.isNotBlank() || st.steps.isNotEmpty() || st.phase == OverlayState.Phase.LISTENING,
                enter = fadeIn() + slideInVertically { it / 3 }, exit = fadeOut()) {
                Glass(Modifier.fillMaxWidth().heightIn(max = 380.dp), corner = 30.dp) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (st.phase == OverlayState.Phase.LISTENING) Text("Listening…", style = K.h2.copy(color = K.dim))
                        if (st.phase == OverlayState.Phase.TRANSCRIBING) Text("…", style = K.h2.copy(color = K.dim))
                        if (st.heard.isNotBlank()) Text("“${st.heard}”", style = K.small.copy(fontSize = 15.sp), modifier = Modifier.padding(bottom = 10.dp))
                        if (st.steps.isNotEmpty()) { StepList(st.steps); Spacer(Modifier.height(10.dp)) }
                        if (st.phase == OverlayState.Phase.THINKING && st.steps.isEmpty()) Text("Thinking…", style = K.h2.copy(color = K.violet))
                        if (st.reply.isNotBlank()) Text(st.reply.take(shown), style = K.h2.copy(fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, color = if (st.error) K.red else K.text))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            if (st.typing) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(Color(0xE6141420)).padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).padding(vertical = 10.dp)) {
                        if (input.isEmpty()) Text("Ask Kairos", color = K.faint, fontSize = 16.sp)
                        BasicTextField(input, { input = it }, textStyle = TextStyle(color = K.text, fontSize = 16.sp), cursorBrush = SolidColor(K.violet),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { if (input.isNotBlank()) { ask(input, st.selection); input = "" } }),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus))
                    }
                    Icon(Icons.AutoMirrored.Rounded.Send, "Send", tint = Color.White, modifier = Modifier.size(44.dp).clip(CircleShape).background(Brush.linearGradient(listOf(K.violet, K.cyan)))
                        .clickable { if (input.isNotBlank()) { ask(input, st.selection); input = "" } }.padding(11.dp))
                }
                Spacer(Modifier.height(10.dp))
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
                Round(Icons.Rounded.Gesture, if (st.selectMode) K.violet else Color(0x33FFFFFF), enabled = st.shot != null) {
                    st.selectMode = !st.selectMode; path.clear(); done = false
                }
                Box(Modifier.size(96.dp).clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {
                    if (st.phase == OverlayState.Phase.LISTENING) stop() else listen()
                }, contentAlignment = Alignment.Center) {
                    KairosOrb(96.dp, st.level, thinking)
                }
                Round(Icons.Rounded.Keyboard, if (st.typing) K.violet else Color(0x33FFFFFF)) { st.typing = !st.typing }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    st.selectMode -> "Draw to select"
                    st.phase == OverlayState.Phase.LISTENING -> "Tap the orb when you're done"
                    st.shot == null && !st.selectMode -> "Tap the orb to talk"
                    else -> "Tap the orb to talk · ✍ to select"
                }, style = K.small)
                Spacer(Modifier.size(10.dp))
                Icon(Icons.Rounded.Close, "Close", tint = K.dim, modifier = Modifier.clip(CircleShape).clickable(onClick = close).padding(6.dp).size(18.dp))
            }
        }
    }
}

@Composable
private fun Round(icon: ImageVector, bg: Color, enabled: Boolean = true, onClick: () -> Unit) {
    Box(Modifier.size(52.dp).clip(CircleShape).background(bg).clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = if (enabled) Color.White else K.faint, modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun Act(label: String, icon: ImageVector, onClick: () -> Unit) = Pill(label, icon, Color.White, Color(0x26FFFFFF), onClick = onClick)

