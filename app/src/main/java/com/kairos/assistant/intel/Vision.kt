package com.kairos.assistant.intel

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.kairos.assistant.core.Db
import com.kairos.assistant.core.Place
import com.kairos.assistant.device.Where
import com.kairos.assistant.rules.RuleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.resume

data class Analysis(val text: String, val passes: List<Extractors.Bcbp>, val codes: List<String>, val raw: List<Pair<String, Int>> = emptyList())

/** On-device OCR + barcode reading (ML Kit, bundled models — works offline). */
object Vision {
    private val ocrClient by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val barcodeClient by lazy {
        BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_PDF417, Barcode.FORMAT_AZTEC, Barcode.FORMAT_QR_CODE, Barcode.FORMAT_DATA_MATRIX).build())
    }

    private suspend fun <T> Task<T>.await(): T? = suspendCancellableCoroutine { c ->
        addOnSuccessListener { if (c.isActive) c.resume(it) }
        addOnFailureListener { if (c.isActive) c.resume(null) }
    }

    suspend fun ocr(bmp: Bitmap): String = ocrClient.process(InputImage.fromBitmap(bmp, 0)).await()?.text.orEmpty()

    suspend fun barcodes(bmp: Bitmap): List<Barcode> = barcodeClient.process(InputImage.fromBitmap(bmp, 0)).await().orEmpty()

    suspend fun analyze(bmp: Bitmap): Analysis {
        val text = ocr(bmp)
        val bcs = barcodes(bmp)
        val raws = bcs.mapNotNull { it.rawValue }
        return Analysis(text, raws.mapNotNull { Extractors.parseBcbp(it) }, raws, bcs.mapNotNull { b -> b.rawValue?.let { it to b.format } })
    }

    /** Analyze + persist: OCR text → memory, boarding passes → flight item + vault + airport geofence. */
    suspend fun ingest(ctx: Context, bmp: Bitmap, source: String, ts: Long = System.currentTimeMillis()): Analysis {
        val a = analyze(bmp)
        val db = Db.get(ctx)
        if (a.text.isNotBlank()) db.addMemory(source, a.text.lineSequence().firstOrNull()?.take(80) ?: source, a.text, ts)
        a.passes.forEach { p ->
            val raw = a.raw.firstOrNull { Extractors.parseBcbp(it.first) == p }
            savePass(ctx, p, raw?.first ?: "", raw?.second ?: Barcode.FORMAT_PDF417)
        }
        // Text-only flight info (no barcode) still becomes a flight item
        if (a.passes.isEmpty()) Extractors.flight(a.text)?.let { f ->
            if (f.flight != null) db.upsertItem("flight:${f.flight}", "flight", listOfNotNull(f.flight, f.from?.let { "$it→${f.to}" }).joinToString(" · "),
                listOfNotNull(f.gate?.let { "Gate $it" }, f.seat?.let { "Seat $it" }, f.pnr?.let { "PNR $it" }).joinToString(" · "),
                JSONObject().put("uid", "flight:${f.flight}").put("flight", f.flight).put("pnr", f.pnr ?: "").put("from", f.from ?: "").put("to", f.to ?: "").put("seat", f.seat ?: "").put("gate", f.gate ?: ""),
                ts, ts + 3L * 86_400_000, "")
        }
        return a
    }

    suspend fun savePass(ctx: Context, p: Extractors.Bcbp, raw: String, format: Int) {
        val db = Db.get(ctx)
        val fl = "${p.carrier}${p.flight}"
        val date = p.date ?: LocalDate.now()
        val data = JSONObject().put("uid", "flight:$fl").put("flight", fl).put("pnr", p.pnr).put("from", p.from).put("to", p.to)
            .put("seat", p.seat).put("seq", p.seq).put("name", p.name).put("date", date.toString()).put("barcode", raw).put("format", format)
        val expires = date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        db.upsertItem("flight:$fl", "flight", "$fl · ${p.from}→${p.to}", "Seat ${p.seat.ifBlank { "—" }} · PNR ${p.pnr} · ${date}", data, System.currentTimeMillis(), expires, "")
        if (db.vault("boarding_pass").none { it.title.startsWith(fl) && it.content.contains(p.pnr) })
            db.addVault("boarding_pass", "$fl ${p.from}→${p.to} $date", data.toString(), expires)
        val place = "airport:${p.from.lowercase()}"
        if (db.place(place) == null) Where.geocode(ctx, "${p.from} airport")?.let { db.savePlace(Place(place, it.first, it.second, 1500f)); RuleEngine.syncGeofences(ctx) }
    }

    fun loadBitmap(ctx: Context, uri: Uri, maxDim: Int = 2000): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / sample > maxDim) sample *= 2
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
    }.getOrNull()

    suspend fun pdfPages(ctx: Context, uri: Uri, maxPages: Int = 3): List<Bitmap> = withContext(Dispatchers.IO) {
        runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                PdfRenderer(pfd).use { r ->
                    (0 until minOf(r.pageCount, maxPages)).map { i ->
                        r.openPage(i).use { page ->
                            val scale = 2000f / maxOf(page.width, page.height)
                            val bmp = Bitmap.createBitmap((page.width * scale).toInt(), (page.height * scale).toInt(), Bitmap.Config.ARGB_8888)
                            Canvas(bmp).drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bmp
                        }
                    }
                }
            }
        }.getOrNull().orEmpty()
    }

    /** Re-draws a scannable barcode (for the boarding-pass card). */
    fun encode(raw: String, mlkitFormat: Int, w: Int, h: Int): Bitmap? = runCatching {
        val fmt = when (mlkitFormat) { Barcode.FORMAT_AZTEC -> BarcodeFormat.AZTEC; Barcode.FORMAT_QR_CODE -> BarcodeFormat.QR_CODE; Barcode.FORMAT_DATA_MATRIX -> BarcodeFormat.DATA_MATRIX; else -> BarcodeFormat.PDF_417 }
        val m = MultiFormatWriter().encode(raw, fmt, w, h, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) Color.BLACK else Color.WHITE }
        Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
    }.getOrNull()
}
