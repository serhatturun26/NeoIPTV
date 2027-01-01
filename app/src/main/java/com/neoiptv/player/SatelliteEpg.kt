
package com.neoiptv.player

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A single time-aligned EPG for both catalogue and live playback.
 * Only the visible channel rows are fetched. OK always opens live TV,
 * not a fictitious recording of the selected programme.
 */
internal class SatelliteEpg(
    private val activity: AppCompatActivity,
    channels: List<Media>,
    initial: Media,
    private val theme: NeoTheme,
    private val load: suspend (Media) -> List<EpgProgram>,
    private val tune: (Media) -> Unit,
    private val closed: (AlertDialog) -> Unit
) {
    private val items = channels.filter { it.kind == Kind.LIVE }.distinctBy { it.id }
        .ifEmpty { listOf(initial) }
    private var selected = items.indexOfFirst { it.id == initial.id }.coerceAtLeast(0)
    private var first = selected
    private val halfHour = 30 * 60_000L
    private val openedAt = System.currentTimeMillis()
    private val origin = openedAt / halfHour * halfHour
    private var cursor = openedAt
    private var windowStart = origin
    private var span = 4 * halfHour
    private val cache = linkedMapOf<String, List<EpgProgram>>()
    private val errors = mutableSetOf<String>()
    private var fetch: Job? = null
    private var fetchingIds = emptySet<String>()
    private var refresh: Job? = null
    private lateinit var dialog: AlertDialog
    private lateinit var grid: GuideGrid
    private lateinit var details: TextView
    private lateinit var description: TextView
    private lateinit var dateLabel: TextView
    private val clock = SimpleDateFormat("HH:mm", Locale("tr", "TR"))
    private val day = SimpleDateFormat("d MMM EEE", Locale("tr", "TR"))
    private val muted = 0xFFABBCCD.toInt()
    private fun dp(n: Int) = (activity.resources.displayMetrics.density * n + .5f).toInt()
    private fun format(ms: Long) = clock.format(Date(ms))
    private fun text(value: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(activity).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }
    private fun col() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun box(color: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(7).toFloat()
        if (border != null) setStroke(dp(2), border)
    }
    private fun button(value: String, action: () -> Unit) = text(value, 13f, Color.WHITE, true).apply {
        gravity = Gravity.CENTER; isFocusable = true; isClickable = true
        minHeight = dp(40); setPadding(dp(6), 0, dp(6), 0)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), box(theme.accent, theme.highlight))
            addState(intArrayOf(android.R.attr.state_pressed), box(theme.accent))
            addState(intArrayOf(), box(theme.panel2))
        }
        setOnClickListener { action() }
    }
    private fun addButton(row: LinearLayout, value: String, action: () -> Unit) {
        row.addView(button(value, action), LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(5) })
    }

    fun show(): AlertDialog {
        val panel = col().apply {
            setBackgroundColor(theme.bg); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val header = row()
        header.addView(text("EPG", 23f, theme.highlight, true))
        dateLabel = text("", 13f, muted, true).apply { gravity = Gravity.CENTER; maxLines = 1 }
        header.addView(dateLabel, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(button("×") { dialog.dismiss() }.apply { contentDescription = "EPG kapat" },
            LinearLayout.LayoutParams(dp(44), dp(40)))
        panel.addView(header)
        val times = row()
        addButton(times, "‹ Saat") { moveWindow(-1) }
        addButton(times, "Şimdi") { windowStart = System.currentTimeMillis() / halfHour * halfHour; cursor = System.currentTimeMillis(); changed() }
        addButton(times, "Saat ›") { moveWindow(1) }
        panel.addView(times, LinearLayout.LayoutParams(-1, dp(42)))
        grid = GuideGrid()
        panel.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(5); bottomMargin = dp(5) })
        details = text("", 15f, Color.WHITE, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        description = text("", 12f, muted).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END }
        val info = col().apply {
            background = box(theme.panel); setPadding(dp(10), dp(7), dp(10), dp(7))
            addView(details); addView(description)
        }
        panel.addView(info, LinearLayout.LayoutParams(-1, -2))
        val controls = row()
        addButton(controls, "‹ Kanal") { select(-grid.rowCount) }
        addButton(controls, "Kanal ›") { select(grid.rowCount) }
        addButton(controls, "Canlı izle") { watch() }
        panel.addView(controls, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(5) })

        dialog = AlertDialog.Builder(activity).setView(panel).create()
        dialog.setOnDismissListener {
            fetch?.cancel(); refresh?.cancel(); closed(dialog)
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val metrics = activity.resources.displayMetrics
            setLayout((metrics.widthPixels * .97f).toInt(), (metrics.heightPixels * .90f).toInt())
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(.23f)
            decorView.systemUiVisibility = activity.window.decorView.systemUiVisibility
        }
        grid.requestFocus()
        changed()
        refresh = activity.lifecycleScope.launch {
            while (dialog.isShowing) {
                delay(30_000L)
                if (dialog.isShowing) { updateDetails(); grid.invalidate() }
            }
        }
        return dialog
    }

    private fun watch() {
        val media = items[selected]
        dialog.dismiss()
        tune(media)
    }
    private fun select(delta: Int) {
        selected = (selected + delta).coerceIn(0, items.lastIndex)
        changed()
    }
    private fun moveWindow(delta: Int) {
        val next = (windowStart + delta * span).coerceIn(origin - 2 * halfHour, origin + 44 * halfHour)
        cursor = (cursor + next - windowStart).coerceIn(next, next + span - 1)
        windowStart = next
        changed()
    }
    private fun moveTime(delta: Int) {
        val known = cache[items[selected].id].orEmpty()
        val program = programAt(items[selected], cursor)
        val adjacent = if (delta > 0) known.mapNotNull { it.startMs }.filter { it > cursor }.minOrNull()
            else known.mapNotNull { it.startMs }.filter { it < (program?.startMs ?: cursor) }.maxOrNull()
        cursor = (adjacent ?: (cursor + delta * halfHour)).coerceIn(origin - 2 * halfHour, origin + 48 * halfHour - 1)
        if (cursor < windowStart || cursor >= windowStart + span)
            windowStart = (cursor / halfHour * halfHour).coerceIn(origin - 2 * halfHour, origin + 48 * halfHour - span)
        changed()
    }
    private fun programAt(media: Media, moment: Long): EpgProgram? =
        cache[media.id].orEmpty().firstOrNull {
            val start = it.startMs; val end = it.endMs
            start != null && end != null && moment in start until end
        }

    private fun updateDetails() {
        val media = items[selected]
        val program = programAt(media, cursor)
        val known = cache[media.id]
        val now = System.currentTimeMillis()
        dateLabel.text = "${day.format(Date(windowStart))}  •  ${format(now)}"
        val range = if (program != null) "${format(program.startMs ?: cursor)} – ${format(program.endMs ?: cursor)}" else ""
        details.text = if (program != null) "${media.title}  •  ${program.title}" else media.title
        description.text = when {
            program != null -> listOf(range, if (program.isNow(now)) "Şimdi" else "",
                program.description).filter { it.isNotBlank() }.joinToString("  •  ")
            media.id in errors -> "Sağlayıcı EPG bilgisi alınamadı."
            known == null -> "Program bilgileri yükleniyor…"
            known.isEmpty() -> "Program bilgisi yok. M3U için liste yenilemesi gerekebilir."
            known.none { it.startMs != null && it.endMs != null } -> {
                val p = known.firstOrNull { it.providerNow } ?: known.first()
                "${p.title} • Sağlayıcı saat bilgisi vermedi."
            }
            else -> "Seçili saatte program bilgisi yok."
        }
        grid.contentDescription = "${selected + 1}. ${details.text}. ${description.text}. Canlı izlemek için OK."
    }
    private fun changed() {
        if (!::dialog.isInitialized || !dialog.isShowing || !::details.isInitialized) return
        val count = grid.rowCount
        first = first.coerceIn(0, (items.size - count).coerceAtLeast(0))
        if (selected < first) first = selected
        if (selected >= first + count) first = selected - count + 1
        updateDetails()
        grid.invalidate()
        val visible = items.drop(first).take(count)
        val missing = (listOf(items[selected]) + visible).distinctBy { it.id }
            .filter { it.id !in cache && it.id !in errors }
        if (missing.isEmpty()) return
        if (fetch?.isActive == true && missing.all { it.id in fetchingIds }) return
        fetch?.cancel()
        fetchingIds = missing.map { it.id }.toSet()
        fetch = activity.lifecycleScope.launch {
            delay(200L)
            for (item in missing) {
                try {
                    val result = load(item)
                    if (!dialog.isShowing) return@launch
                    cache[item.id] = result
                    while (cache.size > 70) cache.remove(cache.keys.first())
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { errors.add(item.id) }
                if (!dialog.isShowing) return@launch
                updateDetails(); grid.invalidate()
            }
        }
    }

    private inner class GuideGrid : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val titleHeight get() = dp(29).toFloat()
        private val channelWidth get() = (width * .29f).coerceAtMost(dp(230).toFloat())
        val rowCount: Int get() = ((height - titleHeight) / dp(44)).toInt().coerceIn(1, 10)
        private val rowHeight get() = ((height - titleHeight) / rowCount).coerceAtLeast(1f)
        private val timelineWidth get() = (width - channelWidth).coerceAtLeast(1f)
        init { isFocusable = true; isFocusableInTouchMode = true; isClickable = true }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            span = (if (w >= dp(800)) 6 else if (w >= dp(500)) 4 else 3) * halfHour
            cursor = cursor.coerceIn(windowStart, windowStart + span - 1)
            post { changed() }
        }
        private fun x(time: Long): Float = channelWidth + (time - windowStart).toDouble().div(span).toFloat() * timelineWidth
        private fun rect(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int) {
            if (r <= l || b <= t) return
            paint.style = Paint.Style.FILL; paint.color = color
            canvas.drawRoundRect(RectF(l, t, r, b), dp(4).toFloat(), dp(4).toFloat(), paint)
        }
        private fun write(canvas: Canvas, value: String, x: Float, y: Float, maxWidth: Float, size: Int, color: Int, bold: Boolean = false) {
            if (maxWidth <= dp(4)) return
            paint.style = Paint.Style.FILL; paint.color = color; paint.textSize = dp(size).toFloat()
            paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val cut = TextUtils.ellipsize(value, android.text.TextPaint(paint), maxWidth, TextUtils.TruncateAt.END).toString()
            canvas.drawText(cut, x, y - (paint.ascent() + paint.descent()) / 2f, paint)
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(theme.bg)
            rect(canvas, 0f, 0f, channelWidth - 2, titleHeight - 2, theme.panel2)
            write(canvas, "Kanallar", dp(7).toFloat(), titleHeight / 2, channelWidth - dp(14), 12, muted, true)
            var time = windowStart
            while (time < windowStart + span) {
                val l = x(time); val r = x(time + halfHour)
                rect(canvas, l + 1, 0f, r - 1, titleHeight - 2, theme.panel2)
                write(canvas, format(time), l + dp(4), titleHeight / 2, r - l - dp(8), 12, Color.WHITE, true)
                time += halfHour
            }
            val now = System.currentTimeMillis()
            for (index in first until minOf(first + rowCount, items.size)) {
                val media = items[index]; val top = titleHeight + (index - first) * rowHeight
                val bottom = top + rowHeight - dp(2)
                val focused = index == selected
                rect(canvas, 0f, top, channelWidth - dp(2), bottom, if (focused) theme.accent else theme.panel)
                write(canvas, "${index + 1}  ${media.title}", dp(7).toFloat(), (top + bottom) / 2,
                    channelWidth - dp(14), 12, Color.WHITE, focused)
                rect(canvas, channelWidth, top, width.toFloat(), bottom, theme.panel)
                val known = cache[media.id]
                val programs = known.orEmpty().filter { p ->
                    val a = p.startMs; val b = p.endMs
                    a != null && b != null && b > windowStart && a < windowStart + span && b > a
                }
                if (programs.isEmpty()) {
                    val msg = when { media.id in errors -> "EPG alınamadı"
                        known == null -> "Yükleniyor…"
                        else -> "Program bilgisi yok" }
                    write(canvas, msg, channelWidth + dp(8), (top + bottom) / 2, timelineWidth - dp(16), 12, muted)
                }
                for (p in programs) {
                    val a = p.startMs ?: continue; val b = p.endMs ?: continue
                    val left = x(a.coerceAtLeast(windowStart)) + 1
                    val right = x(b.coerceAtMost(windowStart + span)) - 1
                    val picked = focused && cursor in a until b
                    rect(canvas, left, top, right, bottom, if (picked) theme.accent else if (p.isNow(now)) 0xFF205253.toInt() else theme.panel2)
                    if (right - left > dp(12)) {
                        write(canvas, p.title, left + dp(5), (top + bottom) / 2, right - left - dp(10), 12, Color.WHITE, picked)
                    }
                }
                if (focused) {
                    paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2).toFloat(); paint.color = theme.highlight
                    val p = programAt(media, cursor)
                    val l = if (p != null) x((p.startMs ?: cursor).coerceAtLeast(windowStart)) else channelWidth
                    val r = if (p != null) x((p.endMs ?: cursor).coerceAtMost(windowStart+span)) else width.toFloat()
                    if (r-l > dp(2)) canvas.drawRoundRect(RectF(l+1, top+1, r-1, bottom-1), 4f, 4f, paint)
                    paint.style = Paint.Style.FILL
                }
            }
            if (now in windowStart until windowStart + span) {
                paint.color = theme.highlight; paint.strokeWidth = dp(2).toFloat()
                canvas.drawLine(x(now), 0f, x(now), height.toFloat(), paint)
            }
        }
        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> select(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> select(1)
                KeyEvent.KEYCODE_DPAD_LEFT -> moveTime(-1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> moveTime(1)
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> select(-rowCount)
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> select(rowCount)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (event.repeatCount == 0) watch()
                KeyEvent.KEYCODE_GUIDE -> if (event.repeatCount == 0) dialog.dismiss()
                KeyEvent.KEYCODE_INFO -> {
                    cursor = System.currentTimeMillis()
                    windowStart = cursor / halfHour * halfHour; changed()
                }
                else -> return super.onKeyDown(keyCode, event)
            }
            return true
        }
        private var downY = 0f
        private var downX = 0f
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_DOWN) {
                downY = event.y; downX = event.x; return true
            }
            if (event.action == MotionEvent.ACTION_UP) {
                requestFocus()
                val dy = event.y - downY; val dx = event.x - downX
                if (kotlin.math.abs(dy) > dp(44) && kotlin.math.abs(dy) > kotlin.math.abs(dx)) select(if (dy < 0) rowCount else -rowCount)
                else if (kotlin.math.abs(dx) > dp(44)) moveWindow(if (dx < 0) 1 else -1)
                else if (event.y >= titleHeight) {
                    selected = (first + ((event.y - titleHeight) / rowHeight).toInt()).coerceIn(0, items.lastIndex)
                    if (event.x >= channelWidth) cursor = windowStart + ((event.x - channelWidth) / timelineWidth * span).toLong().coerceIn(0L, span - 1)
                    performClick(); changed()
                }
                return true
            }
            return true
        }
        override fun performClick(): Boolean { super.performClick(); return true }
    }
}
