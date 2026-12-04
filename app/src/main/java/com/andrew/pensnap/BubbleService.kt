package com.andrew.pensnap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import kotlin.math.abs

object ShotHolder {
    @Volatile var bitmap: Bitmap? = null
}

class BubbleService : Service() {
    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.andrew.pensnap.STOP"
        private const val CHANNEL = "bubble"
        @Volatile var running = false
        @Volatile var instance: BubbleService? = null
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private lateinit var bgThread: HandlerThread
    private lateinit var bg: Handler

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var latest: Image? = null
    private val lock = Any()
    private var capW = 0
    private var capH = 0

    private var bubble: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        bgThread = HandlerThread("capture").apply { start() }
        bg = Handler(bgThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startAsForeground()
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        if (data == null || projection != null) return START_NOT_STICKY

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        if (p == null) { stopSelf(); return START_NOT_STICKY }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        startCapture()
        showBubble()
        running = true
        instance = this
        link = WifiLink.Host(applicationContext).also { try { it.start() } catch (_: Exception) {} }
        pdfLink = PdfHost(applicationContext).also { it.start() }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Pen bubble", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BubbleService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_pen)
            .setContentTitle("Pen bubble is on")
            .setContentText("Tap the bubble to grab the screen.")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Turn off", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    // ---------- screen capture ----------

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
            synchronized(lock) { latest?.close(); latest = img }
        }, bg)
        return r
    }

    private fun startCapture() {
        val (w, h) = screenSize()
        capW = w; capH = h
        val r = newReader(w, h)
        reader = r
        display = projection!!.createVirtualDisplay(
            "pensnap", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, bg
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (w, h) = screenSize()
        if (w == capW && h == capH || display == null) return
        bg.post {
            capW = w; capH = h
            val old = reader
            val r = newReader(w, h)
            reader = r
            display?.resize(w, h, resources.displayMetrics.densityDpi)
            display?.surface = r.surface
            synchronized(lock) { latest?.close(); latest = null }
            old?.close()
        }
        main.post { keepBubbleOnScreen() }
    }

    private fun grabBitmap(): Bitmap? = synchronized(lock) {
        val img = latest ?: return null
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowPad = plane.rowStride - pixelStride * img.width
        val full = Bitmap.createBitmap(img.width + rowPad / pixelStride, img.height, Bitmap.Config.ARGB_8888)
        plane.buffer.rewind()
        full.copyPixelsFromBuffer(plane.buffer)
        val out = if (full.width == img.width) full else Bitmap.createBitmap(full, 0, 0, img.width, img.height)
        out
    }

    private fun capture() {
        if (busy) return
        busy = true
        bubble?.visibility = View.INVISIBLE
        // Give the screen a moment to redraw without the bubble, then take the newest frame.
        main.postDelayed({
            bg.post {
                val bmp = try { grabBitmap() } catch (e: Exception) { null }
                main.post {
                    if (bmp == null) {
                        busy = false
                        bubble?.visibility = View.VISIBLE
                        Toast.makeText(this, "Couldn't grab the screen, try again", Toast.LENGTH_SHORT).show()
                    } else {
                        ShotHolder.bitmap = bmp
                        startActivity(Intent(this, EditorActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    }
                }
            }
        }, 350)
    }

    private var link: WifiLink.Host? = null
    internal var pdfLink: PdfHost? = null
        private set

    /** Called by the editor when it opens a shot sent from the Mac. */
    fun editorOpened() {
        busy = true
        bubble?.visibility = View.INVISIBLE
    }

    /** Called by the editor when it closes. */
    fun editorClosed() {
        busy = false
        bubble?.visibility = View.VISIBLE
    }

    // ---------- the floating bubble ----------

    fun showBubble() {
        if (bubble != null) { bubble!!.visibility = View.VISIBLE; return }
        val d = resources.displayMetrics.density
        val size = (56 * d).toInt()
        val v = ImageView(this).apply {
            setImageResource(R.drawable.ic_pen)
            val p = (14 * d).toInt()
            setPadding(p, p, p, p)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE62563EB.toInt())
                setStroke((2 * d).toInt(), 0xFFFFFFFF.toInt())
            }
            elevation = 6 * d
            contentDescription = "Grab screen"
        }
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val lp = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (w, h) = screenSize()
            x = w - size - (12 * d).toInt()
            y = h / 3
        }
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                    v.alpha = 0.7f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                    if (moved) {
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        keepBubbleOnScreen(); wm.updateViewLayout(v, lp)
                    }
                }
                MotionEvent.ACTION_UP -> { v.alpha = 1f; if (!moved) capture() }
                MotionEvent.ACTION_CANCEL -> v.alpha = 1f
            }
            true
        }
        bubble = v
        bubbleParams = lp
        wm.addView(v, lp)
    }

    private fun keepBubbleOnScreen() {
        val lp = bubbleParams ?: return
        val (w, h) = screenSize()
        lp.x = lp.x.coerceIn(0, (w - lp.width).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(0, (h - lp.height).coerceAtLeast(0))
        bubble?.let { if (it.isAttachedToWindow) wm.updateViewLayout(it, lp) }
    }

    override fun onDestroy() {
        running = false
        instance = null
        link?.stop(); link = null
        pdfLink?.stop(); pdfLink = null
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble = null
        display?.release(); display = null
        projection?.stop(); projection = null
        bg.post {
            synchronized(lock) { latest?.close(); latest = null }
            reader?.close(); reader = null
            bgThread.quitSafely()
        }
        super.onDestroy()
    }
}
