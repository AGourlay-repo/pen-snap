package com.andrew.pensnap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

internal class PdfMarkupView(context: Context) : View(context) {
    var canStart: () -> Boolean = { false }
    var maxPoints: () -> Int = { 0 }
    var commit: (List<Float>) -> Unit = {}
    private var bitmap: Bitmap? = null
    private var strokes: List<PdfProtocol.Stroke> = emptyList()
    private val bounds = RectF()
    private var pointer = -1
    private var limit = 0
    private val active = ArrayList<Float>()
    private val paper = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFC21F30.toInt()
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    init { contentDescription = "PDF markup canvas" }

    fun display(page: Bitmap) {
        bitmap = page
        resizePage()
        invalidate()
    }

    fun clearPage() {
        // A previous hardware display list may still reference this bitmap.
        // Drop our reference and let Android release it after rendering.
        bitmap = null
        pointer = -1
        active.clear()
        parent?.requestDisallowInterceptTouchEvent(false)
        bounds.setEmpty()
        invalidate()
    }

    fun showInk(strokes: List<PdfProtocol.Stroke>) { this.strokes = strokes; invalidate() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resizePage()
    }

    private fun resizePage() {
        val page = bitmap ?: return
        val scale = minOf(width.toFloat() / page.width, height.toFloat() / page.height)
        val paperWidth = page.width * scale
        val paperHeight = page.height * scale
        val x = (width - paperWidth) / 2
        val y = (height - paperHeight) / 2
        bounds.set(x, y, x + paperWidth, y + paperHeight)
    }

    override fun onDraw(canvas: Canvas) {
        val page = bitmap ?: return
        canvas.drawBitmap(page, null, bounds, paper)
        val checkpoint = canvas.save()
        canvas.clipRect(bounds)
        pen.strokeWidth = maxOf(resources.displayMetrics.density * 1.25f, minOf(bounds.width(), bounds.height()) / 230)
        strokes.forEach { drawStroke(canvas, it.points) }
        drawStroke(canvas, active)
        canvas.restoreToCount(checkpoint)
    }

    private fun drawStroke(canvas: Canvas, points: List<Float>) {
        if (points.isEmpty()) return
        fun x(i: Int) = bounds.left + bounds.width() * points[i]
        fun y(i: Int) = bounds.top + bounds.height() * points[i + 1]
        if (points.size == 2) {
            canvas.drawPoint(x(0), y(0), pen)
            return
        }
        val path = Path()
        path.moveTo(x(0), y(0))
        for (i in 2 until points.size step 2) path.lineTo(x(i), y(i))
        canvas.drawPath(path, pen)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!canStart() || !bounds.contains(event.x, event.y)) return false
                pointer = event.getPointerId(0)
                limit = maxPoints()
                active.clear()
                add(event.x, event.y)
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index < 0) return pointer >= 0
                for (past in 0 until event.historySize) add(event.getHistoricalX(index, past), event.getHistoricalY(index, past))
                add(event.getX(index), event.getY(index))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val index = event.actionIndex
                if (pointer != event.getPointerId(index)) return pointer >= 0
                add(event.getX(index), event.getY(index))
                val points = active.toList()
                endStroke()
                if (points.isNotEmpty()) commit(points)
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> endStroke()
        }
        invalidate()
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private fun endStroke() {
        pointer = -1
        active.clear()
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun add(x: Float, y: Float) {
        if (active.size / 2 >= limit || bounds.isEmpty) return
        val px = ((x - bounds.left) / bounds.width()).coerceIn(0f, 1f)
        val py = ((y - bounds.top) / bounds.height()).coerceIn(0f, 1f)
        if (active.size >= 2 && px == active[active.size - 2] && py == active.last()) return
        active.add(px)
        active.add(py)
    }
}
