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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

class PdfMarkupActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var inbox: PdfInbox
    private var job: PdfInbox.Job? = null
    private var page = 0
    private var generation = 0
    private var loading = true
    private var sending = false
    private var changed = false
    private val strokes = ArrayList<PdfProtocol.Stroke>()
    private lateinit var surface: PdfMarkupView
    private lateinit var documentName: TextView
    private lateinit var count: TextView
    private lateinit var message: TextView
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var undo: Button
    private lateinit var send: Button
    private val autosave = Runnable { saveDraft(false) }
    private val checkDelivery = object : Runnable {
        override fun run() {
            val active = job
            if (active != null) {
                val fresh = inbox.job(active.meta.id)
                if (fresh == null) {
                    job = null
                    surface.clearPage()
                    message.text = "This PDF is no longer on the tablet."
                } else if (fresh.phase != active.phase) {
                    job = fresh
                    if (fresh.phase == PdfInbox.Phase.SAVED) message.text = "Saved to Downloads on your Mac."
                }
                refresh()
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
        surface.clearPage()
        worker.shutdown()
        super.onDestroy()
    }

    private fun buildView() {
        val padding = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF1F4F9.toInt())
            setPadding(padding, padding, padding, padding)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            @Suppress("DEPRECATION")
            view.setPadding(padding + insets.systemWindowInsetLeft, padding + insets.systemWindowInsetTop,
                padding + insets.systemWindowInsetRight, padding + insets.systemWindowInsetBottom)
            insets
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        documentName = TextView(this).apply {
            text = "PDF from PinShot"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setTextColor(0xFF17233A.toInt())
        }
        header.addView(documentName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply { text = "Close"; setOnClickListener { finish() } })
        root.addView(header)
        surface = PdfMarkupView(this).apply {
            canStart = { canEdit() && strokes.size < PdfProtocol.MAX_STROKES && hasRoom() }
            maxPoints = {
                minOf(PdfProtocol.MAX_STROKE_POINTS, PdfProtocol.MAX_POINTS - strokes.sumOf { it.points.size / 2 })
            }
            commit = { points ->
                if (canEdit()) {
                    strokes.add(PdfProtocol.Stroke(page, points))
                    refresh()
                    scheduleSave()
                }
            }
        }
        root.addView(surface, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        previous = Button(this).apply { text = "Previous"; setOnClickListener { if (page > 0) showPage(page - 1) } }
        next = Button(this).apply { text = "Next"; setOnClickListener { if (page + 1 < (job?.meta?.pages ?: 0)) showPage(page + 1) } }
        count = TextView(this).apply { gravity = Gravity.CENTER; textSize = 14f; setTextColor(0xFF24344F.toInt()) }
        controls.addView(previous)
        controls.addView(count, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(next)
        root.addView(controls)
        val actions = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        undo = Button(this).apply {
            text = "Undo"
            setOnClickListener {
                val index = strokes.indexOfLast { it.page == page }
                if (canEdit() && index >= 0) {
                    strokes.removeAt(index)
                    refresh()
                    scheduleSave()
                }
            }
        }
        send = Button(this).apply {
            text = "Send Back to Mac"
            setOnClickListener { if (canEdit() && strokes.isNotEmpty()) saveDraft(true) }
        }
        actions.addView(undo)
        actions.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        actions.addView(send)
        root.addView(actions)
        message = TextView(this).apply {
            setTextColor(0xFF30455F.toInt()); textSize = 14f
            minLines = 2
            gravity = Gravity.CENTER_VERTICAL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(message)
        setContentView(root)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun load(intent: Intent, initialPage: Int) {
        val id = intent.getStringExtra(PdfInbox.EXTRA_ID)
        val active = id?.takeIf(PdfProtocol::validId)?.let(inbox::job)
        job = active
        ++generation
        loading = true
        sending = false
        changed = false
        strokes.clear()
        surface.clearPage()
        if (active == null) {
            message.text = "This PDF is no longer on the tablet."
            refresh()
            return
        }
        documentName.text = active.meta.name
        message.text = "Opening PDF…"
        val request = generation
        worker.execute {
            val saved = runCatching { inbox.readDraft(active.meta.id) }
            main.post {
                if (generation != request || isDestroyed) return@post
                saved.onSuccess {
                    strokes.addAll(it)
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
        loading = true
        surface.clearPage()
        val request = ++generation
        refresh()
        worker.execute {
            val bitmap = runCatching { render(active, index) }
            main.post {
                if (generation != request || isDestroyed) {
                    bitmap.getOrNull()?.recycle()
                    return@post
                }
                bitmap.onSuccess {
                    surface.display(it)
                    loading = false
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
                val scale = 1_900f / maxOf(pdfPage.width, pdfPage.height)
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
        val copy = strokes.toList()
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
        PdfInbox.Phase.READY -> "Ready for PinShot. Keep both devices on the same Wi-Fi until the Mac saves it."
        PdfInbox.Phase.SAVED -> "Saved to Downloads on your Mac."
        PdfInbox.Phase.EDITING ->
            if (hasRoom() && strokes.size < PdfProtocol.MAX_STROKES) "Draw on the page with your pen. Undo applies to this page."
            else "Markup limit reached. Undo a stroke or send your markup."
        null -> "This PDF is no longer on the tablet."
    }

    private fun hasRoom() = strokes.sumOf { it.points.size / 2 } < PdfProtocol.MAX_POINTS
    private fun canEdit() = job?.phase == PdfInbox.Phase.EDITING && !loading && !sending

    private fun refresh() {
        val pages = job?.meta?.pages ?: 0
        count.text = if (pages > 0) "Page ${page + 1} of $pages" else ""
        previous.isEnabled = page > 0 && pages > 0
        next.isEnabled = page + 1 < pages
        undo.isEnabled = canEdit() && strokes.any { it.page == page }
        send.isEnabled = canEdit() && strokes.isNotEmpty()
        surface.showInk(strokes.filter { it.page == page })
    }
}
