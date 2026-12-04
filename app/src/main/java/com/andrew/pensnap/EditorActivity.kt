package com.andrew.pensnap

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream

class EditorActivity : Activity() {
    private lateinit var draw: DrawView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.getStringExtra(WifiLink.EXTRA_FILE)?.let { path ->
            // Opened from a "Screenshot from your Mac" notification.
            BitmapFactory.decodeFile(path)?.let { ShotHolder.bitmap = it }
            BubbleService.instance?.editorOpened()
        }
        val shot = ShotHolder.bitmap
        if (shot == null) { finish(); return }
        draw = DrawView(this, shot)
        draw.onTextRequest = { x, y, existing -> showMarkupText(draw, x, y, existing) }
        val toolbar = MarkupToolbar(
            this,
            beforeTools = listOf(markupButton("✕  Close") { finish() }),
            afterTools = listOf(
                markupButton("Share") { share() },
                markupButton("Send to Mac") { sendToMac(it) },
                markupButton("Copy", MarkupToolbar.ACCENT) { copy() }.apply { textSize = 18f }
            ),
            editor = { draw }
        )
        draw.onItemsChanged = toolbar::refresh
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MarkupToolbar.CANVAS)
            addView(toolbar, LinearLayout.LayoutParams(-1, -2))
            addView(draw, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        toolbar.refresh()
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
