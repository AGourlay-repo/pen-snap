package com.andrew.pensnap

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.view.WindowManager
import android.widget.Toast
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var button: Button
    private lateinit var updateButton: Button
    private lateinit var pdfPair: Button
    private lateinit var pdfOpen: Button
    private lateinit var updateNote: TextView
    private var pending: Updater.Release? = null
    private var checkedOnce = false
    private val REQ_CAPTURE = 7

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(getColor(R.color.dark_surface))
        }
        root.addView(TextView(this).apply {
            text = "Pen Snap"
            textSize = 32f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.dark_text))
            gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            textSize = 18f
            setTextColor(getColor(R.color.dark_secondary))
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, pad)
        }
        root.addView(status)
        button = homeButton().apply { textSize = 20f }
        root.addView(button)
        pdfPair = homeButton().apply { setOnClickListener { managePdfPairing() } }
        pdfOpen = homeButton().apply {
            text = "Open PDF from PinShot"
            setOnClickListener { PdfInbox.get(this@MainActivity).latest()?.let { job ->
                startActivity(PdfInbox.get(this@MainActivity).intent(job.meta.id))
            } }
        }
        root.addView(pdfPair)
        root.addView(pdfOpen)
        updateNote = TextView(this).apply {
            textSize = 15f
            setTextColor(getColor(R.color.dark_secondary))
            gravity = Gravity.CENTER
            setPadding(0, pad * 2, 0, pad / 3)
        }
        root.addView(updateNote)
        updateButton = homeButton().apply {
            textSize = 16f
            text = "Check for updates"
            setOnClickListener { onUpdateTap() }
        }
        root.addView(updateButton)
        setContentView(android.widget.ScrollView(this).apply { isFillViewport = true; addView(root) })
        showVersion()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    private fun homeButton() = Button(this).apply {
        backgroundTintList = ColorStateList.valueOf(getColor(R.color.dark_button))
        setTextColor(getColor(R.color.dark_text))
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (!checkedOnce) { checkedOnce = true; checkUpdates(quiet = true) }
    }

    private fun refresh() {
        refreshPdfButtons()
        when {
            !Settings.canDrawOverlays(this) -> {
                status.text = "Step 1 of 2: allow Pen Snap to show its little bubble over other apps.\n\nTap the button, find Pen Snap, and switch it on. Then come back here."
                button.text = "Allow bubble"
                button.setOnClickListener {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
            BubbleService.running -> {
                status.text = "The pen bubble is on.\n\nTap it any time to grab the screen, draw or add text, then tap Copy or Send to Mac.\n\nScreenshots and paired PDFs from PinShot arrive while the bubble is on. Keep both devices on the same Wi-Fi.\n\nDrag the bubble to move it. Turn it off here or from the notification."
                button.text = "Turn bubble off"
                button.setOnClickListener {
                    stopService(Intent(this, BubbleService::class.java))
                    button.postDelayed({ refresh() }, 300)
                }
            }
            else -> {
                status.text = "Step 2 of 2: start the bubble.\n\nAndroid will ask to let Pen Snap see your screen. If it offers a choice, pick \"Entire screen\", then tap Start."
                button.text = "Start pen bubble"
                button.setOnClickListener { askCapture() }
            }
        }
    }

    private fun refreshPdfButtons() {
        val inbox = PdfInbox.get(this)
        pdfPair.text = if (inbox.paired()) "Manage PinShot Pairing" else "Pair with PinShot"
        pdfOpen.visibility = if (inbox.latest() == null) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun managePdfPairing() {
        val inbox = PdfInbox.get(this)
        if (inbox.paired()) {
            AlertDialog.Builder(this).setTitle("Forget this Mac?")
                .setMessage("This clears the pairing and any PDF or markup currently stored in Pen Snap.")
                .setPositiveButton("Forget Mac") { _, _ -> inbox.forget(); refreshPdfButtons() }
                .setNegativeButton("Cancel", null).show()
            return
        }
        val code = BubbleService.instance?.pdfLink?.pairingCode()
        if (code == null) {
            Toast.makeText(this, "Start the pen bubble and wait for it to join Wi-Fi, then try again.", Toast.LENGTH_LONG).show()
            return
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(TextView(this@MainActivity).apply {
                text = "On the Mac, open Send Document to Tablet from the PinShot menu, then click Pair Tablet."
                textSize = 16f
            })
            addView(TextView(this@MainActivity).apply {
                text = code.split("-").chunked(4).joinToString("\n") { it.joinToString("-") }
                typeface = Typeface.MONOSPACE
                textSize = 22f
                gravity = Gravity.CENTER
                setPadding(0, pad, 0, pad)
            })
            addView(TextView(this@MainActivity).apply {
                text = "This code can be used once and expires after 5 minutes."
                textSize = 14f
            })
        }
        val dialog = AlertDialog.Builder(this).setTitle("PinShot pairing code").setView(body)
            .setPositiveButton("Done", null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { refreshPdfButtons() }
        dialog.show()
    }

    private fun showVersion() {
        updateNote.text = "Version ${Updater.currentCode(this)}"
    }

    private fun checkUpdates(quiet: Boolean) {
        if (!quiet) updateNote.text = "Checking…"
        Updater.check(this) { r, err ->
            pending = r
            when {
                r != null -> {
                    updateNote.text = "New version available (${r.name})"
                    updateButton.text = "Install update"
                }
                err != null -> updateNote.text = if (quiet) "Version ${Updater.currentCode(this)}" else err
                else -> {
                    updateNote.text = if (quiet) "Version ${Updater.currentCode(this)}"
                        else "You're up to date (version ${Updater.currentCode(this)})"
                    updateButton.text = "Check for updates"
                }
            }
        }
    }

    private fun onUpdateTap() {
        val r = pending
        if (r == null) { checkUpdates(quiet = false); return }
        if (!Updater.ensureCanInstall(this)) return
        updateButton.isEnabled = false
        Updater.downloadAndInstall(this, r) { msg ->
            updateNote.text = msg
            if (msg.startsWith("Update failed")) updateButton.isEnabled = true
            else if (msg.startsWith("Opening")) updateButton.postDelayed({ updateButton.isEnabled = true }, 3000)
        }
    }

    private fun askCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, BubbleService::class.java)
                .putExtra(BubbleService.EXTRA_CODE, resultCode)
                .putExtra(BubbleService.EXTRA_DATA, data)
            startForegroundService(i)
            // Get out of the way so the bubble is over whatever he was doing.
            button.postDelayed({ moveTaskToBack(true) }, 400)
        }
    }
}
