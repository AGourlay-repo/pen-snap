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
    internal var pdfPointBudget: (() -> Int)? = null
    internal var canAddText: (() -> Boolean)? = null
    internal var onItemsChanged: (() -> Unit)? = null
    internal var editingEnabled = true
    private var pointLimit = 0

    sealed class Item {
        class Stroke(val path: Path, val paint: Paint, val samples: MutableList<Float>? = null) : Item()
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
    private var textGesture = false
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

    internal fun fitWidth() {
        val frame = RectF(0f, 0f, base.width.toFloat(), base.height.toFloat())
        fit.mapRect(frame)
        if (frame.width() <= 0f || width <= 0) return
        val scale = (width / frame.width()).coerceIn(1f, 8f)
        zoom.setScale(scale, scale, width / 2f, frame.top)
        zoom.postTranslate(0f, -frame.top)
        clampZoom()
        updateMatrix()
        invalidate()
    }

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
        if (dragText != null && dragMoved) notifyChange()
        dragText = null
        textGesture = false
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
        val checkpoint = c.save()
        if (pdfPointBudget != null) c.clipRect(0f, 0f, base.width.toFloat(), base.height.toFloat())
        for (it in items) when (it) {
            is Item.Stroke -> c.drawPath(it.path, it.paint)
            is Item.Text -> drawText(c, it)
        }
        c.restoreToCount(checkpoint)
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

    fun undo() {
        if (editingEnabled && items.isNotEmpty()) {
            items.removeAt(items.size - 1)
            notifyChange()
        }
    }

    internal fun putText(text: String, x: Float, y: Float, existing: Item.Text?) {
        if (!editingEnabled || existing != null && existing !in items) return
        val valid = if (pdfPointBudget == null) text else text.filter { !it.isISOControl() || it == '\n' || it == '\t' }
        if (existing != null) {
            if (valid.isEmpty()) items.remove(existing) else existing.text = valid
        } else if (valid.isNotBlank() && canAddText?.invoke() != false) {
            items.add(Item.Text(valid, x, y, newTextPaint()))
        } else return
        notifyChange()
    }

    internal fun markup(page: Int): List<PdfProtocol.Mark> = items.mapNotNull { item ->
        when (item) {
            is Item.Stroke -> item.samples?.let { samples ->
                PdfProtocol.Mark.Stroke(page, samples.toList(), item.paint.color and 0xFFFFFF,
                    (item.paint.strokeWidth / (imgUnit * 1000)).coerceIn(.0001f, 0.08f), item.paint.alpha)
            }
            is Item.Text -> PdfProtocol.Mark.Label(page, normalizedX(item.x), normalizedY(item.y), item.text,
                item.paint.color and 0xFFFFFF, item.paint.textSize / (imgUnit * 1000))
        }
    }

    internal fun restoreMarkup(marks: List<PdfProtocol.Mark>) {
        items.clear()
        for (mark in marks) when (mark) {
            is PdfProtocol.Mark.Stroke -> {
                val points = mark.points
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = if (mark.alpha == 255) Paint.Cap.ROUND else Paint.Cap.SQUARE
                    color = mark.rgb or 0xFF000000.toInt()
                    alpha = mark.alpha
                    strokeWidth = (mark.width ?: .004f) * imgUnit * 1000
                }
                val path = Path().apply {
                    var x = points[0] * base.width
                    var y = points[1] * base.height
                    moveTo(x, y)
                    lineTo(x + 0.1f, y + 0.1f)
                    for (index in 2 until points.size step 2) {
                        val nextX = points[index] * base.width
                        val nextY = points[index + 1] * base.height
                        quadTo(x, y, (x + nextX) / 2, (y + nextY) / 2)
                        x = nextX
                        y = nextY
                    }
                    lineTo(x, y)
                }
                items.add(Item.Stroke(path, paint, points.toMutableList()))
            }
            is PdfProtocol.Mark.Label -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = mark.rgb or 0xFF000000.toInt()
                    textSize = mark.size * imgUnit * 1000
                    isFakeBoldText = true
                    setShadowLayer(textSize / 10f, 0f, 0f, if (Color.luminance(color) > 0.5f) Color.BLACK else Color.WHITE)
                }
                items.add(Item.Text(mark.text, mark.x * base.width, mark.y * base.height, paint))
            }
        }
        invalidate()
    }

    private fun normalizedX(x: Float) = (x / base.width).coerceIn(0f, 1f)
    private fun normalizedY(y: Float) = (y / base.height).coerceIn(0f, 1f)

    private fun notifyChange() {
        invalidate()
        onItemsChanged?.invoke()
    }

    private fun sample(stroke: Item.Stroke, x: Float, y: Float): Boolean {
        val samples = stroke.samples ?: return true
        if (samples.size / 2 >= pointLimit) return false
        val nx = normalizedX(x)
        val ny = normalizedY(y)
        if (samples.size >= 2 && nx == samples[samples.size - 2] && ny == samples.last()) return false
        samples.add(nx)
        samples.add(ny)
        return true
    }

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
        if (hit != null) { items.remove(hit); notifyChange() }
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
        if (e.pointerCount > 1 || !editingEnabled) return true

        val p = mapToImage(e.x, e.y)
        val pdf = pdfPointBudget != null
        val onPage = p[0] in 0f..base.width.toFloat() && p[1] in 0f..base.height.toFloat()
        if (pdf && e.actionMasked == MotionEvent.ACTION_DOWN && !onPage) return true
        val x = if (pdf) normalizedX(p[0]) * base.width else p[0]
        val y = if (pdf) normalizedY(p[1]) * base.height else p[1]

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
                    textGesture = true
                    downX = e.x; downY = e.y; dragMoved = false; lastX = x; lastY = y
                    dragText = items.filterIsInstance<Item.Text>().lastOrNull { textBounds(it).contains(x, y) }
                }
                MotionEvent.ACTION_MOVE -> {
                    val t = dragText
                    if (t != null && (dragMoved || abs(e.x - downX) + abs(e.y - downY) > 12)) {
                        dragMoved = true
                        t.x += x - lastX; t.y += y - lastY
                        if (pdf) { t.x = normalizedX(t.x) * base.width; t.y = normalizedY(t.y) * base.height }
                        lastX = x; lastY = y
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMoved) notifyChange()
                    else if (textGesture && e.actionMasked == MotionEvent.ACTION_UP) onTextRequest?.invoke(x, y, dragText)
                    dragText = null
                    textGesture = false
                }
            }
            return true
        }

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointLimit = pdfPointBudget?.invoke()?.coerceAtMost(PdfProtocol.MAX_STROKE_POINTS) ?: 0
                if (pdf && pointLimit <= 0) return true
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    strokeWidth = strokeWidth()
                    color = this@DrawView.color
                    if (tool == Tool.HIGHLIGHT) { alpha = 90; strokeCap = Paint.Cap.SQUARE }
                }
                val path = Path().apply { moveTo(x, y); lineTo(x + 0.1f, y + 0.1f) }
                current = Item.Stroke(path, paint, if (pdf) ArrayList() else null).also {
                    sample(it, x, y)
                    items.add(it)
                }
                lastX = x; lastY = y
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val stroke = current ?: return true
                fun advance(rawX: Float, rawY: Float) {
                    if (!sample(stroke, rawX, rawY)) return
                    val nextX = if (pdf) normalizedX(rawX) * base.width else rawX
                    val nextY = if (pdf) normalizedY(rawY) * base.height else rawY
                    stroke.path.quadTo(lastX, lastY, (lastX + nextX) / 2, (lastY + nextY) / 2)
                    lastX = nextX
                    lastY = nextY
                }
                for (i in 0 until e.historySize) {
                    val point = mapToImage(e.getHistoricalX(i), e.getHistoricalY(i))
                    advance(point[0], point[1])
                }
                advance(x, y)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val stroke = current ?: return true
                if (pdf && e.actionMasked == MotionEvent.ACTION_CANCEL) {
                    items.remove(stroke)
                } else {
                    if (sample(stroke, x, y)) stroke.path.lineTo(x, y)
                    else stroke.path.lineTo(lastX, lastY)
                }
                current = null
                notifyChange()
            }
        }
        return true
    }
}
