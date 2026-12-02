package com.kairos.assistant.work

import android.Manifest
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.core.Prefs
import com.kairos.assistant.device.Calendar
import com.kairos.assistant.device.Status
import com.kairos.assistant.device.Wx
import com.kairos.assistant.device.fmtClock
import com.kairos.assistant.device.has
import com.kairos.assistant.intel.MomentEngine
import com.kairos.assistant.intel.Vision
import com.kairos.assistant.widgets.Widgets
import java.time.LocalDate
import java.time.LocalTime

/** Recomputes the moment, refreshes widgets, and fires the few proactive alerts worth an interruption. */
class MomentWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = Prefs(ctx)
        val db = Db.get(ctx)
        if (Status.online(ctx) && System.currentTimeMillis() - prefs.weatherTs > 45 * 60_000) runCatching { Wx.get(ctx) }
        Widgets.updateAll(ctx)
        if (prefs.paused) return Result.success()

        val moments = MomentEngine.compute(ctx)
        val today = LocalDate.now().toString()
        val unlock = inputData.getBoolean("unlock", false)
        val airport = inputData.getBoolean("airport", false)

        moments.forEach { m ->
            when (m.kind) {
                "flight" -> if ((airport || m.priority >= 96) && db.firedOnce("${m.id}:$today:${if (airport) "airport" else "day"}")) {
                    val n = Notifier.builder(ctx, Notifier.CH_ALERTS, m.title, m.subtitle.ifBlank { "Your boarding pass is ready" })
                        .setContentIntent(Notifier.openAppIntent(ctx, "feed")).setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC).build()
                    Notifier.post(ctx, m.id.hashCode(), n)
                }
                "meeting" -> {
                    val begin = m.data.optLong("begin")
                    val mins = (begin - System.currentTimeMillis()) / 60_000
                    if (m.link != null && mins in 0..12 && db.firedOnce("join:${m.id}")) {
                        val pi = PendingIntent.getActivity(ctx, m.id.hashCode(), Intent(Intent.ACTION_VIEW, Uri.parse(m.link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
                        Notifier.post(ctx, m.id.hashCode(), Notifier.builder(ctx, Notifier.CH_MOMENTS, m.title, m.subtitle).setContentIntent(pi)
                            .addAction(0, if (m.link.startsWith("http")) "Join" else "Navigate", pi).build(), proactive = true)
                    }
                }
                "battery" -> if (db.firedOnce("${m.id}:$today")) {
                    Notifier.post(ctx, 7001, Notifier.builder(ctx, Notifier.CH_MOMENTS, m.title, m.subtitle).build(), proactive = true)
                }
            }
        }

        // Morning brief: first unlock after 6:00
        if (unlock && prefs.morningBrief && LocalTime.now().hour in 6..11 && prefs.lastBriefDay != today) {
            prefs.lastBriefDay = today
            val ev = Calendar.upcoming(ctx, 14)
            val w = Wx.cached(ctx)
            val lines = mutableListOf<String>()
            w?.let { lines += "${it.temp}° ${it.description}, high ${it.hi}° · rain ${it.rainChance}%" }
            lines += if (ev.isEmpty()) "No events today" else ev.take(4).joinToString("\n") { "${fmtClock(it.begin)}  ${it.title}" }
            db.items("delivery", 5, activeOnly = true).filter { it.data.optString("status") in setOf("OUT_FOR_DELIVERY", "ARRIVING") }.takeIf { it.isNotEmpty() }?.let { lines += "${it.size} deliver${if (it.size == 1) "y" else "ies"} coming" }
            db.items("bill", 5, activeOnly = true).takeIf { it.isNotEmpty() }?.let { lines += "${it.size} bill${if (it.size == 1) "" else "s"} due soon" }
            Notifier.post(ctx, 7100, Notifier.builder(ctx, Notifier.CH_DIGEST, MomentEngine.greeting() + (prefs.userName.takeIf { it.isNotBlank() }?.let { ", $it" } ?: ""), lines.joinToString("\n")).build())
        }
        return Result.success()
    }

    companion object {
        fun kick(ctx: Context, unlock: Boolean = false, airportArrival: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<MomentWorker>().setInputData(workDataOf("unlock" to unlock, "airport" to airportArrival)).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(if (airportArrival) "moment_airport" else "moment_kick", ExistingWorkPolicy.REPLACE, req)
        }
    }
}

/** While charging: read new screenshots/downloads with on-device OCR + barcode scan, build "phone memory". */
class IndexWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = Prefs(ctx)
        val db = Db.get(ctx)
        // Retention: keep 60 days of notifications
        val cutoff = System.currentTimeMillis() - 60L * 86_400_000
        db.deleteOldNotifs(cutoff); db.pruneMemory(cutoff)

        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        if (!ctx.has(perm) || prefs.paused) return Result.success()
        val since = maxOf(prefs.lastIndexTs, System.currentTimeMillis() - 30L * 86_400_000) / 1000
        var newest = prefs.lastIndexTs
        val uris = mutableListOf<Pair<Uri, Long>>()
        ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.RELATIVE_PATH),
            "${MediaStore.Images.Media.DATE_ADDED} > ? AND (${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?)",
            arrayOf(since.toString(), "%Screenshot%", "%Download%"), "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { c ->
            while (c.moveToNext() && uris.size < 80) uris += ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)) to c.getLong(1) * 1000
        }
        for ((uri, added) in uris) {
            if (isStopped) break
            if (db.isIndexed(uri.toString())) continue
            Vision.loadBitmap(ctx, uri, 1600)?.let { bmp -> runCatching { Vision.ingest(ctx, bmp, "screenshot", added) }; bmp.recycle() }
            db.markIndexed(uri.toString())
            newest = maxOf(newest, added)
        }
        prefs.lastIndexTs = newest
        return Result.success()
    }

    companion object {
        fun runNow(ctx: Context) = WorkManager.getInstance(ctx).enqueueUniqueWork("index_now", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<IndexWorker>().build())
    }
}

