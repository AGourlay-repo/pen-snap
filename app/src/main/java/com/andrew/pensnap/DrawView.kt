package com.andrew.pensnap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max

enum class Tool { PEN, HIGHLIGHT, TEXT, ERASE }

class DrawView(ctx: Context, private val base: Bitmap) : View(ctx) {

    sealed class Item {
        class Stroke(val path: Path, val paint: Paint) : Item()
        class Text(var text: String, var x: Float, var y: Float, val paint: Paint) : Item()
    }

    val items = mutableListOf<Item>()
    var tool = Tool.PEN
    var color = Color.RED
    var sizeLevel = 1 // 0 small, 1 medium, 2 large
    /** Ask the activity for text. existing == null means new text at (x, y). */
    var onTextRequest: ((x: Float, y: Float, existing: Item.Text?) -> Unit)? = null

    private val toImage = Matrix()
    private val toView = Matrix()
    private val fit = Matrix()      // image fitted to the view
    private val zoom = Matrix()     // pinch zoom/pan on top of that
    private var pinching = false
    private var pinchDist = 0f
    private var pinchX = 0f; private var pinchY = 0f
    private var stylusSeen = false
    private var current: Item.Stroke? = null
    private var lastX = 0f; private var lastY = 0f
    private var dragText: Item.Text? = null
    private var dragMoved = false
    private var downX = 0f; private var downY = 0f
    private var erasing = false
    private val imgUnit get() = max(base.width, base.height) / 1000f

    /** How far the view is zoomed in (1 = fitted to the screen). */
    private fun zoomScale(): Float { val v = FloatArray(9); zoom.getValues(v); return max(1f, v[Matrix.MSCALE_X]) }

    /** Pen width in picture pixels. Divided by the zoom so the pen looks the same size on screen
     *  however far you zoom in, which lets you draw finer detail when zoomed. */
    private fun strokeWidth(): Float {
        val w = floatArrayOf(3f, 6f, 12f)[sizeLevel] * imgUnit / zoomScale()
        return if (tool == Tool.HIGHLIGHT) w * 4f else w
    }
    fun textSize(): Float = floatArrayOf(22f, 34f, 52f)[sizeLevel] * imgUnit

    fun newTextPaint(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = this@DrawView.color
        textSize = textSize()
        isFakeBoldText = true
        setShadowLayer(textSize() / 10f, 0f, 0f, if (Color.luminance(this@DrawView.color) > 0.5f) Color.BLACK else Color.WHITE)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val s = minOf(w.toFloat() / base.width, h.toFloat() / base.height)
        val dx = (w - base.width * s) / 2f
        val dy = (h - base.height * s) / 2f
        fit.reset(); fit.postScale(s, s); fit.postTranslate(dx, dy)
        zoom.reset()
        updateMatrix()
    }

    private fun updateMatrix() {
        toView.set(fit); toView.postConcat(zoom)
        toView.invert(toImage)
    }

    fun zoomed(): Boolean = zoomScale() > 1.01f
    fun resetZoom() { zoom.reset(); updateMatrix(); invalidate() }

    /** Keep zoom between 1x and 8x and stop the picture sliding off screen. */
    private fun clampZoom() {
        val v = FloatArray(9); zoom.getValues(v)
        val sc = v[Matrix.MSCALE_X]
        if (sc < 1f) { zoom.reset(); return }
        if (sc > 8f) { zoom.postScale(8f / sc, 8f / sc, width / 2f, height / 2f) }
        val r = RectF(0f, 0f, base.width.toFloat(), base.height.toFloat())
        fit.mapRect(r); zoom.mapRect(r)
        var dx = 0f; var dy = 0f
        if (r.width() <= width) dx = width / 2f - r.centerX()
        else if (r.left > 0) dx = -r.left else if (r.right < width) dx = width - r.right
        if (r.height() <= height) dy = height / 2f - r.centerY()
        else if (r.top > 0) dy = -r.top else if (r.bottom < height) dy = height - r.bottom
        zoom.postTranslate(dx, dy)
    }

    private fun pinchStart(e: MotionEvent) {
        pinching = true
        // Drop a stroke that the first finger had just started.
        current?.let { items.remove(it) }; current = null
        dragText = null
        pinchDist = dist(e); pinchX = midX(e); pinchY = midY(e)
        invalidate()
    }

    private fun pinchMove(e: MotionEvent) {
        if (e.pointerCount < 2) return
        val d = dist(e); val mx = midX(e); val my = midY(e)
        if (pinchDist > 10f && d > 10f) zoom.postScale(d / pinchDist, d / pinchDist, mx, my)
        zoom.postTranslate(mx - pinchX, my - pinchY)
        pinchDist = d; pinchX = mx; pinchY = my
        clampZoom(); updateMatrix(); invalidate()
    }

    private fun dist(e: MotionEvent) = kotlin.math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    private fun midX(e: MotionEvent) = (e.getX(0) + e.getX(1)) / 2f
    private fun midY(e: MotionEvent) = (e.getY(0) + e.getY(1)) / 2f

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFF202020.toInt())
        canvas.save()
        canvas.concat(toView)
        drawContent(canvas)
        canvas.restore()
    }

    private fun drawContent(c: Canvas) {
        c.drawBitmap(base, 0f, 0f, null)
        for (it in items) when (it) {
            is Item.Stroke -> c.drawPath(it.path, it.paint)
            is Item.Text -> drawText(c, it)
        }
    }

    private fun drawText(c: Canvas, t: Item.Text) {
        var y = t.y
        for (line in t.text.split('\n')) {
            c.drawText(line, t.x, y, t.paint)
            y += t.paint.textSize * 1.2f
        }
    }

    private fun textBounds(t: Item.Text): RectF {
        val lines = t.text.split('\n')
        val w = lines.maxOf { t.paint.measureText(it) }
        val top = t.y - t.paint.textSize
        return RectF(t.x, top, t.x + w, top + t.paint.textSize * 1.2f * lines.size).apply {
            inset(-t.paint.textSize / 2, -t.paint.textSize / 2)
        }
    }

    fun render(): Bitmap {
        val out = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        drawContent(Canvas(out))
        return out
    }

    fun undo() { if (items.isNotEmpty()) { items.removeAt(items.size - 1); invalidate() } }

    private fun mapToImage(x: Float, y: Float): FloatArray = floatArrayOf(x, y).also { toImage.mapPoints(it) }

    private fun eraseAt(x: Float, y: Float) {
        val r = 10f * imgUnit / zoomScale()
        val hit = items.lastOrNull {
            when (it) {
                is Item.Text -> textBounds(it).contains(x, y)
                is Item.Stroke -> {
                    val b = RectF(); it.path.computeBounds(b, true)
                    b.inset(-r - it.paint.strokeWidth, -r - it.paint.strokeWidth)
                    b.contains(x, y)
                }
            }
        }
        if (hit != null) { items.remove(hit); invalidate() }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val type = e.getToolType(0)
        val isStylus = type == MotionEvent.TOOL_TYPE_STYLUS || type == MotionEvent.TOOL_TYPE_ERASER
        if (isStylus) stylusSeen = true

        // Two fingers = pinch to zoom and move around. Lasts until every finger is lifted.
        if (!isStylus) {
            if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 2) { pinchStart(e); return true }
            if (pinching) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> pinchMove(e)
                    MotionEvent.ACTION_POINTER_UP -> if (e.pointerCount <= 2) { /* wait for the last finger */ }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pinching = false
                }
                return true
            }
        }
        // Once the pen has been used, a single finger/palm doesn't draw, so resting a hand doesn't scribble.
        if (stylusSeen && !isStylus) return true
        if (e.pointerCount > 1) return true

        val p = mapToImage(e.x, e.y)
        val x = p[0]; val y = p[1]

        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            erasing = type == MotionEvent.TOOL_TYPE_ERASER ||
                (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        }
        if (tool == Tool.ERASE) erasing = true
        if (erasing) {
            if (e.actionMasked != MotionEvent.ACTION_UP) eraseAt(x, y)
            return true
        }

        if (tool == Tool.TEXT) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; dragMoved = false; lastX = x; lastY = y
                    dragText = items.filterIsInstance<Item.Text>().lastOrNull { textBounds(it).contains(x, y) }
                }
                MotionEvent.ACTION_MOVE -> {
                    val t = dragText
                    if (t != null && (dragMoved || abs(e.x - downX) + abs(e.y - downY) > 12)) {
                        dragMoved = true
                        t.x += x - lastX; t.y += y - lastY
                        lastX = x; lastY = y
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragMoved) onTextRequest?.invoke(x, y, dragText)
                    dragText = null
                }
            }
            return true
        }

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    strokeWidth = strokeWidth()
                    color = this@DrawView.color
                    if (tool == Tool.HIGHLIGHT) { alpha = 90; strokeCap = Paint.Cap.SQUARE }
                }
                val path = Path().apply { moveTo(x, y); lineTo(x + 0.1f, y + 0.1f) }
                current = Item.Stroke(path, paint).also { items.add(it) }
                lastX = x; lastY = y
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val path = current?.path ?: return true
                for (i in 0 until e.historySize) {
                    val hp = mapToImage(e.getHistoricalX(i), e.getHistoricalY(i))
                    path.quadTo(lastX, lastY, (lastX + hp[0]) / 2, (lastY + hp[1]) / 2)
                    lastX = hp[0]; lastY = hp[1]
                }
                path.quadTo(lastX, lastY, (lastX + x) / 2, (lastY + y) / 2)
                lastX = x; lastY = y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                current?.path?.lineTo(x, y)
                current = null
                invalidate()
            }
        }
        return true
    }
}
