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
    const val OK = 1
    const val WAITING = 2
    const val MISSING = 3
    const val REJECTED = 0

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

    data class Stroke(val page: Int, val points: List<Float>)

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

    fun encodeInk(strokes: List<Stroke>, pages: Int): ByteArray {
        validateInk(strokes, pages)
        val all = JSONArray()
        for (stroke in strokes) {
            val coordinates = JSONArray()
            for (point in stroke.points) coordinates.put(kotlin.math.round(point * 100_000) / 100_000.0)
            all.put(JSONObject().put("page", stroke.page).put("points", coordinates))
        }
        return JSONObject().put("strokes", all).toString().toByteArray(Charsets.UTF_8)
            .also { require(it.size <= MAX_INK) }
    }

    fun decodeInk(bytes: ByteArray, pages: Int): List<Stroke> {
        require(bytes.size in 1..MAX_INK)
        val all = JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("strokes")
        require(all.length() <= MAX_STROKES)
        val strokes = List(all.length()) { index ->
            val item = all.getJSONObject(index)
            val page = item.get("page")
            require(page is Int)
            val coordinates = item.getJSONArray("points")
            require(coordinates.length() in 2..(MAX_STROKE_POINTS * 2))
            Stroke(page, List(coordinates.length()) { p ->
                val coordinate = coordinates.get(p)
                require(coordinate is Number)
                val value = coordinate.toDouble()
                require(value.isFinite() && value in 0.0..1.0)
                value.toFloat()
            })
        }
        validateInk(strokes, pages)
        return strokes
    }

    private fun validateInk(strokes: List<Stroke>, pages: Int) {
        require(strokes.size <= MAX_STROKES && strokes.sumOf { it.points.size / 2 } <= MAX_POINTS)
        for (stroke in strokes) {
            require(stroke.page in 0 until pages && stroke.points.size in 2..(MAX_STROKE_POINTS * 2) &&
                stroke.points.size % 2 == 0 && stroke.points.all { it.isFinite() && it in 0f..1f })
        }
    }
}
