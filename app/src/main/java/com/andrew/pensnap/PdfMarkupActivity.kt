package com.andrew.pensnap

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import java.util.concurrent.Executors

class PdfMarkupActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var inbox: PdfInbox
    private var job: PdfInbox.Job? = null
    private var page = 0
    private var generation = 0
    private var sending = false
    private var changed = false
    private val marksByPage = mutableMapOf<Int, List<PdfProtocol.Mark>>()
    private var tool = Tool.PEN
    private var color = Color.RED
    private var sizeLevel = 1
    private var draw: DrawView? = null
    private lateinit var surface: FrameLayout
    private lateinit var toolbar: MarkupToolbar
    private lateinit var documentName: TextView
    private lateinit var count: TextView
    private lateinit var message: TextView
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var send: Button
    private lateinit var fitWidth: Button
    private val autosave = Runnable { saveDraft(false) }
    private val checkDelivery = object : Runnable {
        override fun run() {
            val active = job
            if (active != null) {
                val fresh = inbox.job(active.meta.id)
                if (fresh == null) {
                    job = null
                    clearPage()
                    message.text = "This PDF is no longer on the tablet."
                    refresh()
                } else if (fresh.phase != active.phase) {
                    job = fresh
                    message.text = phaseMessage()
                    refresh()
                }
            }
            main.postDelayed(this, 1_500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        inbox = PdfInbox.get(this)
        buildView()
        load(intent, savedInstanceState?.getInt("page") ?: 0)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getStringExtra(PdfInbox.EXTRA_ID) != job?.meta?.id) {
            saveDraft(false)
            load(intent, 0)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("page", page)
    }

    override fun onResume() {
        super.onResume()
        BubbleService.instance?.editorOpened()
        main.post(checkDelivery)
    }

    override fun onPause() {
        super.onPause()
        BubbleService.instance?.editorClosed()
        main.removeCallbacks(checkDelivery)
        main.removeCallbacks(autosave)
        saveDraft(false)
    }

    override fun onDestroy() {
        ++generation
        main.removeCallbacksAndMessages(null)
        clearPage()
        worker.shutdown()
        super.onDestroy()
    }

    private fun buildView() {
        val padding = markupDp(9)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MarkupToolbar.CANVAS)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            @Suppress("DEPRECATION")
            view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padding, padding, padding, 0)
            setBackgroundColor(MarkupToolbar.CHROME)
        }
        documentName = TextView(this).apply {
            text = "PDF from PinShot"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(Color.WHITE)
            setPadding(padding, 0, padding, 0)
        }
        header.addView(markupButton("✕  Close") { finish() })
        header.addView(documentName, LinearLayout.LayoutParams(0, -2, 1f))
        send = markupButton("Send Back to Mac", MarkupToolbar.ACCENT) {
            if (canEdit() && marksByPage.isNotEmpty()) saveDraft(true)
        }
        header.addView(send)
        root.addView(header)
        toolbar = MarkupToolbar(this, showHistoryControls = false, editor = { draw })
        root.addView(toolbar)
        surface = FrameLayout(this)
        root.addView(surface, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, padding / 2)
            setBackgroundColor(MarkupToolbar.CHROME)
        }
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        previous = markupButton("‹  Previous") { if (page > 0) showPage(page - 1) }
        next = markupButton("Next  ›") { if (page + 1 < (job?.meta?.pages ?: 0)) showPage(page + 1) }
        count = TextView(this).apply { gravity = Gravity.CENTER; textSize = 14f; setTextColor(Color.WHITE) }
        fitWidth = markupButton("Fit Width") { draw?.fitWidth() }
        toolbar.fit.text = "Fit Page"
        controls.addView(previous)
        controls.addView(toolbar.fit)
        controls.addView(fitWidth)
        controls.addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        controls.addView(toolbar.undo)
        controls.addView(next)
        previous.contentDescription = "Previous page"
        next.contentDescription = "Next page"
        toolbar.fit.setOnClickListener { button ->
            if (fitWidth.visibility == View.VISIBLE) draw?.resetZoom()
            else PopupMenu(this, button).apply {
                menu.add("Fit Page").setOnMenuItemClickListener { draw?.resetZoom(); true }
                menu.add("Fit Width").setOnMenuItemClickListener { draw?.fitWidth(); true }
                show()
            }
        }
        controls.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            val compact = view.width < markupDp(540)
            val wanted = if (compact) View.GONE else View.VISIBLE
            if (fitWidth.visibility != wanted) {
                fitWidth.visibility = wanted
                toolbar.fit.text = if (compact) "Fit" else "Fit Page"
                previous.text = if (compact) "‹" else "‹  Previous"
                next.text = if (compact) "›" else "Next  ›"
            }
        }
        footer.addView(controls)
        message = TextView(this).apply {
            setTextColor(0xFFD1D5DB.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(padding, padding / 2, padding, padding / 2)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        footer.addView(message)
        root.addView(footer)
        setContentView(root)
    }

    private fun clearPage() {
        draw?.let {
            tool = it.tool
            color = it.color
            sizeLevel = it.sizeLevel
            it.editingEnabled = false
            it.onItemsChanged = null
        }
        draw = null
        surface.removeAllViews()
    }

    private fun load(intent: Intent, initialPage: Int) {
        val id = intent.getStringExtra(PdfInbox.EXTRA_ID)
        val active = id?.takeIf(PdfProtocol::validId)?.let(inbox::job)
        job = active
        val request = ++generation
        sending = false
        changed = false
        marksByPage.clear()
        clearPage()
        if (active == null) {
            message.text = "This PDF is no longer on the tablet."
            refresh()
            return
        }
        documentName.text = active.meta.name
        message.text = "Opening PDF…"
        worker.execute {
            val saved = runCatching { inbox.readDraft(active.meta.id) }
            main.post {
                if (generation != request || isDestroyed) return@post
                saved.onSuccess {
                    marksByPage.putAll(it.groupBy(PdfProtocol.Mark::page))
                    showPage(initialPage.coerceIn(0, active.meta.pages - 1))
                }.onFailure {
                    message.text = "Pen Snap couldn’t load the saved markup."
                    refresh()
                }
            }
        }
        refresh()
    }

    private fun showPage(index: Int) {
        val active = job ?: return
        page = index
        clearPage()
        val request = ++generation
        refresh()
        worker.execute {
            val bitmap = runCatching { render(active, index) }
            main.post {
                if (generation != request || isDestroyed) {
                    bitmap.getOrNull()?.recycle()
                    return@post
                }
                bitmap.onSuccess { image ->
                    val editor = DrawView(this, image).apply {
                        contentDescription = "PDF markup canvas"
                        tool = this@PdfMarkupActivity.tool
                        color = this@PdfMarkupActivity.color
                        sizeLevel = this@PdfMarkupActivity.sizeLevel
                        pdfPointBudget = { if (markCount() < PdfProtocol.MAX_STROKES) PdfProtocol.MAX_POINTS - pointCount() else 0 }
                        canAddText = { markCount() < PdfProtocol.MAX_STROKES }
                        restoreMarkup(marksByPage[index].orEmpty())
                    }
                    editor.onTextRequest = { x, y, mark -> showMarkupText(editor, x, y, mark, PdfProtocol.MAX_TEXT) }
                    editor.onItemsChanged = {
                        if (draw === editor) {
                            val marks = editor.markup(index)
                            if (marks.isEmpty()) marksByPage.remove(index) else marksByPage[index] = marks
                            scheduleSave()
                            message.text = phaseMessage()
                            refresh()
                        }
                    }
                    surface.addView(editor, FrameLayout.LayoutParams(-1, -1))
                    draw = editor
                    message.text = phaseMessage()
                }.onFailure { message.text = "Pen Snap couldn’t display this page. Try another page." }
                refresh()
            }
        }
    }

    private fun render(job: PdfInbox.Job, index: Int): Bitmap {
        val descriptor = ParcelFileDescriptor.open(job.file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try { PdfRenderer(descriptor) } catch (error: Exception) { descriptor.close(); throw error }
        renderer.use {
            it.openPage(index).use { pdfPage ->
                val scale = 2_400f / maxOf(pdfPage.width, pdfPage.height)
                val bitmap = Bitmap.createBitmap(
                    (pdfPage.width * scale).toInt().coerceAtLeast(1),
                    (pdfPage.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888
                )
                try {
                    bitmap.eraseColor(Color.WHITE)
                    pdfPage.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bitmap
                } catch (error: Exception) {
                    bitmap.recycle()
                    throw error
                }
            }
        }
    }

    private fun scheduleSave() {
        changed = true
        main.removeCallbacks(autosave)
        main.postDelayed(autosave, 350)
    }

    private fun saveDraft(deliver: Boolean) {
        val active = job ?: return
        if (active.phase != PdfInbox.Phase.EDITING || sending || (!changed && !deliver)) return
        main.removeCallbacks(autosave)
        changed = false
        sending = deliver
        val copy = marksByPage.toSortedMap().values.flatten()
        if (deliver) { message.text = "Queueing markup for PinShot…"; refresh() }
        worker.execute {
            val result = runCatching { inbox.updateDraft(active.meta.id, copy, deliver) }
            main.post {
                if (job?.meta?.id != active.meta.id || isDestroyed) return@post
                if (deliver) sending = false
                result.onSuccess {
                    if (deliver) {
                        job = inbox.job(active.meta.id)
                        message.text = phaseMessage()
                    }
                }.onFailure {
                    changed = true
                    message.text = "Pen Snap couldn’t save the markup. Reopen the PDF to check the saved draft."
                }
                refresh()
            }
        }
    }

    private fun phaseMessage(): String = when (job?.phase) {
        PdfInbox.Phase.READY -> "Ready for PinShot. Keep the updated Mac app open on the same Wi-Fi."
        PdfInbox.Phase.SAVED -> "Saved to Downloads on your Mac."
        PdfInbox.Phase.EDITING -> if (markCount() >= PdfProtocol.MAX_STROKES || pointCount() >= PdfProtocol.MAX_POINTS)
            "Markup limit reached. Erase or undo a mark, or send your markup."
        else ""
        null -> "This PDF is no longer on the tablet."
    }

    private fun markCount() = marksByPage.values.sumOf { it.size }
    private fun pointCount() = marksByPage.values.sumOf { marks ->
        marks.sumOf { (((it as? PdfProtocol.Mark.Stroke)?.points?.size) ?: 0) / 2 }
    }

    private fun canEdit() = job?.phase == PdfInbox.Phase.EDITING && draw != null && !sending

    private fun refresh() {
        val pages = job?.meta?.pages ?: 0
        count.text = if (pages > 0) "Page ${page + 1} of $pages" else ""
        previous.isEnabled = page > 0 && pages > 0
        next.isEnabled = page + 1 < pages
        send.isEnabled = canEdit() && marksByPage.isNotEmpty()
        fitWidth.isEnabled = draw != null
        for (button in listOf(previous, next, send, fitWidth)) button.alpha = if (button.isEnabled) 1f else 0.45f
        draw?.editingEnabled = canEdit()
        toolbar.refresh()
        message.visibility = if (message.text.isEmpty()) View.GONE else View.VISIBLE
    }
}
