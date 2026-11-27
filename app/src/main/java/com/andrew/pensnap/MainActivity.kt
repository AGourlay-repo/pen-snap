package com.andrew.pensnap

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
            setBackgroundColor(Color.WHITE)
        }
        root.addView(TextView(this).apply {
            text = "Pen Snap"
            textSize = 32f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.DKGRAY)
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, pad)
        }
        root.addView(status)
        button = Button(this).apply { textSize = 20f }
        root.addView(button)
        updateNote = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(0, pad * 2, 0, pad / 3)
        }
        root.addView(updateNote)
        updateButton = Button(this).apply {
            textSize = 16f
            text = "Check for updates"
            setOnClickListener { onUpdateTap() }
        }
        root.addView(updateButton)
        setContentView(root)
        showVersion()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (!checkedOnce) { checkedOnce = true; checkUpdates(quiet = true) }
    }

    private fun refresh() {
        when {
            !Settings.canDrawOverlays(this) -> {
                status.text = "Step 1 of 2: allow Pen Snap to show its little bubble over other apps.\n\nTap the button, find Pen Snap, and switch it on. Then come back here."
                button.text = "Allow bubble"
                button.setOnClickListener {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
            BubbleService.running -> {
                status.text = "The pen bubble is on.\n\nTap it any time to grab the screen, draw or add text, then tap Copy or Send to Mac.\n\nShots sent from the Mac (PinShot) pop up as a notification while the bubble is on. Both need the same Wi-Fi.\n\nDrag the bubble to move it. Turn it off here or from the notification."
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
