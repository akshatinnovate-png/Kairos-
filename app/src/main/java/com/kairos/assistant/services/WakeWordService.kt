package com.kairos.assistant.services

import android.Manifest
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.kairos.assistant.ai.Groq
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.has
import com.kairos.assistant.ui.MainActivity
import com.kairos.assistant.widgets.Widgets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.util.zip.ZipInputStream

/** Shared mic arbitration: the overlay pauses wake listening while it records. */
object WakeBus {
    val paused = MutableStateFlow(false)
    val running = MutableStateFlow(false)
}

/**
 * Offline "Hey Kairo" detector (Vosk, small English model, restricted grammar → very low CPU).
 * Battery: by default listens only while the screen is on; the mic is fully released when the screen is off.
 */
class WakeWordService : Service(), RecognitionListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var model: Model? = null
    private var speech: SpeechService? = null
    private var screenOn = true
    private var watchJob: Job? = null
    private var lastTrigger = 0L

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            screenOn = i.action == Intent.ACTION_SCREEN_ON
            reconcile()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val n = Notifier.builder(this, Notifier.CH_SERVICE, "Listening for “Hey Kairo”", "On-device only. Tap to manage.")
            .setOngoing(true).setSilent(true)
            .setContentIntent(PendingIntent.getActivity(this, 9, Intent(this, MainActivity::class.java).putExtra("tab", "settings"), PendingIntent.FLAG_IMMUTABLE))
            .build()
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: Exception) { stopSelf(); return }
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        ContextCompat.registerReceiver(this, screen, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }, ContextCompat.RECEIVER_NOT_EXPORTED)
        WakeBus.running.value = true
        scope.launch {
            val dir = modelDir(this@WakeWordService)
            if (!File(dir, "am").exists() && !File(dir, "conf").exists()) { stopSelf(); return@launch }
            model = runCatching { Model(dir.absolutePath) }.getOrNull()
            if (model == null) { stopSelf(); return@launch }
            withContext(Dispatchers.Main) { reconcile() }
        }
        watchJob = scope.launch { WakeBus.paused.collect { withContext(Dispatchers.Main) { reconcile() } } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    private fun shouldListen(): Boolean {
        val p = Prefs(this)
        return model != null && !WakeBus.paused.value && !p.paused && (screenOn || !p.wakeScreenOnOnly) && has(Manifest.permission.RECORD_AUDIO)
    }

    private fun reconcile() {
        if (shouldListen()) {
            if (speech == null) speech = runCatching {
                val rec = Recognizer(model, 16000f, GRAMMAR)
                SpeechService(rec, 16000f).also { it.startListening(this) }
            }.getOrNull()
        } else {
            speech?.let { runCatching { it.stop(); it.shutdown() } }
            speech = null
        }
    }

    private fun check(hyp: String?, final: Boolean) {
        val t = runCatching { JSONObject(hyp ?: "").let { it.optString("partial").ifBlank { it.optString("text") } } }.getOrDefault("")
        val hit = Regex("\\b(hey|hi|okay|ok) cairo\\b").containsMatchIn(t) || (final && t.trim() == "cairo")
        if (!hit) return
        val now = System.currentTimeMillis()
        if (now - lastTrigger < 3000) return
        lastTrigger = now
        WakeBus.paused.value = true // release mic for the assistant; overlay un-pauses on close
        reconcile()
        Widgets.launchAssistant(this, select = false, fromWake = true)
        // Safety: if the overlay never opened, resume after 25 s
        scope.launch { kotlinx.coroutines.delay(25_000); if (System.currentTimeMillis() - lastTrigger >= 25_000) WakeBus.paused.value = false }
    }

    override fun onPartialResult(hypothesis: String?) = check(hypothesis, false)
    override fun onResult(hypothesis: String?) = check(hypothesis, true)
    override fun onFinalResult(hypothesis: String?) = check(hypothesis, true)
    override fun onError(exception: Exception?) { speech = null; scope.launch { kotlinx.coroutines.delay(2000); withContext(Dispatchers.Main) { reconcile() } } }
    override fun onTimeout() { speech = null; reconcile() }

    override fun onDestroy() {
        WakeBus.running.value = false
        runCatching { unregisterReceiver(screen) }
        speech?.let { runCatching { it.stop(); it.shutdown() } }
        speech = null
        runCatching { model?.close() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 4242
        // "Kairo" sounds like "Cairo", which is in the model's vocabulary. [unk] absorbs everything else.
        private const val GRAMMAR = "[\"hey cairo\", \"hi cairo\", \"okay cairo\", \"cairo\", \"[unk]\"]"
        const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"

        fun modelDir(ctx: Context) = File(ctx.filesDir, "vosk-model")
        fun modelReady(ctx: Context) = File(modelDir(ctx), "am").exists() || File(modelDir(ctx), "conf").exists()

        fun start(ctx: Context): Boolean {
            if (!ctx.has(Manifest.permission.RECORD_AUDIO) || !modelReady(ctx)) return false
            return runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, WakeWordService::class.java)); true }.getOrDefault(false)
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, WakeWordService::class.java)) }

        fun offerResume(ctx: Context) {
            val pi = PendingIntent.getActivity(ctx, 31, Intent(ctx, MainActivity::class.java).putExtra("action", "resume_wake").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            Notifier.post(ctx, 31, Notifier.builder(ctx, Notifier.CH_DIGEST, "Turn “Hey Kairo” back on", "Android needs one tap after a restart to use the microphone.").setContentIntent(pi).build())
        }

        /** Download + unzip the ~40 MB model. Returns null on success, or an error message. */
        suspend fun downloadModel(ctx: Context, progress: (Float) -> Unit): String? = withContext(Dispatchers.IO) {
            val dst = modelDir(ctx)
            val tmp = File(ctx.cacheDir, "vosk.zip")
            try {
                Groq.http.newCall(Request.Builder().url(MODEL_URL).build()).execute().use { r ->
                    if (!r.isSuccessful) return@withContext "Download failed (${r.code})"
                    val body = r.body ?: return@withContext "Empty download"
                    val total = body.contentLength().coerceAtLeast(1)
                    var read = 0L
                    tmp.outputStream().use { out ->
                        body.byteStream().use { inp ->
                            val buf = ByteArray(64 * 1024)
                            while (true) { val n = inp.read(buf); if (n < 0) break; out.write(buf, 0, n); read += n; progress((read.toFloat() / total).coerceAtMost(0.98f)) }
                        }
                    }
                }
                dst.deleteRecursively(); dst.mkdirs()
                ZipInputStream(tmp.inputStream().buffered()).use { zin ->
                    while (true) {
                        val e = zin.nextEntry ?: break
                        val rel = e.name.substringAfter('/', "")
                        if (rel.isBlank()) continue
                        val f = File(dst, rel)
                        if (!f.canonicalPath.startsWith(dst.canonicalPath)) continue
                        if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { zin.copyTo(it) } }
                    }
                }
                tmp.delete(); progress(1f)
                if (modelReady(ctx)) null else "Model archive looked wrong"
            } catch (e: Exception) { tmp.delete(); "Download error: ${e.message}" }
        }
    }
}

