package com.kairos.assistant

import android.app.Application
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.work.IndexWorker
import com.kairos.assistant.work.MomentWorker
import java.util.concurrent.TimeUnit

class KairosApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifier.createChannels(this)
        scheduleWork()
    }

    private fun scheduleWork() {
        val wm = WorkManager.getInstance(this)
        // Light: recompute "the moment" + widgets every 30 min. No network unless weather is stale.
        wm.enqueueUniquePeriodicWork(
            "moments", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<MomentWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).build()
        )
        // Heavy: OCR/barcode indexing of new screenshots & downloads — only while charging.
        wm.enqueueUniquePeriodicWork(
            "index", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<IndexWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresCharging(true).build()).build()
        )
    }
}
