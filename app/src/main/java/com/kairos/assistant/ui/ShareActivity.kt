package com.kairos.assistant.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.kairos.assistant.intel.Vision
import com.kairos.assistant.widgets.Widgets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** "Share → Kairos": text, screenshots, PDFs (boarding passes, tickets, bills). Everything is read on-device. */
class ShareActivity : ComponentActivity() {
    private var status by mutableStateOf("Reading…")

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            KairosTheme {
                Scrim(onTap = { finish() }) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        Glass(Modifier.fillMaxWidth().padding(16.dp), tint = K.violet) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                                KairosOrb(72.dp, thinking = true)
                                Spacer(Modifier.height(12.dp))
                                Text(status, style = K.h2.copy(color = Color.White))
                                Text("On-device, private", style = K.small)
                            }
                        }
                    }
                }
            }
        }
        handle(intent)
    }

    private fun handle(i: Intent) {
        val text = i.getStringExtra(Intent.EXTRA_TEXT)
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                if (uri == null) return@withContext text ?: ""
                val type = contentResolver.getType(uri) ?: i.type ?: ""
                val pages = if (type.contains("pdf")) Vision.pdfPages(this@ShareActivity, uri) else listOfNotNull(Vision.loadBitmap(this@ShareActivity, uri))
                val sb = StringBuilder()
                var passes = 0
                pages.forEach { bmp -> val a = runCatching { Vision.ingest(this@ShareActivity, bmp, "shared") }.getOrNull(); if (a != null) { sb.appendLine(a.text); passes += a.passes.size } }
                if (passes > 0) { status = "Boarding pass saved ✓"; Widgets.refreshSoon(this@ShareActivity) }
                listOfNotNull(text, sb.toString().trim().ifBlank { null }).joinToString("\n")
            }
            if (status.startsWith("Boarding")) delay(900)
            if (found.isBlank()) { status = "Nothing readable found"; delay(1200); finish(); return@launch }
            startActivity(Intent(this@ShareActivity, OverlayActivity::class.java).putExtra("selection", found.take(6000)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }
    }
}
