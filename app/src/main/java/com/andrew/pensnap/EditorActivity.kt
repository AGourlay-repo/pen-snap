package com.andrew.pensnap

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream

class EditorActivity : Activity() {
    private lateinit var draw: DrawView
    private val toolButtons = mutableMapOf<Tool, Button>()
    private val colorViews = mutableListOf<Pair<Int, View>>()
    private val sizeButtons = mutableListOf<Button>()
    private var dp = 1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.getStringExtra(WifiLink.EXTRA_FILE)?.let { path ->
            // Opened from a "Screenshot from your Mac" notification.
            BitmapFactory.decodeFile(path)?.let { ShotHolder.bitmap = it }
            BubbleService.instance?.editorOpened()
        }
        val shot = ShotHolder.bitmap
        if (shot == null) { finish(); return }
        dp = resources.displayMetrics.density

        draw = DrawView(this, shot)
        draw.onTextRequest = { x, y, existing -> askText(x, y, existing) }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(8), px(6), px(8), px(6))
        }
        bar.addView(button("✕  Close", 0xFF444444.toInt()) { finish() })
        bar.addView(gap())
        toolButtons[Tool.PEN] = button("Pen", 0xFF444444.toInt()) { setTool(Tool.PEN) }.also { bar.addView(it) }
        toolButtons[Tool.HIGHLIGHT] = button("Highlight", 0xFF444444.toInt()) { setTool(Tool.HIGHLIGHT) }.also { bar.addView(it) }
        toolButtons[Tool.TEXT] = button("Text", 0xFF444444.toInt()) { setTool(Tool.TEXT) }.also { bar.addView(it) }
        toolButtons[Tool.ERASE] = button("Eraser", 0xFF444444.toInt()) { setTool(Tool.ERASE) }.also { bar.addView(it) }
        bar.addView(gap())
        for (c in listOf(Color.RED, Color.BLACK, Color.WHITE, 0xFF2563EB.toInt(), 0xFF16A34A.toInt(), 0xFFFACC15.toInt())) {
            val v = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(px(36), px(36)).apply { setMargins(px(4), 0, px(4), 0) }
                setOnClickListener { draw.color = c; refresh() }
            }
            colorViews.add(c to v); bar.addView(v)
        }
        bar.addView(gap())
        listOf("S", "M", "L").forEachIndexed { i, s ->
            sizeButtons.add(button(s, 0xFF444444.toInt()) { draw.sizeLevel = i; refresh() }.also { bar.addView(it) })
        }
        bar.addView(gap())
        bar.addView(button("↶ Undo", 0xFF444444.toInt()) { draw.undo() })
        bar.addView(button("Fit", 0xFF444444.toInt()) { draw.resetZoom() })
        bar.addView(button("Share", 0xFF444444.toInt()) { share() })
        bar.addView(button("Send to Mac", 0xFF444444.toInt()) { sendToMac(it) })
        bar.addView(button("Copy", 0xFF2563EB.toInt()) { copy() }.apply { textSize = 18f })

        val scroller = HorizontalScrollView(this).apply {
            setBackgroundColor(0xFF111111.toInt())
            isHorizontalScrollBarEnabled = false
            addView(bar)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF202020.toInt())
            addView(scroller, LinearLayout.LayoutParams(-1, -2))
            addView(draw, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(root)
        refresh()
    }

    private fun px(v: Int) = (v * dp).toInt()
    private fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams(px(16), 1) }

    private fun button(label: String, bg: Int, onClick: (Button) -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        minWidth = 0; minimumWidth = px(48)
        setPadding(px(14), 0, px(14), 0)
        background = GradientDrawable().apply { cornerRadius = 10 * dp; setColor(bg) }
        tag = bg
        layoutParams = LinearLayout.LayoutParams(-2, px(44)).apply { setMargins(px(3), 0, px(3), 0) }
        stateListAnimator = null
        setOnClickListener { onClick(this) }
    }

    private fun highlight(b: Button, on: Boolean) {
        (b.background as GradientDrawable).setColor(if (on) 0xFF2563EB.toInt() else b.tag as Int)
    }

    private fun setTool(t: Tool) { draw.tool = t; refresh() }

    private fun refresh() {
        toolButtons.forEach { (t, b) -> highlight(b, t == draw.tool) }
        sizeButtons.forEachIndexed { i, b -> highlight(b, i == draw.sizeLevel) }
        for ((c, v) in colorViews) v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(c)
            setStroke(if (c == draw.color) px(4) else px(1), if (c == draw.color) 0xFF60A5FA.toInt() else 0xFF888888.toInt())
        }
    }

    private fun askText(x: Float, y: Float, existing: DrawView.Item.Text?) {
        val input = EditText(this).apply {
            setText(existing?.text ?: "")
            setSelection(text.length)
            hint = "Type here"
            textSize = 20f
        }
        val box = FrameLayout(this).apply { setPadding(px(20), px(8), px(20), 0); addView(input) }
        val b = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add text" else "Edit text")
            .setView(box)
            .setPositiveButton("Done") { _, _ ->
                val s = input.text.toString().trimEnd()
                if (existing != null) {
                    if (s.isEmpty()) draw.items.remove(existing) else existing.text = s
                } else if (s.isNotEmpty()) {
                    draw.items.add(DrawView.Item.Text(s, x, y, draw.newTextPaint()))
                }
                draw.invalidate()
            }
            .setNegativeButton("Cancel", null)
        if (existing != null) b.setNeutralButton("Delete") { _, _ -> draw.items.remove(existing); draw.invalidate() }
        val d = b.create()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        d.show()
        input.requestFocus()
        input.postDelayed({
            getSystemService(InputMethodManager::class.java).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }, 150)
    }

    /** Writes the edited image into the app's private cache (not the gallery). */
    private fun writeShot(): android.net.Uri {
        val dir = ShotProvider.dir(this)
        dir.listFiles()?.forEach { it.delete() }
        val name = "screenshot-${System.currentTimeMillis()}.png"
        val bmp: Bitmap = draw.render()
        FileOutputStream(File(dir, name)).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return ShotProvider.uriFor(name)
    }

    private fun copy() {
        try {
            val uri = writeShot()
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newUri(contentResolver, "Screenshot", uri))
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied. Long-press anywhere and Paste.", Toast.LENGTH_SHORT).show()
            finish()
        } catch (e: Exception) {
            Toast.makeText(this, "Copy failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun share() {
        try {
            val uri = writeShot()
            val i = Intent(Intent.ACTION_SEND).setType("image/png")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            i.clipData = ClipData.newRawUri("Screenshot", uri)
            startActivity(Intent.createChooser(i, "Send screenshot"))
        } catch (e: Exception) {
            Toast.makeText(this, "Share failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendToMac(b: Button) {
        b.isEnabled = false; b.text = "Sending…"
        val bmp = draw.render()
        Thread {
            val err = try { WifiLink.sendToMac(bmp); null } catch (e: Exception) { e.message ?: "unknown error" }
            runOnUiThread {
                b.isEnabled = true; b.text = "Send to Mac"
                Toast.makeText(this, err ?: "Sent to Mac", if (err == null) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A new shot from the Mac while the editor is already open: swap to it.
        val path = intent.getStringExtra(WifiLink.EXTRA_FILE) ?: return
        val bmp = BitmapFactory.decodeFile(path) ?: return
        ShotHolder.bitmap = bmp
        setIntent(Intent())
        recreate()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            ShotHolder.bitmap = null
            BubbleService.instance?.editorClosed()
        }
    }
}
