package com.kairos.assistant.core

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM using a hardware-backed Android Keystore key. Never leaves the device. */
object Crypto {
    private const val ALIAS = "kairos_master"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun decrypt(enc: String): String = try {
        val raw = Base64.decode(enc, Base64.NO_WRAP)
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    } catch (_: Exception) { "" }
}

/** All user settings. */
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("kairos", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key_enc", null)?.let { Crypto.decrypt(it) } ?: ""
        set(v) = sp.edit().putString("api_key_enc", if (v.isBlank()) null else Crypto.encrypt(v.trim())).apply()

    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) = sp.edit().putString("model", v.ifBlank { DEFAULT_MODEL }).apply()

    var paused by bool("paused", false)
    var wakeEnabled by bool("wake_enabled", false)
    var wakeScreenOnOnly by bool("wake_screen_on_only", true)
    var voiceReplies by bool("voice_replies", true)
    var autoHideNoise by bool("auto_hide_noise", false)
    var scamShield by bool("scam_shield", true)
    var otpAlerts by bool("otp_alerts", true)
    var morningBrief by bool("morning_brief", true)
    var interruptionBudget by int("budget", 3)
    var countryCode by str("country_code", defaultCountryCode())
    var userName by str("user_name", "")
    var onboarded by bool("onboarded", false)
    var lastIndexTs by long("last_index_ts", 0L)
    var lastBriefDay by str("last_brief_day", "")
    var weatherCache by str("weather_cache", "")
    var weatherTs by long("weather_ts", 0L)
    var lastLat by str("last_lat", "")
    var lastLng by str("last_lng", "")

    // Per-day proactive interruption counter
    fun tryConsumeInterruption(): Boolean {
        val day = java.time.LocalDate.now().toString()
        val d = sp.getString("budget_day", "")
        var used = if (d == day) sp.getInt("budget_used", 0) else 0
        if (used >= interruptionBudget) return false
        used++
        sp.edit().putString("budget_day", day).putInt("budget_used", used).apply()
        return true
    }

    private fun bool(k: String, def: Boolean) = object : kotlin.properties.ReadWriteProperty<Any, Boolean> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getBoolean(k, def)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Boolean) { sp.edit().putBoolean(k, value).apply() }
    }
    private fun int(k: String, def: Int) = object : kotlin.properties.ReadWriteProperty<Any, Int> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getInt(k, def)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Int) { sp.edit().putInt(k, value).apply() }
    }
    private fun long(k: String, def: Long) = object : kotlin.properties.ReadWriteProperty<Any, Long> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getLong(k, def)
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: Long) { sp.edit().putLong(k, value).apply() }
    }
    private fun str(k: String, def: String) = object : kotlin.properties.ReadWriteProperty<Any, String> {
        override fun getValue(thisRef: Any, property: kotlin.reflect.KProperty<*>) = sp.getString(k, def) ?: def
        override fun setValue(thisRef: Any, property: kotlin.reflect.KProperty<*>, value: String) { sp.edit().putString(k, value).apply() }
    }

    companion object {
        const val DEFAULT_MODEL = "openai/gpt-oss-120b"
        fun defaultCountryCode(): String = when (Locale.getDefault().country.uppercase()) {
            "IN" -> "91"; "US", "CA" -> "1"; "GB" -> "44"; "AE" -> "971"; "AU" -> "61"; "DE" -> "49"
            "FR" -> "33"; "SG" -> "65"; "SA" -> "966"; "PK" -> "92"; "BD" -> "880"; "NP" -> "977"
            "LK" -> "94"; "ID" -> "62"; "BR" -> "55"; "JP" -> "81"; "IT" -> "39"; "ES" -> "34"
            "NL" -> "31"; "NZ" -> "64"; "ZA" -> "27"; "NG" -> "234"; "KE" -> "254"; "MY" -> "60"
            else -> "91"
        }
    }
}
