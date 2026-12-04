package com.andrew.pensnap

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal object PdfProtocol {
    const val SERVICE = "_pensnap-pdf._tcp."
    const val MAX_PDF = 25 * 1024 * 1024
    const val MAX_INK = 4 * 1024 * 1024
    const val MAX_STROKES = 1_600
    const val MAX_POINTS = 100_000
    const val MAX_STROKE_POINTS = 4_096
    const val MAX_TEXT = 400
    const val OK = 1
    const val WAITING = 2
    const val MISSING = 3
    const val REJECTED = 0
    const val UPDATE_REQUIRED = 4

    private val magic = "PSDF".toByteArray(Charsets.US_ASCII)
    private const val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    data class Metadata(val id: String, val name: String, val pages: Int, val bytes: Int, val sha256: String) {
        fun json() = JSONObject().put("id", id).put("name", name).put("pages", pages)
            .put("bytes", bytes).put("sha256", sha256)

        companion object {
            fun parse(json: JSONObject): Metadata {
                fun integer(key: String): Int {
                    val value = json.get(key)
                    require(value is Int)
                    return value
                }
                val id = json.getString("id")
                val name = json.getString("name")
                val pages = integer("pages")
                val bytes = integer("bytes")
                val sha256 = json.getString("sha256")
                require(validId(id) && name.toByteArray(Charsets.UTF_8).size in 5..196 &&
                    name.endsWith(".pdf") && name.none { it.isISOControl() || it in "/\\:" } &&
                    name != "..pdf" && name != "...pdf" &&
                    pages in 1..200 && bytes in 1..MAX_PDF && sha256.matches(Regex("[0-9a-f]{64}")))
                return Metadata(id, name, pages, bytes, sha256)
            }
        }
    }

    sealed interface Mark {
        val page: Int
        data class Stroke(
            override val page: Int, val points: List<Float>, val rgb: Int = 0xC21F30,
            val width: Float? = null, val alpha: Int = 255
        ) : Mark
        data class Label(
            override val page: Int, val x: Float, val y: Float,
            val text: String, val rgb: Int, val size: Float
        ) : Mark
    }

    fun validId(id: String): Boolean = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    fun code(bytes: ByteArray): String {
        val result = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                result.append(alphabet[buffer shr bits])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return result.chunked(4).joinToString("-")
    }

    fun readHeader(input: DataInputStream): Char {
        require(input.fixed(4).contentEquals(magic))
        return input.readUnsignedByte().toChar()
    }

    fun DataInputStream.fixed(size: Int): ByteArray = ByteArray(size).also { readFully(it) }

    fun DataInputStream.frame(limit: Int): ByteArray {
        val size = readInt()
        require(size in 1..limit)
        return fixed(size)
    }

    fun DataInputStream.document(file: File, size: Int): String {
        require(size in 1..MAX_PDF)
        val digest = MessageDigest.getInstance("SHA-256")
        file.outputStream().buffered().use { output ->
            val buffer = ByteArray(64 * 1024)
            var remaining = size
            while (remaining != 0) {
                val amount = minOf(remaining, buffer.size)
                readFully(buffer, 0, amount)
                output.write(buffer, 0, amount)
                digest.update(buffer, 0, amount)
                remaining -= amount
            }
        }
        return hex(digest.digest())
    }

    fun DataOutputStream.status(code: Int) { writeByte(code); flush() }

    fun DataOutputStream.frame(bytes: ByteArray) {
        writeInt(bytes.size)
        write(bytes)
        flush()
    }

    fun encodeInk(marks: List<Mark>, pages: Int): ByteArray {
        validateInk(marks, pages)
        val entries = JSONArray()
        for (mark in marks) {
            val entry = JSONObject().put("page", mark.page)
            when (mark) {
                is Mark.Stroke -> {
                    val points = JSONArray()
                    mark.points.forEach { points.put(compact(it)) }
                    entry.put("type", "stroke").put("points", points).put("rgb", mark.rgb)
                        .put("width", compact(mark.width ?: .004f)).put("alpha", mark.alpha)
                }
                is Mark.Label -> entry.put("type", "text").put("text", mark.text).put("x", compact(mark.x))
                    .put("y", compact(mark.y)).put("rgb", mark.rgb).put("size", compact(mark.size))
            }
            entries.put(entry)
        }
        return JSONObject().put("revision", 2).put("marks", entries).toString().toByteArray(Charsets.UTF_8)
            .also { require(it.size <= MAX_INK) }
    }

    fun decodeInk(bytes: ByteArray, pages: Int): List<Mark> {
        require(bytes.size in 1..MAX_INK)
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        val revision = json.optInt("revision", 1)
        require(revision in 1..2)
        val all = json.getJSONArray(if (revision == 1) "strokes" else "marks")
        require(all.length() <= MAX_STROKES)
        var pointCount = 0
        val marks = List(all.length()) { index ->
            val item = all.getJSONObject(index)
            val page = integer(item, "page")
            val type = if (revision == 1) "stroke" else item.getString("type")
            when (type) {
                "stroke" -> {
                    val coordinates = item.getJSONArray("points")
                    require(coordinates.length() in 2..(MAX_STROKE_POINTS * 2))
                    pointCount += coordinates.length() / 2
                    require(pointCount <= MAX_POINTS)
                    val points = List(coordinates.length()) { p -> number(coordinates.get(p), 0f..1f) }
                    if (revision == 1) Mark.Stroke(page, points)
                    else Mark.Stroke(page, points, integer(item, "rgb"),
                        number(item.get("width"), .0001f..0.08f), integer(item, "alpha"))
                }
                "text" -> Mark.Label(page, number(item.get("x"), 0f..1f), number(item.get("y"), 0f..1f),
                    item.getString("text"), integer(item, "rgb"), number(item.get("size"), .005f..0.10f))
                else -> error("Unknown PDF markup type")
            }
        }
        validateInk(marks, pages)
        return marks
    }

    fun isRichInk(bytes: ByteArray): Boolean = JSONObject(String(bytes, Charsets.UTF_8)).optInt("revision", 1) == 2

    private fun compact(value: Float): Double = kotlin.math.round(value * 100_000) / 100_000.0

    private fun integer(json: JSONObject, key: String): Int {
        val value = json.get(key)
        require(value is Int)
        return value
    }

    private fun number(raw: Any, limits: ClosedFloatingPointRange<Float>): Float {
        require(raw is Number)
        val value = raw.toFloat()
        require(value.isFinite() && value in limits)
        return value
    }

    private fun validateInk(marks: List<Mark>, pages: Int) {
        require(marks.size <= MAX_STROKES)
        var total = 0
        for (mark in marks) {
            require(mark.page in 0 until pages)
            when (mark) {
                is Mark.Stroke -> {
                    total += mark.points.size / 2
                    require(total <= MAX_POINTS && mark.points.size in 2..(MAX_STROKE_POINTS * 2) &&
                        mark.points.size % 2 == 0 && mark.points.all { it.isFinite() && it in 0f..1f })
                    require(mark.rgb in 0..0xFFFFFF && mark.alpha in 1..255 &&
                        (mark.width == null || mark.width.isFinite() && mark.width in .0001f..0.08f))
                }
                is Mark.Label -> require(mark.text.isNotBlank() && mark.text.length <= MAX_TEXT &&
                    mark.text.none { it.isISOControl() && it != '\n' && it != '\t' } &&
                    mark.rgb in 0..0xFFFFFF && mark.size.isFinite() && mark.size in .005f..0.10f &&
                    mark.x.isFinite() && mark.x in 0f..1f && mark.y.isFinite() && mark.y in 0f..1f)
            }
        }
    }
}
