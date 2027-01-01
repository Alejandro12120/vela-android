package io.github.alejandro12120.vela.terminal

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.Typeface
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import android.util.TypedValue
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.TerminalCursorShape
import kotlin.math.ceil
import kotlin.math.floor

/** Canvas display lists are rebuilt only for damaged rows or changed cell metrics. */
internal class TerminalSurface(context: Context, private val holder: TerminalHolder) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fonts = arrayOf(Typeface.MONOSPACE, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD),
        Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC), Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC))
    private var pictures = emptyArray<Picture?>()
    private var sources = emptyArray<CachedRow?>()
    private var cellWidth = 1f
    private var cellHeight = 1f
    private var baseline = 1f
    private var fontPixels = 0f
    private var backgroundColor = 0
    private var foregroundColor = 0
    private var selectionBackground = 0
    private var selectionForeground = 0
    private var cursorOn = true
    private var dragRemainder = 0f
    private val scroller = OverScroller(context)
    private var flingPosition = 0
    private var scaling = false
    private var longPressing = false
    private var shownTab: TerminalTab? = null
    private val underlinePath = Path()
    private val dotted = DashPathEffect(floatArrayOf(1f, 3f), 0f)
    private val dashed = DashPathEffect(floatArrayOf(4f, 3f), 0f)
    var onTap: () -> Unit = {}
    private val changed: () -> Unit = {
        if (shownTab !== holder.activeTab) {
            // A drag or fling must not carry over to another shell.
            shownTab = holder.activeTab
            scroller.forceFinished(true)
            dragRemainder = 0f
            longPressing = false
        }
        if (holder.frame?.bell == true) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
    }
    private val blink = object : Runnable {
        override fun run() {
            if (holder.frame?.cursor?.blinking == true) { cursorOn = !cursorOn; invalidate() }
            else cursorOn = true
            postDelayed(this, 500)
        }
    }
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean { scaling = true; scroller.forceFinished(true); return true }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            holder.zoom(holder.fontSp * detector.scaleFactor)
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean { scroller.forceFinished(true); dragRemainder = 0f; return true }
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            if (holder.selecting) holder.clearSelection() else performClick()
            return true
        }
        override fun onLongPress(event: MotionEvent) {
            if (scaling || !holder.startSelection(cellAt(event))) return
            // GestureDetector reports no scrolling after a long press; onTouchEvent follows the drag.
            longPressing = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        override fun onScroll(first: MotionEvent?, current: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            when {
                scaling || current.pointerCount > 1 && holder.selecting -> Unit
                holder.selecting -> holder.extendSelection(cellAt(current))
                else -> scrollPixels(-distanceY)
            }
            return true
        }
        override fun onFling(first: MotionEvent?, current: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (!scaling && !holder.selecting) {
                flingPosition = 0
                scroller.fling(0, 0, 0, velocityY.toInt(), 0, 0, -1_000_000, 1_000_000)
                postInvalidateOnAnimation()
            }
            return true
        }
    })

    init {
        contentDescription = context.getString(R.string.terminal_surface)
        isFocusable = false // Stable Compose focus and text-input session own keyboard input.
        isClickable = true
    }

    fun configure(fontSp: Float, foreground: Int, background: Int, selectionForeground: Int, selectionBackground: Int,
        left: Int, top: Int, right: Int) {
        val pixels = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSp, resources.displayMetrics)
        if (fontPixels != pixels || foregroundColor != foreground || backgroundColor != background ||
            this.selectionForeground != selectionForeground || this.selectionBackground != selectionBackground) {
            fontPixels = pixels
            foregroundColor = foreground
            backgroundColor = background
            this.selectionForeground = selectionForeground
            this.selectionBackground = selectionBackground
            paint.typeface = fonts[0]
            paint.textSize = pixels
            cellWidth = paint.measureText("M").coerceAtLeast(1f)
            val metrics = paint.fontMetrics
            cellHeight = ceil(metrics.descent - metrics.ascent + metrics.leading).coerceAtLeast(1f)
            baseline = -metrics.ascent
            sources = emptyArray()
            invalidate()
        }
        setPadding(left, top, right, 0)
        reportSize()
    }

    private fun reportSize() {
        if (width > paddingLeft + paddingRight && height > paddingTop) {
            holder.resize(terminalSize(width, height, paddingLeft + paddingRight, paddingTop, cellWidth, cellHeight))
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        reportSize()
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        holder.attach(changed)
        post(blink)
    }
    override fun onDetachedFromWindow() {
        holder.listeners.remove(changed)
        removeCallbacks(blink)
        scroller.forceFinished(true)
        super.onDetachedFromWindow()
    }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        // Expose the visible snapshot on request, without announcing every output byte.
        info.contentDescription = null
        info.text = holder.cache.rows.joinToString("\n") { it?.source?.text.orEmpty() }
        info.hintText = context.getString(R.string.terminal_surface)
        info.isScrollable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
    }
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> holder.scroll((holder.frame?.screenRows?.toInt() ?: 1).coerceAtLeast(1))
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> holder.scroll(-(holder.frame?.screenRows?.toInt() ?: 1).coerceAtLeast(1))
            else -> return super.performAccessibilityAction(action, arguments)
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); onTap(); return true }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { scaling = false; longPressing = false }
            MotionEvent.ACTION_MOVE -> if (longPressing && !scaling && event.pointerCount == 1) {
                holder.extendSelection(cellAt(event))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> longPressing = false
        }
        scale.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }
    private fun cellAt(event: MotionEvent) = terminalCell(event.x, event.y, paddingLeft, paddingTop,
        cellWidth, cellHeight, holder.cache.columns, holder.cache.rows.size)
    private fun scrollPixels(pixels: Float) {
        dragRemainder += pixels / cellHeight
        val lines = dragRemainder.toInt()
        if (lines != 0) { holder.scroll(lines); dragRemainder -= lines }
    }
    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollPixels((scroller.currY - flingPosition).toFloat())
            flingPosition = scroller.currY
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        // AndroidView does not clip its child: an unclipped fill would cover the bar above.
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(backgroundColor)
        val rows = holder.cache.rows
        if (sources.size != rows.size) { sources = arrayOfNulls(rows.size); pictures = arrayOfNulls(rows.size) }
        val save = canvas.save()
        canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height)
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        for (index in rows.indices) {
            val row = rows[index] ?: continue
            if (sources[index] !== row) {
                val picture = Picture()
                val recording = picture.beginRecording(ceil(holder.cache.columns * cellWidth).toInt().coerceAtLeast(1), ceil(cellHeight).toInt())
                drawRow(recording, row)
                picture.endRecording()
                pictures[index] = picture
                sources[index] = row
            }
            val rowSave = canvas.save()
            canvas.translate(0f, index * cellHeight)
            pictures[index]?.let(canvas::drawPicture)
            canvas.restoreToCount(rowSave)
        }
        holder.frame?.cursor?.let { cursor ->
            if (cursor.visible && (!cursor.blinking || cursorOn) && cursor.shape != TerminalCursorShape.HIDDEN) {
                val x = cursor.column.toInt() * cellWidth
                val y = cursor.row * cellHeight
                paint.color = opaque(cursor.color)
                paint.style = Paint.Style.FILL
                when (cursor.shape) {
                    TerminalCursorShape.BEAM -> canvas.drawRect(x, y, x + maxOf(1f, cellWidth / 6), y + cellHeight, paint)
                    TerminalCursorShape.UNDERLINE -> canvas.drawRect(x, y + cellHeight - 2, x + cellWidth, y + cellHeight, paint)
                    TerminalCursorShape.HOLLOW_BLOCK -> {
                        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1f
                        canvas.drawRect(x + 0.5f, y + 0.5f, x + cellWidth - 0.5f, y + cellHeight - 0.5f, paint)
                    }
                    else -> { paint.alpha = 150; canvas.drawRect(x, y, x + cellWidth, y + cellHeight, paint); paint.alpha = 255 }
                }
                paint.style = Paint.Style.FILL
            }
        }
        canvas.restoreToCount(save)
    }

    private fun drawRow(canvas: Canvas, row: CachedRow) {
        // Picture dimensions are not a playback clip. drawColor here would erase earlier rows.
        // The view clears once; full-width run rectangles paint only this row's backgrounds.
        // Paint every background before glyphs: a wide spacer must never erase half a CJK glyph.
        for (run in row.source.runs) {
            paint.style = Paint.Style.FILL
            paint.color = when {
                run.selected -> selectionBackground
                run.flags.toInt() and 1 != 0 -> opaque(run.foreground)
                else -> opaque(run.background)
            }
            canvas.drawRect(run.column.toInt() * cellWidth, 0f,
                (run.column.toInt() + run.columns.toInt()) * cellWidth, cellHeight, paint)
        }
        for (index in row.source.runs.indices) {
            val run = row.source.runs[index]
            val flags = run.flags.toInt()
            val inverse = flags and 1 != 0
            // The Material container pair stays legible whatever colors the server chose.
            val fg = if (run.selected) selectionForeground else opaque(if (inverse) run.background else run.foreground)
            val x = run.column.toInt() * cellWidth
            val end = x + run.columns.toInt() * cellWidth
            paint.style = Paint.Style.FILL
            if (flags and 0x100 != 0) continue
            paint.color = fg
            if (flags and 0x80 != 0 && !run.selected) paint.alpha = 150
            paint.textSize = fontPixels
            paint.typeface = fonts[(if (flags and 2 != 0) 1 else 0) + (if (flags and 4 != 0) 2 else 0)]
            val text = row.texts[index]
            if (text.isNotEmpty()) canvas.drawText(text, x, baseline, paint)
            paint.alpha = 255
            paint.color = if (run.selected) selectionForeground else opaque(run.underlineColor)
            paint.strokeWidth = maxOf(1f, cellHeight / 20)
            val underline = baseline + 1f
            if (flags and (8 or 0x800 or 0x1000 or 0x2000 or 0x4000) != 0) {
                paint.pathEffect = when {
                    flags and 0x2000 != 0 -> dotted
                    flags and 0x4000 != 0 -> dashed
                    else -> null
                }
                if (flags and 0x1000 != 0) {
                    underlinePath.reset()
                    underlinePath.moveTo(x, underline)
                    var at = x
                    while (at < end) { at = minOf(end, at + 2f); underlinePath.lineTo(at, underline + if (floor((at - x) / 2).toInt() % 2 == 0) 1f else -1f) }
                    paint.style = Paint.Style.STROKE
                    canvas.drawPath(underlinePath, paint)
                    paint.style = Paint.Style.FILL
                } else canvas.drawLine(x, underline, end, underline, paint)
                if (flags and 0x800 != 0) canvas.drawLine(x, underline + 2, end, underline + 2, paint)
                paint.pathEffect = null
            }
            if (flags and 0x200 != 0) { paint.color = fg; canvas.drawLine(x, baseline * 0.6f, end, baseline * 0.6f, paint) }
        }
    }
}

private fun opaque(rgb: UInt): Int = rgb.toInt() or (0xff shl 24)
