package com.kairos.assistant.assist

import android.Manifest
import android.app.assist.AssistStructure
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import com.kairos.assistant.ai.Groq
import com.kairos.assistant.ai.SpeechRecorder
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.has
import com.kairos.assistant.ui.OverlayActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Hand-off between the assist session and the overlay UI (same process). */
object AssistHolder {
    @Volatile var screenshot: Bitmap? = null
    @Volatile var screenText: String? = null
    @Volatile var select: Boolean = false
    @Volatile var fromWake: Boolean = false
    @Volatile var fresh: Boolean = false

    fun clear() { screenshot = null; screenText = null; select = false; fromWake = false; fresh = false }
}

/** Registered as the device's digital assistant (Settings → Apps → Default apps → Digital assistant). */
class KairosVoiceService : VoiceInteractionService() {
    override fun onReady() { super.onReady(); instance = this }
    override fun onShutdown() { instance = null; super.onShutdown() }

    companion object {
        @Volatile var instance: KairosVoiceService? = null

        fun isDefault(ctx: Context): Boolean = runCatching { ctx.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT) }.getOrDefault(false)

        /** Opens a real assist session (with screenshot + screen text when the user allowed it). */
        fun show(ctx: Context, select: Boolean, fromWake: Boolean = false): Boolean {
            val s = instance ?: return false
            return runCatching {
                s.showSession(Bundle().apply { putBoolean("select", select); putBoolean("wake", fromWake) },
                    VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
                true
            }.getOrDefault(false)
        }
    }
}

class KairosSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = KairosSession(this)
}

class KairosSession(ctx: Context) : VoiceInteractionSession(ctx) {
    private val handler = Handler(Looper.getMainLooper())
    private var shot: Bitmap? = null
    private val text = StringBuilder()
    private var gotAssist = false
    private var gotShot = false
    private var launched = false
    private var select = false
    private var fromWake = false
    private var wantsAssist = false
    private var wantsShot = false

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        launched = false; gotAssist = false; gotShot = false; shot = null; text.clear()
        select = args?.getBoolean("select") ?: false
        fromWake = args?.getBoolean("wake") ?: false
        wantsAssist = showFlags and SHOW_WITH_ASSIST != 0
        wantsShot = showFlags and SHOW_WITH_SCREENSHOT != 0
        // Wait briefly for screen context, then open the UI regardless.
        handler.postDelayed({ launchOverlay() }, if (wantsAssist || wantsShot) 1200 else 0)
    }

    override fun onHandleAssist(state: AssistState) {
        state.assistStructure?.let { extract(it) }
        if (state.index == state.count - 1) { gotAssist = true; maybeLaunch() }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        shot = screenshot?.let { runCatching { it.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() }
        gotShot = true; maybeLaunch()
    }

    private fun maybeLaunch() {
        if ((gotAssist || !wantsAssist) && (gotShot || !wantsShot)) handler.post { launchOverlay() }
    }

    private fun launchOverlay() {
        if (launched) return
        launched = true
        AssistHolder.screenshot = shot
        AssistHolder.screenText = text.toString().take(12_000).ifBlank { null }
        AssistHolder.select = select
        AssistHolder.fromWake = fromWake
        AssistHolder.fresh = true
        val i = Intent(context, OverlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching { startAssistantActivity(i) }.onFailure { runCatching { context.startActivity(i) } }
        handler.postDelayed({ runCatching { hide() } }, 350)
    }

    private fun extract(s: AssistStructure) {
        val seen = HashSet<String>()
        for (w in 0 until s.windowNodeCount) walk(s.getWindowNodeAt(w).rootViewNode, seen, 0)
    }

    private fun walk(n: AssistStructure.ViewNode?, seen: HashSet<String>, depth: Int) {
        if (n == null || depth > 60 || text.length > 14_000) return
        val t = n.text?.toString()?.trim()
        if (!t.isNullOrBlank() && t.length > 1 && seen.add(t)) text.append(t).append('\n')
        else n.contentDescription?.toString()?.trim()?.let { if (it.length > 3 && seen.add(it)) text.append(it).append('\n') }
        for (i in 0 until n.childCount) walk(n.getChildAt(i), seen, depth + 1)
    }
}

/**
 * Speech recognition for the whole phone (when Kairos is the assistant, Android routes voice typing here).
 * Uses Whisper on Groq: far more accurate than most on-device engines, multilingual incl. Hindi/Hinglish.
 */
class KairosRecognitionService : RecognitionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var recorder: SpeechRecorder? = null

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback) {
        if (!has(Manifest.permission.RECORD_AUDIO)) { runCatching { listener.error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) }; return }
        val prefs = Prefs(this)
        if (prefs.apiKey.isBlank()) { runCatching { listener.error(SpeechRecognizer.ERROR_SERVER) }; return }
        job?.cancel()
        val rec = SpeechRecorder().also { recorder = it }
        job = scope.launch {
            try {
                listener.readyForSpeech(Bundle())
                var began = false
                val wav = rec.record(onLevel = { lvl ->
                    if (!began && lvl > 0.12f) { began = true; runCatching { listener.beginningOfSpeech() } }
                    runCatching { listener.rmsChanged(lvl * 10f) }
                })
                runCatching { listener.endOfSpeech() }
                if (wav == null) { listener.error(SpeechRecognizer.ERROR_SPEECH_TIMEOUT); return@launch }
                val lang = recognizerIntent?.getStringExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE)?.take(2)
                val text = Groq(prefs.apiKey, prefs.model).transcribe(wav, lang)
                if (text.isBlank()) { listener.error(SpeechRecognizer.ERROR_NO_MATCH); return@launch }
                listener.results(Bundle().apply {
                    putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
                    putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(0.9f))
                })
            } catch (e: Exception) {
                runCatching { listener.error(if (e is java.io.IOException) SpeechRecognizer.ERROR_NETWORK else SpeechRecognizer.ERROR_CLIENT) }
            }
        }
    }

    override fun onStopListening(listener: Callback) { recorder?.stopRequested = true }
    override fun onCancel(listener: Callback) { job?.cancel(); recorder?.stopRequested = true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
