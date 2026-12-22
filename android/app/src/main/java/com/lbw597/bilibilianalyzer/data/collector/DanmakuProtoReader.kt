package com.lbw597.bilibilianalyzer.data.collector

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/** Field mapping matches danmaku.Danmaku and danmaku.ProtobufReader. */
data class CollectedDanmaku(
    val id: Long = 0,
    val progress: Long = 0, // milliseconds from video start
    val mode: Long = 0,
    val fontsize: Long = 25,
    val color: Long = 0xFFFFFF,
    val midHash: String = "",
    val content: String = "",
    val ctime: Long = 0,
    val weight: Long = 0,
    val pool: Long = 0,
    val action: String = "",
)

class DanmakuProtoFormatException(message: String) : IllegalArgumentException(message)

/** Strict bounded reader for the DmSegMobileReply protobuf wire format. */
class DanmakuProtoReader(private val data: ByteArray) {
    private var position = 0

    fun parseSegment(): List<CollectedDanmaku> {
        val result = mutableListOf<CollectedDanmaku>()
        while (position < data.size) {
            val (fieldNumber, wireType) = readTag()
            if (fieldNumber == 1 && wireType == WIRE_LENGTH_DELIMITED) {
                val element = DanmakuProtoReader(readLengthDelimited()).parseElement()
                if (element != null) result += element
            } else {
                skipField(wireType)
            }
        }
        return result
    }

    private fun parseElement(): CollectedDanmaku? {
        var item = CollectedDanmaku()
        var hasContent = false
        while (position < data.size) {
            val (fieldNumber, wireType) = readTag()
            when (wireType) {
                WIRE_VARINT -> {
                    val value = readVarint()
                    item = when (fieldNumber) {
                        1 -> item.copy(id = value)
                        2 -> item.copy(progress = value)
                        3 -> item.copy(mode = value)
                        4 -> item.copy(fontsize = value)
                        5 -> item.copy(color = value)
                        8 -> item.copy(ctime = value)
                        9 -> item.copy(weight = value)
                        11 -> item.copy(pool = value)
                        else -> item
                    }
                }
                WIRE_LENGTH_DELIMITED -> {
                    val bytes = readLengthDelimited()
                    val value = bytes.toUtf8ReplacingMalformed()
                    item = when (fieldNumber) {
                        6 -> item.copy(midHash = value)
                        7 -> {
                            hasContent = true
                            item.copy(content = value)
                        }
                        10 -> item.copy(action = value)
                        else -> item
                    }
                }
                WIRE_FIXED64, WIRE_FIXED32 -> skipField(wireType)
                else -> throw DanmakuProtoFormatException("Unsupported protobuf wire type $wireType")
            }
        }
        return item.takeIf { hasContent }
    }

    private fun readTag(): Pair<Int, Int> {
        val tag = readVarint()
        if (tag <= 0 || tag ushr 3 > Int.MAX_VALUE) malformed("invalid tag")
        val field = (tag ushr 3).toInt()
        val wireType = (tag and 7).toInt()
        if (field == 0) malformed("zero field number")
        return field to wireType
    }

    private fun readVarint(): Long {
        var result = 0L
        for (index in 0 until MAX_VARINT_BYTES) {
            if (position >= data.size) malformed("truncated varint")
            val byte = data[position++].toInt() and 0xFF
            if (index == 9 && (byte and 0xFE) != 0) malformed("varint overflows 64 bits")
            result = result or ((byte and 0x7F).toLong() shl (index * 7))
            if ((byte and 0x80) == 0) return result
        }
        malformed("varint exceeds 10 bytes")
    }

    private fun readLengthDelimited(): ByteArray {
        val encodedLength = readVarint()
        if (encodedLength < 0 || encodedLength > data.size - position) malformed("invalid length-delimited field")
        val length = encodedLength.toInt()
        val result = data.copyOfRange(position, position + length)
        position += length
        return result
    }

    private fun skipField(wireType: Int) {
        when (wireType) {
            WIRE_VARINT -> readVarint()
            WIRE_FIXED64 -> skipBytes(FIXED64_BYTES)
            WIRE_LENGTH_DELIMITED -> readLengthDelimited()
            WIRE_FIXED32 -> skipBytes(FIXED32_BYTES)
            else -> malformed("unsupported protobuf wire type $wireType")
        }
    }

    private fun skipBytes(length: Int) {
        if (length > data.size - position) malformed("truncated fixed-width field")
        position += length
    }

    private fun malformed(reason: String): Nothing =
        throw DanmakuProtoFormatException("Invalid danmaku protobuf at offset $position: $reason")

    private companion object {
        const val MAX_VARINT_BYTES = 10
        const val FIXED64_BYTES = 8
        const val FIXED32_BYTES = 4
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH_DELIMITED = 2
        const val WIRE_FIXED32 = 5
    }
}

/** Python danmaku._decode_segment: empty/JSON is unavailable, gzip is unwrapped, raw protobuf passes through. */
fun decodeDanmakuSegment(raw: ByteArray): ByteArray? {
    if (raw.isEmpty() || raw[0] == '{'.code.toByte()) return null
    return try {
        GZIPInputStream(ByteArrayInputStream(raw)).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    } catch (_: IOException) {
        raw
    }
}

/** A segment spans 360 seconds; indexes start at one and even a zero-length video has one segment. */
fun danmakuSegmentCount(durationSeconds: Long): Int {
    require(durationSeconds >= 0)
    val roundedUp = durationSeconds / 360L + if (durationSeconds % 360L == 0L) 0 else 1
    val segments = maxOf(1L, roundedUp)
    require(segments <= Int.MAX_VALUE) { "duration has too many danmaku segments" }
    return segments.toInt()
}

private fun ByteArray.toUtf8ReplacingMalformed(): String =
    toString(Charsets.UTF_8) // JVM decoder uses U+FFFD for malformed input, matching Python errors="replace".
