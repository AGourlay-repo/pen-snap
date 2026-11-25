package com.andrew.pensnap

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the latest GitHub release of the public pen-snap repo. Release tags are "v<versionCode>",
 * e.g. v2, with the APK attached. If it is newer than this install, downloads it and hands it to
 * Android's installer (Android always asks the user to confirm).
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/AGourlay-repo/pen-snap/releases/latest"
    private val main = Handler(Looper.getMainLooper())

    data class Release(val code: Int, val name: String, val apkUrl: String)

    fun currentCode(ctx: Context): Int {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
    }

    /** Calls back on the main thread with the newer release, or null (up to date or offline). */
    fun check(ctx: Context, cb: (Release?, String?) -> Unit) {
        Thread {
            try {
                val c = URL(LATEST).openConnection() as HttpURLConnection
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.connectTimeout = 10000; c.readTimeout = 15000
                if (c.responseCode == 404) { main.post { cb(null, null) }; return@Thread }
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                val code = j.getString("tag_name").trimStart('v', 'V').toIntOrNull() ?: 0
                val assets = j.getJSONArray("assets")
                var url: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.getString("name").endsWith(".apk")) url = a.getString("browser_download_url")
                }
                val name = j.optString("name").ifBlank { j.getString("tag_name") }
                val r = if (url != null && code > currentCode(ctx)) Release(code, name, url) else null
                main.post { cb(r, null) }
            } catch (e: Exception) {
                main.post { cb(null, "Couldn't check for updates. Are you online?") }
            }
        }.start()
    }

    /** Returns false (and opens the settings page) if Android still needs the "install apps" switch. */
    fun ensureCanInstall(act: Activity): Boolean {
        if (act.packageManager.canRequestPackageInstalls()) return true
        Toast.makeText(act, "Switch on \"Allow from this source\", then come back and tap Update again.", Toast.LENGTH_LONG).show()
        act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")))
        return false
    }

    fun downloadAndInstall(ctx: Context, r: Release, onProgress: (String) -> Unit) {
        val app = ctx.applicationContext
        Thread {
            try {
                main.post { onProgress("Downloading update…") }
                val f = File(app.cacheDir, "update.apk")
                var url = URL(r.apkUrl)
                var c: HttpURLConnection
                var hops = 0
                while (true) {
                    c = url.openConnection() as HttpURLConnection
                    c.instanceFollowRedirects = true
                    c.connectTimeout = 15000; c.readTimeout = 60000
                    val rc = c.responseCode
                    if (rc in 300..399 && hops++ < 5) { url = URL(url, c.getHeaderField("Location")); continue }
                    if (rc != 200) throw Exception("HTTP $rc")
                    break
                }
                c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }

                main.post { onProgress("Opening installer…") }
                val pi = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                val id = pi.createSession(params)
                pi.openSession(id).use { s ->
                    s.openWrite("pensnap.apk", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out) }; s.fsync(out) }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pending = PendingIntent.getBroadcast(app, id, Intent(app, InstallReceiver::class.java), flags)
                    s.commit(pending.intentSender)
                }
            } catch (e: Exception) {
                main.post { onProgress("Update failed: ${e.message}") }
            }
        }.start()
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { ctx.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error"
                Toast.makeText(ctx, "Update didn't install: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
