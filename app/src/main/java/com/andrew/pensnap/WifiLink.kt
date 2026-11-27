package com.andrew.pensnap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Swaps screenshots with PinShot on the Mac over the local Wi-Fi. No setup: both sides advertise
 * themselves with Bonjour/NSD (Mac "_pensnap-mac._tcp", tablet "_pensnap-tab._tcp").
 * Wire format both ways: "PSNP" + 8-byte big-endian length + image bytes. Receiver answers "OK".
 * Runs while the bubble service is on.
 */
object WifiLink {
    const val EXTRA_FILE = "incoming_file"
    private const val MAC_TYPE = "_pensnap-mac._tcp"
    private const val TAB_TYPE = "_pensnap-tab._tcp"
    private const val CHANNEL = "from_mac"
    private val MAGIC = "PSNP".toByteArray()

    @Volatile private var mac: InetSocketAddress? = null

    /** Blocking: call off the main thread. Throws with a readable message. */
    fun sendToMac(bmp: Bitmap) {
        var target = mac
        // Discovery can take a moment right after the bubble starts.
        var waited = 0
        while (target == null && waited < 4000) { Thread.sleep(250); waited += 250; target = mac }
        if (target == null) throw Exception("Mac not found. Is PinShot running, and is the Mac on the same Wi-Fi?")
        val bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        Socket().use { s ->
            s.connect(target, 5000)
            s.soTimeout = 20000
            DataOutputStream(s.getOutputStream()).apply { write(MAGIC); writeLong(bytes.size.toLong()); write(bytes); flush() }
            val reply = ByteArray(2)
            DataInputStream(s.getInputStream()).readFully(reply)
            if (String(reply) != "OK") throw Exception("The Mac didn't confirm it got the shot")
        }
    }

    class Host(private val ctx: Context) {
        private val nsd = ctx.getSystemService(NsdManager::class.java)
        private var server: ServerSocket? = null
        private var registered: NsdManager.RegistrationListener? = null
        private var discovery: NsdManager.DiscoveryListener? = null
        @Volatile private var stopped = false

        fun start() {
            val ss = ServerSocket(0)
            server = ss
            Thread({ acceptLoop(ss) }, "wifilink").start()

            val reg = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {}
                override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {}
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
            }
            nsd.registerService(NsdServiceInfo().apply {
                serviceName = "Pen Snap"; serviceType = TAB_TYPE; port = ss.localPort
            }, NsdManager.PROTOCOL_DNS_SD, reg)
            registered = reg

            val disc = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onStartDiscoveryFailed(type: String, code: Int) {}
                override fun onStopDiscoveryFailed(type: String, code: Int) {}
                override fun onServiceFound(info: NsdServiceInfo) { resolve(info) }
                override fun onServiceLost(info: NsdServiceInfo) { mac = null }
            }
            nsd.discoverServices(MAC_TYPE, NsdManager.PROTOCOL_DNS_SD, disc)
            discovery = disc
        }

        @Suppress("DEPRECATION")
        private fun resolve(info: NsdServiceInfo) {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) {}
                override fun onServiceResolved(i: NsdServiceInfo) {
                    val host: InetAddress = i.host ?: return
                    mac = InetSocketAddress(host, i.port)
                }
            })
        }

        fun stop() {
            stopped = true
            try { server?.close() } catch (_: Exception) {}
            registered?.let { try { nsd.unregisterService(it) } catch (_: Exception) {} }
            discovery?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
            mac = null
        }

        private fun acceptLoop(ss: ServerSocket) {
            while (!stopped) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                Thread {
                    try { s.use { receive(it) } } catch (_: Exception) {}
                }.start()
            }
        }

        private fun receive(s: Socket) {
            s.soTimeout = 20000
            val inp = DataInputStream(s.getInputStream())
            val magic = ByteArray(4); inp.readFully(magic)
            if (!magic.contentEquals(MAGIC)) return
            val len = inp.readLong()
            if (len <= 0 || len > 60_000_000) return
            val dir = File(ctx.cacheDir, "incoming").apply { mkdirs() }
            dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(4)?.forEach { it.delete() }
            val f = File(dir, "mac-${System.currentTimeMillis()}.img")
            f.outputStream().use { out ->
                val buf = ByteArray(64 * 1024); var left = len
                while (left > 0) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw Exception("cut off")
                    out.write(buf, 0, n); left -= n
                }
            }
            s.getOutputStream().apply { write("OK".toByteArray()); flush() }
            // Open it straight away (allowed because Pen Snap has the "display over other apps" permission).
            // The notification is a backup in case Android blocks the direct open.
            try {
                ctx.startActivity(Intent(ctx, EditorActivity::class.java)
                    .putExtra(EXTRA_FILE, f.absolutePath)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
            try { notify(f) } catch (_: Exception) {}
        }

        private fun notify(f: File) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screenshots from Mac", NotificationManager.IMPORTANCE_HIGH))
            val id = (System.currentTimeMillis() % 100000).toInt()
            val open = PendingIntent.getActivity(
                ctx, id,
                Intent(ctx, EditorActivity::class.java).putExtra(EXTRA_FILE, f.absolutePath).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            nm.notify(1000 + id, Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_pen)
                .setContentTitle("Screenshot from your Mac")
                .setContentText("Tap to open it in Pen Snap.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
        }
    }
}
