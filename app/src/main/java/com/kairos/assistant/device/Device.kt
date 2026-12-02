package com.kairos.assistant.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Geocoder
import android.location.Location
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.kairos.assistant.ai.Groq
import com.kairos.assistant.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume

fun Context.has(perm: String) = ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

// ───────────────────────── Contacts ─────────────────────────
data class Contact(val name: String, val number: String, val type: String)

object Contacts {
    fun search(ctx: Context, query: String, limit: Int = 6): List<Contact> {
        if (!ctx.has(Manifest.permission.READ_CONTACTS) || query.isBlank()) return emptyList()
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI.buildUpon().appendPath(query.trim()).build()
        val out = mutableListOf<Contact>()
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY), null, null, null)?.use { c ->
                while (c.moveToNext() && out.size < 30) {
                    val t = c.getInt(2)
                    val type = ContactsContract.CommonDataKinds.Phone.getTypeLabel(ctx.resources, t, "").toString()
                    out += Contact(c.getString(0) ?: "", c.getString(1) ?: "", type)
                }
            }
        }
        val q = query.trim().lowercase()
        return out.distinctBy { it.number.filter(Char::isDigit).takeLast(10) }
            .sortedWith(compareBy<Contact>({ if (it.name.lowercase() == q) 0 else if (it.name.lowercase().startsWith(q)) 1 else 2 }, { if (it.type.contains("Mobile", true)) 0 else 1 }))
            .take(limit)
    }

    fun nameForNumber(ctx: Context, number: String): String? {
        if (!ctx.has(Manifest.permission.READ_CONTACTS) || number.isBlank()) return null
        val uri = ContactsContract.PhoneLookup.CONTENT_FILTER_URI.buildUpon().appendPath(number).build()
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }

    fun isKnownName(ctx: Context, title: String): Boolean = title.isNotBlank() && search(ctx, title, 1).any { it.name.equals(title, true) }

    /** "Rahul" → best contact; "+91 98…" → itself. */
    fun resolve(ctx: Context, nameOrNumber: String): Contact? {
        val digits = nameOrNumber.filter { it.isDigit() || it == '+' }
        if (digits.count { it.isDigit() } >= 6 && nameOrNumber.count { it.isLetter() } == 0) return Contact(nameOrNumber, digits, "number")
        return search(ctx, nameOrNumber, 1).firstOrNull()
    }

    fun e164(ctx: Context, number: String): String {
        var d = number.filter { it.isDigit() || it == '+' }
        if (d.startsWith("+")) return d.drop(1)
        if (d.startsWith("00")) return d.drop(2)
        d = d.trimStart('0')
        val cc = Prefs(ctx).countryCode
        return if (d.length <= 10) cc + d else d
    }
}

// ───────────────────────── Calendar ─────────────────────────
data class CalEvent(val id: Long, val title: String, val begin: Long, val end: Long, val location: String, val description: String, val allDay: Boolean)

object Calendar {
    fun upcoming(ctx: Context, hoursAhead: Int = 24, fromMs: Long = System.currentTimeMillis()): List<CalEvent> {
        if (!ctx.has(Manifest.permission.READ_CALENDAR)) return emptyList()
        val out = mutableListOf<CalEvent>()
        runCatching {
            CalendarContract.Instances.query(ctx.contentResolver, arrayOf(
                CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.ALL_DAY), fromMs - 30 * 60_000, fromMs + hoursAhead * 3_600_000L)?.use { c ->
                while (c.moveToNext()) out += CalEvent(c.getLong(0), c.getString(1) ?: "(no title)", c.getLong(2), c.getLong(3), c.getString(4) ?: "", c.getString(5) ?: "", c.getInt(6) == 1)
            }
        }
        return out.filter { it.end > fromMs }.sortedBy { it.begin }
    }

    fun create(ctx: Context, title: String, begin: Long, end: Long, location: String?, description: String?): Long? {
        if (!ctx.has(Manifest.permission.WRITE_CALENDAR)) return null
        val calId = runCatching {
            ctx.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY),
                "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR} AND ${CalendarContract.Calendars.VISIBLE} = 1", null, null)?.use { c ->
                var first: Long? = null; var primary: Long? = null
                while (c.moveToNext()) { if (first == null) first = c.getLong(0); if (c.getInt(1) == 1 && primary == null) primary = c.getLong(0) }
                primary ?: first
            }
        }.getOrNull() ?: return null
        val cv = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId); put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, begin); put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
            location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            description?.let { put(CalendarContract.Events.DESCRIPTION, it) }
        }
        return runCatching { ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, cv)?.let { ContentUris.parseId(it) } }.getOrNull()
    }
}

// ───────────────────────── System controls ─────────────────────────
object Controls {
    fun dndAllowed(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted

    fun setDnd(ctx: Context, on: Boolean): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) return false
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        return true
    }

    fun isDnd(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL

    fun setRinger(ctx: Context, mode: String): Boolean {
        val am = ctx.getSystemService(AudioManager::class.java)
        val m = when (mode.lowercase()) { "silent" -> AudioManager.RINGER_MODE_SILENT; "vibrate" -> AudioManager.RINGER_MODE_VIBRATE; else -> AudioManager.RINGER_MODE_NORMAL }
        return try { am.ringerMode = m; true } catch (_: SecurityException) { false }
    }

    fun ringerName(ctx: Context) = when (ctx.getSystemService(AudioManager::class.java).ringerMode) {
        AudioManager.RINGER_MODE_SILENT -> "silent"; AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "normal"
    }

    fun setVolume(ctx: Context, stream: String, percent: Int): Boolean {
        val am = ctx.getSystemService(AudioManager::class.java)
        val s = when (stream.lowercase()) { "ring" -> AudioManager.STREAM_RING; "alarm" -> AudioManager.STREAM_ALARM; "notification" -> AudioManager.STREAM_NOTIFICATION; "call" -> AudioManager.STREAM_VOICE_CALL; else -> AudioManager.STREAM_MUSIC }
        val max = am.getStreamMaxVolume(s)
        return try { am.setStreamVolume(s, (max * percent.coerceIn(0, 100) / 100.0).toInt(), AudioManager.FLAG_SHOW_UI); true } catch (_: SecurityException) { false }
    }

    fun setBrightness(ctx: Context, percent: Int?, auto: Boolean): Boolean {
        if (!Settings.System.canWrite(ctx)) return false
        val cr = ctx.contentResolver
        return runCatching {
            if (auto) Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
            else {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (255 * (percent ?: 50).coerceIn(1, 100) / 100.0).toInt())
            }
            true
        }.getOrDefault(false)
    }

    @Volatile var torchOn = false
    fun torch(ctx: Context, on: Boolean): Boolean {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = runCatching { cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } }.getOrNull() ?: return false
        return runCatching { cm.setTorchMode(id, on); torchOn = on; true }.getOrDefault(false)
    }

    fun media(ctx: Context, action: String): Boolean {
        val code = when (action.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY; "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE; "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS; "stop" -> KeyEvent.KEYCODE_MEDIA_STOP; else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val am = ctx.getSystemService(AudioManager::class.java)
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)); am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return true
    }
}

// ───────────────────────── Status ─────────────────────────
data class Battery(val percent: Int, val charging: Boolean, val tempC: Float, val chargeTimeMin: Long)

object Status {
    fun battery(ctx: Context): Battery {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val ct = runCatching { bm.computeChargeTimeRemaining() }.getOrDefault(-1L)
        return Battery(if (lvl >= 0) lvl * 100 / scale else 0, st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL, temp, if (ct > 0) ct / 60_000 else -1)
    }

    fun network(ctx: Context): String {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "connected"
        }
    }

    fun online(ctx: Context) = network(ctx) != "offline"

    fun storage(ctx: Context): Pair<Long, Long> { val s = StatFs(ctx.filesDir.absolutePath); return s.availableBytes to s.totalBytes }

    fun summary(ctx: Context): JSONObject {
        val b = battery(ctx); val (free, total) = storage(ctx)
        return JSONObject()
            .put("time", java.time.ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm z")))
            .put("battery_percent", b.percent).put("charging", b.charging).put("battery_temp_c", b.tempC)
            .put("network", network(ctx))
            .put("storage_free_gb", "%.1f".format(free / 1e9)).put("storage_total_gb", "%.0f".format(total / 1e9))
            .put("do_not_disturb", Controls.isDnd(ctx)).put("ringer", Controls.ringerName(ctx))
            .put("torch", Controls.torchOn)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
    }
}

// ───────────────────────── Location & places ─────────────────────────
object Where {
    @SuppressLint("MissingPermission")
    suspend fun current(ctx: Context): Location? {
        if (!ctx.has(Manifest.permission.ACCESS_COARSE_LOCATION) && !ctx.has(Manifest.permission.ACCESS_FINE_LOCATION)) return null
        val client = LocationServices.getFusedLocationProviderClient(ctx)
        val loc = withTimeoutOrNull(8000) {
            suspendCancellableCoroutine<Location?> { cont ->
                val cts = CancellationTokenSource()
                client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token)
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                cont.invokeOnCancellation { cts.cancel() }
            }
        } ?: lastKnown(ctx)
        loc?.let { Prefs(ctx).apply { lastLat = it.latitude.toString(); lastLng = it.longitude.toString() } }
        return loc
    }

    @SuppressLint("MissingPermission")
    suspend fun lastKnown(ctx: Context): Location? {
        if (!ctx.has(Manifest.permission.ACCESS_COARSE_LOCATION)) return null
        return withTimeoutOrNull(4000) {
            suspendCancellableCoroutine { cont ->
                LocationServices.getFusedLocationProviderClient(ctx).lastLocation
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        }
    }

    @Suppress("DEPRECATION")
    suspend fun geocode(ctx: Context, address: String): Pair<Double, Double>? = withContext(Dispatchers.IO) {
        runCatching { Geocoder(ctx, Locale.getDefault()).getFromLocationName(address, 1)?.firstOrNull()?.let { it.latitude to it.longitude } }.getOrNull()
            ?: openMeteoGeocode(address)?.let { it.first to it.second }
    }

    @Suppress("DEPRECATION")
    suspend fun reverse(ctx: Context, lat: Double, lng: Double): String? = withContext(Dispatchers.IO) {
        runCatching { Geocoder(ctx, Locale.getDefault()).getFromLocation(lat, lng, 1)?.firstOrNull()?.let { a ->
            listOfNotNull(a.subLocality, a.locality ?: a.subAdminArea, a.adminArea).distinct().joinToString(", ")
        } }.getOrNull()
    }

    fun openMeteoGeocode(name: String): Triple<Double, Double, String>? = runCatching {
        val url = "https://geocoding-api.open-meteo.com/v1/search?count=1&name=" + URLEncoder.encode(name, "UTF-8")
        Groq.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            val o = JSONObject(r.body!!.string()).optJSONArray("results")?.optJSONObject(0) ?: return@use null
            Triple(o.getDouble("latitude"), o.getDouble("longitude"), o.optString("name"))
        }
    }.getOrNull()
}

// ───────────────────────── Weather (Open-Meteo, no key) ─────────────────────────
data class Weather(val place: String, val temp: Int, val feels: Int, val code: Int, val hi: Int, val lo: Int, val rainChance: Int, val isDay: Boolean, val nextHours: String) {
    val description get() = Wx.describe(code)
}

object Wx {
    fun describe(code: Int) = when (code) {
        0 -> "Clear"; 1 -> "Mostly clear"; 2 -> "Partly cloudy"; 3 -> "Overcast"; 45, 48 -> "Fog"
        51, 53, 55 -> "Drizzle"; 56, 57 -> "Freezing drizzle"; 61, 63, 65 -> "Rain"; 66, 67 -> "Freezing rain"
        71, 73, 75, 77 -> "Snow"; 80, 81, 82 -> "Showers"; 85, 86 -> "Snow showers"; 95 -> "Thunderstorm"; 96, 99 -> "Thunderstorm, hail"
        else -> "—"
    }

    suspend fun get(ctx: Context, placeName: String? = null, maxAgeMs: Long = 30 * 60_000): Weather? = withContext(Dispatchers.IO) {
        val prefs = Prefs(ctx)
        if (placeName == null && System.currentTimeMillis() - prefs.weatherTs < maxAgeMs && prefs.weatherCache.isNotBlank()) {
            parseCache(prefs.weatherCache)?.let { return@withContext it }
        }
        val (lat, lng, name) = if (placeName != null) {
            Where.openMeteoGeocode(placeName) ?: return@withContext null
        } else {
            val loc = Where.current(ctx)
            val la = loc?.latitude ?: prefs.lastLat.toDoubleOrNull() ?: return@withContext null
            val lo = loc?.longitude ?: prefs.lastLng.toDoubleOrNull() ?: return@withContext null
            Triple(la, lo, Where.reverse(ctx, la, lo)?.substringBefore(",") ?: "Here")
        }
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lng&current=temperature_2m,apparent_temperature,weather_code,is_day" +
            "&hourly=temperature_2m,precipitation_probability,weather_code&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=2"
        runCatching {
            Groq.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                val o = JSONObject(r.body!!.string())
                val cur = o.getJSONObject("current"); val d = o.getJSONObject("daily"); val h = o.getJSONObject("hourly")
                val nowIdx = h.getJSONArray("time").let { arr -> val nowIso = cur.getString("time").take(13); (0 until arr.length()).firstOrNull { arr.getString(it).startsWith(nowIso) } ?: 0 }
                val next = (1..4).joinToString(", ") { k -> val i = nowIdx + k * 2
                    "${h.getJSONArray("time").optString(i).takeLast(5)} ${h.getJSONArray("temperature_2m").optDouble(i).toInt()}° ${describe(h.getJSONArray("weather_code").optInt(i))}" }
                val w = Weather(name, cur.getDouble("temperature_2m").toInt(), cur.getDouble("apparent_temperature").toInt(), cur.getInt("weather_code"),
                    d.getJSONArray("temperature_2m_max").getDouble(0).toInt(), d.getJSONArray("temperature_2m_min").getDouble(0).toInt(),
                    d.getJSONArray("precipitation_probability_max").optInt(0, 0), cur.optInt("is_day", 1) == 1, next)
                if (placeName == null) { prefs.weatherCache = toCache(w); prefs.weatherTs = System.currentTimeMillis() }
                w
            }
        }.getOrNull()
    }

    fun cached(ctx: Context): Weather? = parseCache(Prefs(ctx).weatherCache)

    private fun toCache(w: Weather) = JSONObject().put("p", w.place).put("t", w.temp).put("f", w.feels).put("c", w.code).put("h", w.hi).put("l", w.lo).put("r", w.rainChance).put("d", w.isDay).put("n", w.nextHours).toString()
    private fun parseCache(s: String): Weather? = runCatching { val o = JSONObject(s); Weather(o.getString("p"), o.getInt("t"), o.getInt("f"), o.getInt("c"), o.getInt("h"), o.getInt("l"), o.getInt("r"), o.getBoolean("d"), o.optString("n")) }.getOrNull()
}

// ───────────────────────── SMS ─────────────────────────
object Sms {
    fun search(ctx: Context, query: String?, limit: Int = 15): List<JSONObject> {
        if (!ctx.has(Manifest.permission.READ_SMS)) return emptyList()
        val sel = query?.takeIf { it.isNotBlank() }?.let { "${Telephony.Sms.BODY} LIKE ? OR ${Telephony.Sms.ADDRESS} LIKE ?" }
        val args = query?.takeIf { it.isNotBlank() }?.let { arrayOf("%$it%", "%$it%") }
        val out = mutableListOf<JSONObject>()
        runCatching {
            ctx.contentResolver.query(Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE), sel, args, "${Telephony.Sms.DATE} DESC")?.use { c ->
                while (c.moveToNext() && out.size < limit) out += JSONObject()
                    .put("from", c.getString(0) ?: "").put("body", (c.getString(1) ?: "").take(400))
                    .put("time", fmtTime(c.getLong(2))).put("direction", if (c.getInt(3) == Telephony.Sms.MESSAGE_TYPE_SENT) "sent" else "received")
            }
        }
        return out
    }
}

// ───────────────────────── Guardian (phone health) ─────────────────────────
object Guardian {
    fun usageAccess(ctx: Context): Boolean {
        val ops = ctx.getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun label(ctx: Context, pkg: String) = runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

    fun screenTime(ctx: Context, hours: Int = 24): List<Pair<String, Long>> {
        if (!usageAccess(ctx)) return emptyList()
        val usm = ctx.getSystemService(UsageStatsManager::class.java)
        val end = System.currentTimeMillis()
        return usm.queryAndAggregateUsageStats(end - hours * 3_600_000L, end).values
            .filter { it.totalTimeInForeground > 60_000 && it.packageName != ctx.packageName }
            .sortedByDescending { it.totalTimeInForeground }.take(10)
            .map { label(ctx, it.packageName) to it.totalTimeInForeground / 60_000 }
    }

    fun biggestApps(ctx: Context, top: Int = 8): List<Pair<String, Long>> {
        if (!usageAccess(ctx)) return emptyList()
        val ssm = ctx.getSystemService(StorageStatsManager::class.java)
        val user = Process.myUserHandle()
        return ctx.packageManager.getInstalledApplications(0).asSequence()
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .mapNotNull { ai -> runCatching { val s = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, user); label(ctx, ai.packageName) to (s.appBytes + s.dataBytes + s.cacheBytes) }.getOrNull() }
            .sortedByDescending { it.second }.take(top).toList()
    }

    private val sensitive = mapOf(
        Manifest.permission.ACCESS_FINE_LOCATION to "location", Manifest.permission.ACCESS_BACKGROUND_LOCATION to "background location",
        Manifest.permission.RECORD_AUDIO to "microphone", Manifest.permission.CAMERA to "camera", Manifest.permission.READ_CONTACTS to "contacts",
        Manifest.permission.READ_SMS to "SMS", Manifest.permission.READ_CALL_LOG to "call log", Manifest.permission.BODY_SENSORS to "body sensors")

    fun sensitiveApps(ctx: Context): List<Pair<String, List<String>>> {
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        val pkgs: List<PackageInfo> = runCatching { pm.getInstalledPackages(PackageManager.GET_PERMISSIONS) }.getOrDefault(emptyList())
        return pkgs.filter { (it.applicationInfo?.flags ?: ApplicationInfo.FLAG_SYSTEM) and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != ctx.packageName }
            .mapNotNull { p ->
                val req = p.requestedPermissions ?: return@mapNotNull null
                val flags = p.requestedPermissionsFlags ?: return@mapNotNull null
                val granted = req.indices.filter { flags[it] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 }.mapNotNull { sensitive[req[it]] }
                if (granted.isEmpty()) null else label(ctx, p.packageName) to granted
            }.sortedByDescending { it.second.size }
    }

    fun report(ctx: Context): JSONObject {
        val b = Status.battery(ctx); val (free, total) = Status.storage(ctx)
        val o = JSONObject()
            .put("battery", "${b.percent}%${if (b.charging) " charging" else ""}, ${b.tempC}°C${if (b.tempC > 40) " (HOT)" else ""}")
            .put("storage", "%.1f GB free of %.0f GB".format(free / 1e9, total / 1e9) + if (free < total * 0.1) " (LOW)" else "")
        if (!usageAccess(ctx)) o.put("note", "Usage access not granted: screen time and app sizes unavailable.")
        else {
            o.put("screen_time_24h_min", JSONObject().apply { screenTime(ctx).forEach { put(it.first, it.second) } })
            o.put("largest_apps_mb", JSONObject().apply { biggestApps(ctx, 5).forEach { put(it.first, it.second / 1_000_000) } })
        }
        o.put("apps_with_sensitive_access", JSONObject().apply { sensitiveApps(ctx).take(12).forEach { put(it.first, it.second.joinToString(", ")) } })
        return o
    }
}

fun fmtTime(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm"))
fun fmtClock(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
