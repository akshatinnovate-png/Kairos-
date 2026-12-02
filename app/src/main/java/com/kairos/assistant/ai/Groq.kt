package com.kairos.assistant.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class GroqException(message: String, val code: Int = 0) : IOException(message)

/** Minimal client for Groq's OpenAI-compatible API. */
class Groq(private val apiKey: String, private val model: String) {

    fun chatRaw(body: JSONObject): JSONObject {
        if (apiKey.isBlank()) throw GroqException("No Groq API key. Add it in Kairos → Settings.", 401)
        val req = Request.Builder()
            .url("$BASE/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
        http.newCall(req).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val msg = runCatching { JSONObject(txt).getJSONObject("error").optString("message") }.getOrNull() ?: txt.take(300)
                throw GroqException(friendly(r.code, msg), r.code)
            }
            return JSONObject(txt)
        }
    }

    /** One chat turn; returns the assistant message object. Retries once on transient / tool-format failures. */
    suspend fun chat(messages: JSONArray, tools: JSONArray?, temperature: Double = 0.3, maxTokens: Int = 2048): JSONObject = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", temperature)
            .put("max_completion_tokens", maxTokens)
        if (model.contains("gpt-oss")) body.put("reasoning_effort", "low")
        if (tools != null && tools.length() > 0) body.put("tools", tools).put("tool_choice", "auto")
        var last: Exception? = null
        repeat(2) { attempt ->
            try {
                return@withContext chatRaw(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            } catch (e: GroqException) {
                last = e
                if (e.code == 401 || e.code == 403 || e.code == 404) throw e
                if (e.code == 429) Thread.sleep(1500L * (attempt + 1))
            } catch (e: IOException) { last = e }
        }
        throw last ?: GroqException("Unknown error")
    }

    /** Groq built-in web search (gpt-oss models). */
    suspend fun webSearch(query: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content",
                "Search the web and answer precisely and briefly (max 120 words). Include 1-3 source domains at the end. Question: $query")))
            .put("tools", JSONArray().put(JSONObject().put("type", "browser_search")))
            .put("temperature", 0.2)
            .put("max_completion_tokens", 1500)
        chatRaw(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
    }

    /** Speech-to-text with Whisper on Groq. */
    suspend fun transcribe(wav: ByteArray, language: String? = null): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw GroqException("No Groq API key. Add it in Kairos → Settings.", 401)
        val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", "whisper-large-v3-turbo")
            .addFormDataPart("response_format", "json")
            .addFormDataPart("temperature", "0")
        if (!language.isNullOrBlank()) mb.addFormDataPart("language", language)
        val req = Request.Builder().url("$BASE/audio/transcriptions").header("Authorization", "Bearer $apiKey").post(mb.build()).build()
        http.newCall(req).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw GroqException(friendly(r.code, txt.take(200)), r.code)
            JSONObject(txt).optString("text").trim()
        }
    }

    private fun friendly(code: Int, msg: String) = when (code) {
        401 -> "Groq rejected the API key. Check it in Settings."
        403 -> "Groq refused the request (403): $msg"
        404 -> "Model not found on Groq: $model"
        413 -> "Request too large for Groq."
        429 -> "Groq rate limit reached. Try again in a moment."
        in 500..599 -> "Groq is having trouble ($code). Try again."
        else -> "Groq error $code: $msg"
    }

    companion object {
        private const val BASE = "https://api.groq.com/openai/v1"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
