package com.andrew.pensnap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONObject

internal class PdfInbox(private val context: Context) {
    companion object {
        const val EXTRA_ID = "document-id"
        private const val CHANNEL = "pdf-from-pinshot"
        private const val NOTIFICATION = 415
        @Volatile private var shared: PdfInbox? = null
        fun get(context: Context): PdfInbox = shared ?: synchronized(this) {
            shared ?: PdfInbox(context.applicationContext).also { shared = it }
        }

        fun validatePdf(file: File, meta: PdfProtocol.Metadata) {
            require(file.length() == meta.bytes.toLong())
            val header = ByteArray(5)
            java.io.DataInputStream(file.inputStream()).use { it.readFully(header) }
            require(header.contentEquals("%PDF-".toByteArray(Charsets.US_ASCII)))
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try { PdfRenderer(descriptor) } catch (error: Exception) { descriptor.close(); throw error }
            renderer.use {
                require(it.pageCount == meta.pages)
                for (i in 0 until it.pageCount) it.openPage(i).use { page ->
                    require(page.width in 1..14_400 && page.height in 1..14_400)
                }
            }
        }
    }

    enum class Phase { EDITING, READY, SAVED }
    data class Job(val meta: PdfProtocol.Metadata, val phase: Phase, val file: File)
    private val directory = File(context.noBackupFilesDir, "pinshot-pdf").apply { mkdirs() }
    private val random = SecureRandom()
    private val pairing = AtomicFile(File(directory, "pairing"))
    private val record = AtomicFile(File(directory, "document.json"))
    private var token: ByteArray? = read(pairing)?.takeIf { it.size == 32 }
    private var current = loadJob()
    private var pairCode: ByteArray? = null
    private var expires = 0L
    private var failures = 0
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        // Interrupted uploads and obsolete drafts are never resumed as received documents.
        directory.listFiles()?.filter {
            (it.name.startsWith("upload-") || it.name.startsWith("job-")) &&
                current?.let { active -> it.name != active.file.name && !it.name.startsWith(draft(active).baseFile.name) } != false
        }?.forEach { it.delete() }
    }

    @Synchronized fun paired() = token != null

    @Synchronized fun newCode(fingerprint: ByteArray): String {
        check(token == null)
        val secret = ByteArray(10).also { random.nextBytes(it) }
        pairCode = secret
        expires = SystemClock.elapsedRealtime() + 5 * 60_000
        failures = 0
        return PdfProtocol.code(fingerprint.copyOf(10) + secret)
    }

    @Synchronized fun redeem(code: ByteArray): ByteArray? {
        val expected = pairCode ?: return null
        if (token != null || SystemClock.elapsedRealtime() >= expires || failures >= 10) return null
        if (!MessageDigest.isEqual(code, expected)) { failures++; return null }
        val pairedToken = ByteArray(32).also { random.nextBytes(it) }
        write(pairing, pairedToken)
        token = pairedToken
        pairCode = null
        return pairedToken
    }

    @Synchronized fun authenticates(candidate: ByteArray): Boolean =
        token?.let { MessageDigest.isEqual(it, candidate) } == true

    @Synchronized fun forget() {
        pairing.delete()
        token = null
        pairCode = null
        current?.let { job -> job.file.delete(); draft(job).delete() }
        record.delete()
        current = null
        manager.cancel(NOTIFICATION)
    }

    @Synchronized fun latest(): Job? = current

    @Synchronized fun begin(meta: PdfProtocol.Metadata): Int {
        val active = current ?: return PdfProtocol.OK
        return when {
            active.meta.id != meta.id -> PdfProtocol.OK
            active.meta == meta -> PdfProtocol.WAITING
            else -> PdfProtocol.REJECTED
        }
    }

    fun newUpload(): File = File.createTempFile("upload-", ".pdf", directory)

    @Synchronized fun receive(meta: PdfProtocol.Metadata, temp: File, authorization: ByteArray): Boolean {
        if (!authenticates(authorization)) return false
        // A retry of the same upload may have already won.
        val state = begin(meta)
        if (state != PdfProtocol.OK) return state == PdfProtocol.WAITING
        val file = File(directory, "job-${meta.id}.pdf")
        if (!temp.renameTo(file)) return false
        val previous = current
        try {
            keep(Job(meta, Phase.EDITING, file))
        } catch (error: Exception) {
            file.delete()
            throw error
        }
        previous?.let { it.file.delete(); draft(it).delete() }
        openIncoming(meta.id)
        return true
    }

    @Synchronized fun job(id: String): Job? = current?.takeIf { it.meta.id == id && it.file.isFile }

    @Synchronized fun readDraft(id: String): List<PdfProtocol.Mark> {
        val job = job(id) ?: return emptyList()
        return read(draft(job))?.let { PdfProtocol.decodeInk(it, job.meta.pages) } ?: emptyList()
    }

    @Synchronized fun updateDraft(id: String, ink: List<PdfProtocol.Mark>, send: Boolean) {
        val job = job(id) ?: error("Document was removed")
        check(job.phase == Phase.EDITING && (!send || ink.isNotEmpty()))
        write(draft(job), PdfProtocol.encodeInk(ink, job.meta.pages))
        if (send) keep(job.copy(phase = Phase.READY))
    }

    @Synchronized fun fetch(id: String, authorization: ByteArray, richSupported: Boolean): Pair<Int, ByteArray?> {
        if (!authenticates(authorization)) return PdfProtocol.REJECTED to null
        val active = job(id) ?: return PdfProtocol.MISSING to null
        if (active.phase != Phase.READY) return PdfProtocol.WAITING to null
        val ink = read(draft(active)) ?: return PdfProtocol.WAITING to null
        if (!richSupported && PdfProtocol.isRichInk(ink)) return PdfProtocol.UPDATE_REQUIRED to null
        return PdfProtocol.OK to ink
    }

    @Synchronized fun acknowledge(id: String, authorization: ByteArray): Int {
        if (!authenticates(authorization)) return PdfProtocol.REJECTED
        val active = job(id) ?: return PdfProtocol.MISSING
        if (active.phase == Phase.EDITING) return PdfProtocol.REJECTED
        if (active.phase == Phase.READY) keep(active.copy(phase = Phase.SAVED))
        manager.cancel(NOTIFICATION)
        return PdfProtocol.OK
    }

    fun intent(id: String) = Intent(context, PdfMarkupActivity::class.java)
        .putExtra(EXTRA_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun openIncoming(id: String) {
        runCatching {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "PDFs from PinShot", NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(context, NOTIFICATION, intent(id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(NOTIFICATION, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_pen)
                .setContentTitle("PDF from your Mac")
                .setContentText("Tap to open it in Pen Snap.")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open).setAutoCancel(true).build())
        }
        android.os.Handler(context.mainLooper).post {
            if (job(id) != null) runCatching { context.startActivity(intent(id)) }
        }
    }

    private fun draft(job: Job) = AtomicFile(File(directory, "job-${job.meta.id}.ink"))

    private fun loadJob(): Job? {
        val blob = read(record) ?: return null
        return runCatching {
            val json = JSONObject(String(blob, Charsets.UTF_8))
            val meta = PdfProtocol.Metadata.parse(json.getJSONObject("meta"))
            val file = File(directory, "job-${meta.id}.pdf")
            require(file.isFile)
            Job(meta, Phase.valueOf(json.getString("phase")), file)
        }.getOrNull()
    }

    private fun keep(job: Job) {
        val json = JSONObject().put("meta", job.meta.json()).put("phase", job.phase.name)
        write(record, json.toString().toByteArray(Charsets.UTF_8))
        current = job
    }

    private fun read(file: AtomicFile): ByteArray? = try { file.readFully() } catch (_: java.io.FileNotFoundException) { null }

    private fun write(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
}
