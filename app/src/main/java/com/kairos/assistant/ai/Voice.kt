package com.kairos.assistant.ai

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt

/**
 * Records 16 kHz mono speech with simple energy-based voice activity detection.
 * Stops after ~1.1 s of silence following speech, or at maxMs.
 */
class SpeechRecorder {
    @Volatile var stopRequested = false

    @SuppressLint("MissingPermission")
    suspend fun record(onLevel: (Float) -> Unit, maxMs: Long = 20_000, noSpeechTimeoutMs: Long = 7_000): ByteArray? = withContext(Dispatchers.IO) {
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return@withContext null
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4)
        } catch (_: Exception) { return@withContext null }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return@withContext null }

        val pcm = ByteArrayOutputStream()
        val buf = ShortArray(rate / 20) // 50 ms frames
        val bb = ByteBuffer.allocate(buf.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        var noiseFloor = 0.0; var calibFrames = 0
        var speechStarted = false; var silenceMs = 0L; var elapsed = 0L
        try {
            rec.startRecording()
            while (currentCoroutineContext().isActive && !stopRequested) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                bb.clear(); for (i in 0 until n) bb.putShort(buf[i]); pcm.write(bb.array(), 0, n * 2)
                var sum = 0.0; for (i in 0 until n) sum += buf[i] * buf[i].toDouble()
                val rms = sqrt(sum / n)
                elapsed += 50
                if (calibFrames < 6) { noiseFloor += rms / 6; calibFrames++ }
                val threshold = maxOf(noiseFloor * 2.8, 450.0)
                onLevel((rms / 4000.0).coerceIn(0.0, 1.0).toFloat())
                if (rms > threshold) { speechStarted = true; silenceMs = 0 } else if (speechStarted) silenceMs += 50
                if (speechStarted && silenceMs >= 1100) break
                if (!speechStarted && elapsed >= noSpeechTimeoutMs) return@withContext null
                if (elapsed >= maxMs) break
            }
        } finally {
            runCatching { rec.stop() }; rec.release(); onLevel(0f)
        }
        if (!speechStarted && !stopRequested) return@withContext null
        wav(pcm.toByteArray(), rate)
    }

    private fun wav(pcm: ByteArray, rate: Int): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(rate); h.putInt(rate * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(pcm.size)
        return h.array() + pcm
    }
}

/** Thin TextToSpeech wrapper. */
class Speaker(ctx: Context) : TextToSpeech.OnInitListener {
    private var ready = false
    private var pending: String? = null
    private val tts = TextToSpeech(ctx.applicationContext, this)

    override fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        if (ready) {
            tts.language = Locale.getDefault()
            tts.setSpeechRate(1.05f)
            pending?.let { speak(it) }; pending = null
        }
    }

    fun speak(text: String) {
        val clean = text.replace(Regex("[*_`#>|]"), "").replace(Regex("https?://\\S+"), "link").take(600)
        if (!ready) { pending = clean; return }
        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "kairos")
    }

    fun stop() { runCatching { tts.stop() } }
    fun shutdown() { runCatching { tts.stop(); tts.shutdown() } }
}

/** App-wide speaker so replies keep talking after the overlay closes. */
object Speech {
    private var sp: Speaker? = null
    fun say(ctx: Context, text: String) { (sp ?: Speaker(ctx.applicationContext).also { sp = it }).speak(text) }
    fun stop() { sp?.stop() }
}
