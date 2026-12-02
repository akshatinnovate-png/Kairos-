package com.kairos.assistant.widgets

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import android.text.TextUtils
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.kairos.assistant.R
import com.kairos.assistant.assist.KairosVoiceService
import com.kairos.assistant.core.Notifier
import com.kairos.assistant.device.Battery
import com.kairos.assistant.device.CalEvent
import com.kairos.assistant.device.Calendar
import com.kairos.assistant.device.Controls
import com.kairos.assistant.device.Status
import com.kairos.assistant.device.Weather
import com.kairos.assistant.device.Wx
import com.kairos.assistant.device.fmtClock
import com.kairos.assistant.intel.Moment
import com.kairos.assistant.intel.MomentEngine
import com.kairos.assistant.intel.Vision
import com.kairos.assistant.receivers.ActionReceiver
import com.kairos.assistant.ui.MainActivity
import com.kairos.assistant.ui.OverlayActivity
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

// ───────────────────────── Providers ─────────────────────────
abstract class KairosWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = async { ids.forEach { Widgets.update(ctx, mgr, it, this::class.java) } }
    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, newOptions: android.os.Bundle?) = async { Widgets.update(ctx, mgr, id, this::class.java) }
    /** Render off the main thread (calendar/DB reads + bitmap drawing). */
    private fun async(block: () -> Unit) {
        val pr = goAsync()
        Thread { try { block() } catch (_: Exception) { } finally { pr.finish() } }.start()
    }
}
class NowWidget : KairosWidget()
class BatteryWidget : KairosWidget()
class WeatherWidget : KairosWidget()
class NextUpWidget : KairosWidget()
class ClockWidget : KairosWidget()
class QuickWidget : KairosWidget()

object Widgets {
    private val main = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private val all = listOf(NowWidget::class.java, BatteryWidget::class.java, WeatherWidget::class.java, NextUpWidget::class.java, ClockWidget::class.java, QuickWidget::class.java)

    /** Debounced refresh of every widget (coalesces bursts of notifications). */
    fun refreshSoon(ctx: Context) {
        val app = ctx.applicationContext
        main.post {
            pending?.let { main.removeCallbacks(it) }
            pending = Runnable { Thread { runCatching { updateAll(app) } }.start() }.also { main.postDelayed(it, 1500) }
        }
    }

    fun refreshBattery(ctx: Context) = Thread { runCatching { updateClass(ctx.applicationContext, BatteryWidget::class.java) } }.start()

    fun updateAll(ctx: Context) = all.forEach { updateClass(ctx, it) }

    private fun updateClass(ctx: Context, cls: Class<out KairosWidget>) {
        val mgr = AppWidgetManager.getInstance(ctx)
        mgr.getAppWidgetIds(ComponentName(ctx, cls)).forEach { update(ctx, mgr, it, cls) }
    }

    fun update(ctx: Context, mgr: AppWidgetManager, id: Int, cls: Class<out KairosWidget>) {
        val opts = mgr.getAppWidgetOptions(id)
        val d = ctx.resources.displayMetrics.density
        val wDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0).takeIf { it > 0 } ?: opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 160).coerceAtLeast(110)
        val hDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 160).coerceAtLeast(50)
        val scale = minOf(d, 2.6f)
        val w = (wDp * scale).toInt().coerceIn(200, 1100)
        val h = (hDp * scale).toInt().coerceIn(120, 1100)
        val rv: RemoteViews = when (cls) {
            ClockWidget::class.java -> RemoteViews(ctx.packageName, R.layout.widget_clock).apply {
                setOnClickPendingIntent(R.id.root, activity(ctx, 41, Intent(AlarmClock.ACTION_SHOW_ALARMS)))
            }
            QuickWidget::class.java -> RemoteViews(ctx.packageName, R.layout.widget_quick).apply {
                setOnClickPendingIntent(R.id.q_ask, overlay(ctx))
                setOnClickPendingIntent(R.id.q_code, action(ctx, "copy_otp"))
                setOnClickPendingIntent(R.id.q_silence, action(ctx, "toggle_dnd"))
                setOnClickPendingIntent(R.id.q_torch, action(ctx, "toggle_torch"))
                setInt(R.id.q_silence, "setBackgroundResource", if (Controls.isDnd(ctx)) R.drawable.quick_btn_on else R.drawable.quick_btn_bg)
                setInt(R.id.q_torch, "setBackgroundResource", if (Controls.torchOn) R.drawable.quick_btn_on else R.drawable.quick_btn_bg)
            }
            else -> RemoteViews(ctx.packageName, R.layout.widget_image).apply {
                setInt(R.id.root, "setBackgroundResource", 0)
                when (cls) {
                    NowWidget::class.java -> {
                        val m = MomentEngine.compute(ctx).first()
                        setImageViewBitmap(R.id.img, Art.now(ctx, w, h, m))
                        setOnClickPendingIntent(R.id.img, momentIntent(ctx, m))
                        setContentDescription(R.id.img, m.title)
                    }
                    BatteryWidget::class.java -> {
                        val s = minOf(w, h)
                        setImageViewBitmap(R.id.img, Art.battery(s, s, Status.battery(ctx)))
                        setOnClickPendingIntent(R.id.img, activity(ctx, 42, Intent(ctx, MainActivity::class.java).putExtra("tab", "guardian")))
                    }
                    WeatherWidget::class.java -> {
                        setImageViewBitmap(R.id.img, Art.weather(w, h, Wx.cached(ctx)))
                        setOnClickPendingIntent(R.id.img, activity(ctx, 43, Intent(ctx, MainActivity::class.java)))
                    }
                    NextUpWidget::class.java -> {
                        val ev = Calendar.upcoming(ctx, 36).firstOrNull { it.end > System.currentTimeMillis() }
                        setImageViewBitmap(R.id.img, Art.nextUp(w, h, ev))
                        val uri = Uri.parse("content://com.android.calendar/time/${ev?.begin ?: System.currentTimeMillis()}")
                        setOnClickPendingIntent(R.id.img, activity(ctx, 44, Intent(Intent.ACTION_VIEW, uri)))
                    }
                }
            }
        }
        runCatching { mgr.updateAppWidget(id, rv) }
    }

    private fun activity(ctx: Context, code: Int, i: Intent) = PendingIntent.getActivity(ctx, code, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun action(ctx: Context, a: String) = PendingIntent.getBroadcast(ctx, a.hashCode(), Intent(ctx, ActionReceiver::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun overlay(ctx: Context) = activity(ctx, 40, Intent(ctx, OverlayActivity::class.java).putExtra("voice", true))

    private fun momentIntent(ctx: Context, m: Moment): PendingIntent = when {
        m.copy != null -> PendingIntent.getBroadcast(ctx, 45, Intent(ctx, ActionReceiver::class.java).setAction("copy").putExtra("text", m.copy), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        m.link != null -> activity(ctx, 46, Intent(Intent.ACTION_VIEW, Uri.parse(m.link)))
        m.kind in setOf("flight", "delivery", "bill", "scam", "request") -> activity(ctx, 47, Intent(ctx, MainActivity::class.java).putExtra("tab", "feed"))
        m.kind == "battery" -> activity(ctx, 48, Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
        else -> overlay(ctx)
    }

    /** Opens the assistant from anywhere: real assist session if Kairos is the default assistant, else the overlay. */
    fun launchAssistant(ctx: Context, select: Boolean, fromWake: Boolean = false) {
        if (KairosVoiceService.show(ctx, select, fromWake)) return
        val i = Intent(ctx, OverlayActivity::class.java).putExtra("voice", true).putExtra("wake", fromWake).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Settings.canDrawOverlays(ctx)) { runCatching { ctx.startActivity(i) }; return }
        // Fallback: full-screen intent (opens directly when locked/screen-off; heads-up otherwise)
        val pi = PendingIntent.getActivity(ctx, 49, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notifier.builder(ctx, Notifier.CH_WAKE, "Kairos is listening", "Tap to talk").setContentIntent(pi).setFullScreenIntent(pi, true)
            .setPriority(NotificationCompat.PRIORITY_MAX).setCategory(NotificationCompat.CATEGORY_CALL).setTimeoutAfter(15_000).build()
        Notifier.post(ctx, 4949, n)
    }

    fun openPermissions(ctx: Context) = runCatching { ctx.startActivity(Intent(ctx, MainActivity::class.java).putExtra("tab", "settings").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

// ───────────────────────── Art (Canvas renderers) ─────────────────────────
object Art {
    private val sansBlack = Typeface.create("sans-serif-black", Typeface.NORMAL)
    private val sansBold = Typeface.create("sans-serif", Typeface.BOLD)
    private val sansMed = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val sans = Typeface.create("sans-serif", Typeface.NORMAL)

    private fun base(w: Int, h: Int, top: Int, bottom: Int): Pair<Bitmap, Canvas> {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val r = minOf(w, h) * 0.16f
        val clip = Path().apply { addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, Path.Direction.CW) }
        c.clipPath(clip)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = LinearGradient(0f, 0f, 0f, h.toFloat(), top, bottom, Shader.TileMode.CLAMP) })
        return b to c
    }

    private fun glow(c: Canvas, x: Float, y: Float, r: Float, color: Int, alpha: Int = 150) {
        c.drawCircle(x, y, r, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(x, y, r, (alpha shl 24) or (color and 0xFFFFFF), color and 0xFFFFFF, Shader.TileMode.CLAMP)
        })
    }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, tf: Typeface, maxW: Float, align: Paint.Align = Paint.Align.LEFT, spacing: Float = 0f) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; this.color = color; typeface = tf; textAlign = align; letterSpacing = spacing }
        c.drawText(TextUtils.ellipsize(s, android.text.TextPaint(p), maxW, TextUtils.TruncateAt.END).toString(), x, y, p)
    }

    private fun wrap(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, tf: Typeface, maxW: Float, maxLines: Int, lineH: Float = 1.12f): Float {
        val p = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; this.color = color; typeface = tf; letterSpacing = -0.02f }
        val words = s.split(" "); var line = ""; var yy = y; var lines = 0
        for ((i, wd) in words.withIndex()) {
            val t = if (line.isEmpty()) wd else "$line $wd"
            if (p.measureText(t) > maxW && line.isNotEmpty()) {
                lines++
                if (lines == maxLines) { c.drawText(TextUtils.ellipsize(words.drop(i - line.split(" ").size).joinToString(" "), p, maxW, TextUtils.TruncateAt.END).toString(), x, yy, p); return yy }
                c.drawText(line, x, yy, p); yy += size * lineH; line = wd
            } else line = t
        }
        if (line.isNotEmpty()) c.drawText(line, x, yy, p)
        return yy
    }

    fun now(ctx: Context, w: Int, h: Int, m: Moment): Bitmap {
        val accent = m.accent.toInt()
        val (b, c) = base(w, h, 0xFF15151C.toInt(), 0xFF07070A.toInt())
        glow(c, w * 0.92f, h * 0.05f, maxOf(w, h) * 0.75f, accent, 120)
        glow(c, w * 0.05f, h * 1.05f, maxOf(w, h) * 0.5f, 0xFF7B61FF.toInt(), 70)
        val pad = minOf(w, h) * 0.1f
        // Header: orb dot + KAIROS · NOW
        val hs = h * 0.075f
        c.drawCircle(pad + hs * 0.45f, pad + hs * 0.1f, hs * 0.45f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = SweepGradient(pad + hs * 0.45f, pad + hs * 0.1f, intArrayOf(0xFF7B61FF.toInt(), 0xFF00D4FF.toInt(), 0xFFFF4FD8.toInt(), 0xFF7B61FF.toInt()), null)
        })
        text(c, "KAIROS · ${label(m.kind)}", pad + hs * 1.3f, pad + hs * 0.45f, hs, 0x99FFFFFF.toInt(), sansBold, w - pad * 3, spacing = 0.12f)

        val hasCode = m.kind == "flight" && m.data.optString("barcode").isNotBlank()
        val textW = if (hasCode) w * 0.52f else w - pad * 2
        val titleSize = h * (if (w > h * 1.6f) 0.15f else 0.12f)
        val endY = wrap(c, m.title, pad, pad + hs + titleSize * 1.25f, titleSize, 0xFFFFFFFF.toInt(), sansBlack, textW, 2)
        wrap(c, m.subtitle, pad, endY + titleSize * 0.95f, titleSize * 0.52f, 0xB3FFFFFF.toInt(), sansMed, textW, 2)

        // Accent pill
        val pillH = h * 0.11f
        val pill = RectF(pad, h - pad - pillH, pad + pillH * 3.6f, h - pad)
        c.drawRoundRect(pill, pillH / 2, pillH / 2, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = (0x33 shl 24) or (accent and 0xFFFFFF) })
        text(c, action(m), pill.centerX(), pill.centerY() + pillH * 0.17f, pillH * 0.46f, accent or 0xFF000000.toInt(), sansBold, pill.width() - 8, Paint.Align.CENTER)

        if (hasCode) {
            val bw = (w * 0.36f).toInt(); val bh = (h * 0.62f).toInt()
            val card = RectF(w - pad - bw, (h - bh) / 2f, w - pad, (h + bh) / 2f)
            c.drawRoundRect(card, 18f, 18f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() })
            Vision.encode(m.data.optString("barcode"), m.data.optInt("format"), bw - 24, bh - 24)?.let {
                c.drawBitmap(it, null, RectF(card.left + 12, card.top + 12, card.right - 12, card.bottom - 12), Paint(Paint.FILTER_BITMAP_FLAG))
            }
        } else {
            text(c, fmtClock(System.currentTimeMillis()), w - pad, pad + hs * 0.45f, hs, 0x66FFFFFF.toInt(), sansMed, w * 0.3f, Paint.Align.RIGHT)
        }
        return b
    }

    private fun label(kind: String) = when (kind) { "flight" -> "TRAVEL"; "meeting" -> "NEXT UP"; "code" -> "CODE"; "battery" -> "POWER"; "delivery" -> "DELIVERY"; "scam" -> "SHIELD"; "bill" -> "MONEY"; "request" -> "FOR YOU"; "weather" -> "WEATHER"; "brief" -> "BRIEF"; "recap" -> "RECAP"; else -> "NOW" }
    private fun action(m: Moment) = when { m.copy != null -> "Copy"; m.link?.startsWith("http") == true -> "Join"; m.link != null -> "Go"; m.kind == "flight" -> "Pass"; m.kind == "battery" -> "Saver"; m.kind in setOf("delivery", "bill", "scam", "request") -> "Open"; else -> "Ask" }

    fun battery(w: Int, h: Int, bt: Battery): Bitmap {
        val (b, c) = base(w, h, 0xFF1A1A20.toInt(), 0xFF0A0A0E.toInt())
        val col = when { bt.charging -> 0xFF30D158.toInt(); bt.percent <= 15 -> 0xFFFF453A.toInt(); bt.percent <= 30 -> 0xFFFFD60A.toInt(); else -> 0xFF30D158.toInt() }
        glow(c, w / 2f, h * 0.45f, w * 0.6f, col, 60)
        val stroke = w * 0.085f
        val r = RectF(w * 0.2f, h * 0.13f, w * 0.8f, h * 0.13f + w * 0.6f)
        c.drawArc(r, -90f, 360f, false, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; color = 0x22FFFFFF })
        val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND; color = col }
        c.drawArc(r, -90f, 360f * bt.percent / 100f, false, Paint(arc).apply { maskFilter = BlurMaskFilter(stroke * 0.9f, BlurMaskFilter.Blur.NORMAL); alpha = 140 })
        c.drawArc(r, -90f, 360f * bt.percent / 100f, false, arc)
        if (bt.charging) {
            val cx = r.centerX(); val cy = r.centerY(); val s = w * 0.11f
            val bolt = Path().apply { moveTo(cx + s * 0.1f, cy - s); lineTo(cx - s * 0.55f, cy + s * 0.1f); lineTo(cx - s * 0.05f, cy + s * 0.1f); lineTo(cx - s * 0.15f, cy + s); lineTo(cx + s * 0.55f, cy - s * 0.15f); lineTo(cx + s * 0.05f, cy - s * 0.15f); close() }
            c.drawPath(bolt, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col })
        } else text(c, "${bt.percent}", r.centerX(), r.centerY() + w * 0.075f, w * 0.2f, 0xFFFFFFFF.toInt(), sansBlack, w * 0.5f, Paint.Align.CENTER)
        text(c, "${bt.percent}%", w * 0.12f, h * 0.9f, w * 0.13f, 0xFFFFFFFF.toInt(), sansBlack, w * 0.5f)
        val sub = when { bt.charging && bt.chargeTimeMin > 0 -> "${bt.chargeTimeMin} min to full"; bt.charging -> "Charging"; bt.percent <= 20 -> "Low"; else -> "Phone" }
        text(c, sub, w * 0.88f, h * 0.9f, w * 0.075f, 0x99FFFFFF.toInt(), sansMed, w * 0.45f, Paint.Align.RIGHT)
        return b
    }

    fun weather(w: Int, h: Int, wx: Weather?): Bitmap {
        val (top, bottom) = when {
            wx == null -> 0xFF2C2C3A.toInt() to 0xFF121218.toInt()
            !wx.isDay -> 0xFF14163A.toInt() to 0xFF07070F.toInt()
            wx.code >= 51 -> 0xFF4A5A70.toInt() to 0xFF1D2430.toInt()
            wx.code >= 2 -> 0xFF5B7DA8.toInt() to 0xFF2B4466.toInt()
            wx.temp >= 33 -> 0xFFFF8A3D.toInt() to 0xFFC2410C.toInt()
            else -> 0xFF2F8CFF.toInt() to 0xFF0B4FB3.toInt()
        }
        val (b, c) = base(w, h, top, bottom)
        val pad = minOf(w, h) * 0.1f
        if (wx == null) {
            text(c, "Weather", pad, pad + h * 0.12f, h * 0.12f, 0xFFFFFFFF.toInt(), sansBold, w - pad * 2)
            wrap(c, "Open Kairos once and allow location to see the forecast here.", pad, h * 0.5f, h * 0.075f, 0xB3FFFFFF.toInt(), sansMed, w - pad * 2, 3)
            return b
        }
        if (wx.isDay && wx.code < 3) glow(c, w * 0.85f, h * 0.15f, w * 0.45f, 0xFFFFE08A.toInt(), 170)
        text(c, wx.place, pad, pad + h * 0.1f, h * 0.1f, 0xFFFFFFFF.toInt(), sansBold, w - pad * 2)
        text(c, "${wx.temp}°", pad - h * 0.02f, pad + h * 0.48f, h * 0.38f, 0xFFFFFFFF.toInt(), sans, w - pad * 2, spacing = -0.04f)
        text(c, wx.description, pad, h - pad - h * 0.13f, h * 0.09f, 0xFFFFFFFF.toInt(), sansBold, w - pad * 2)
        text(c, "H:${wx.hi}°  L:${wx.lo}°" + if (wx.rainChance >= 30) "  ☂ ${wx.rainChance}%" else "", pad, h - pad, h * 0.085f, 0xCCFFFFFF.toInt(), sansMed, w - pad * 2)
        return b
    }

    fun nextUp(w: Int, h: Int, ev: CalEvent?): Bitmap {
        val (b, c) = base(w, h, 0xFFF7F7F9.toInt(), 0xFFECECF0.toInt())
        val pad = minOf(w, h) * 0.1f
        val today = LocalDate.now()
        text(c, today.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault()).uppercase(), pad, pad + h * 0.08f, h * 0.08f, 0xFFFF3B30.toInt(), sansBold, w - pad * 2, spacing = 0.06f)
        text(c, today.dayOfMonth.toString(), pad - h * 0.01f, pad + h * 0.36f, h * 0.3f, 0xFF1C1C1E.toInt(), sans, w - pad * 2, spacing = -0.03f)
        if (ev == null) {
            text(c, "No more events", pad, h - pad - h * 0.07f, h * 0.085f, 0xFF8E8E93.toInt(), sansMed, w - pad * 2)
        } else {
            val top = h * 0.6f
            c.drawRoundRect(RectF(pad, top, pad + h * 0.025f, h - pad), 8f, 8f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF7B61FF.toInt() })
            text(c, ev.title, pad + h * 0.06f, top + h * 0.09f, h * 0.09f, 0xFF1C1C1E.toInt(), sansBold, w - pad * 2 - h * 0.06f)
            val whenTxt = if (ev.allDay) "All day" else fmtClock(ev.begin) + "–" + fmtClock(ev.end)
            text(c, whenTxt, pad + h * 0.06f, top + h * 0.2f, h * 0.075f, 0xFF8E8E93.toInt(), sansMed, w - pad * 2 - h * 0.06f)
            val sameDay = java.time.Instant.ofEpochMilli(ev.begin).atZone(java.time.ZoneId.systemDefault()).toLocalDate() == today
            if (!sameDay) text(c, "Tomorrow", w - pad, pad + h * 0.08f, h * 0.07f, 0xFF8E8E93.toInt(), sansMed, w * 0.4f, Paint.Align.RIGHT)
        }
        return b
    }
}
