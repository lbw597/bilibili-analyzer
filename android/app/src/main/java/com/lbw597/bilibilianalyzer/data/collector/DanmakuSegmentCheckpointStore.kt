package com.lbw597.bilibilianalyzer.data.collector

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Internal cache for successfully parsed danmaku segments. Empty lists are valid cached results. */
interface DanmakuSegmentCheckpointStore {
    fun load(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int): List<CollectedDanmaku>?
    fun save(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int, items: List<CollectedDanmaku>): Boolean
    fun clear(workId: UUID)
    fun cancel(workId: UUID)
}

object EmptyDanmakuSegmentCheckpointStore : DanmakuSegmentCheckpointStore {
    override fun load(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int): List<CollectedDanmaku>? = null
    override fun save(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int, items: List<CollectedDanmaku>) = false
    override fun clear(workId: UUID) = Unit
    override fun cancel(workId: UUID) = Unit
}

/** App-private atomic cache; its payload omits ids, hashes, timestamps, weights, and actions. */
class FileDanmakuSegmentCheckpointStore(private val privateDirectory: File) : DanmakuSegmentCheckpointStore {
    private val directory: Path = privateDirectory.toPath().toAbsolutePath().normalize()

    override fun load(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int): List<CollectedDanmaku>? {
        if (!validKey(videoAid, cid, segmentIndex)) return null
        if (isCancelled(workId)) return null
        val target = segmentPath(workId, videoAid, cid, segmentIndex)
        return synchronized(workLock(workId)) {
            if (isCancelled(workId)) return@synchronized null
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return@synchronized null
            try {
                val size = Files.size(target)
                if (size !in MIN_SEGMENT_BYTES..MAX_SEGMENT_BYTES.toLong()) {
                    Files.deleteIfExists(target)
                    return@synchronized null
                }
                decode(Files.readAllBytes(target), workId, videoAid, cid, segmentIndex)
                    ?: run { Files.deleteIfExists(target); null }
            } catch (_: Exception) {
                try { Files.deleteIfExists(target) } catch (_: Exception) { }
                null
            }
        }
    }

    override fun save(
        workId: UUID,
        videoAid: Long,
        cid: Long,
        segmentIndex: Int,
        items: List<CollectedDanmaku>,
    ): Boolean {
        if (!validKey(videoAid, cid, segmentIndex) || isCancelled(workId)) return false
        val payload = encode(workId, videoAid, cid, segmentIndex, items) ?: return false
        val workDirectory = workDirectory(workId)
        val target = segmentPath(workId, videoAid, cid, segmentIndex)
        return synchronized(workLock(workId)) {
            if (isCancelled(workId)) return@synchronized false
            var temporary: Path? = null
            try {
                Files.createDirectories(workDirectory)
                removeAbandonedTemporaryFiles(workDirectory)
                if (!hasCapacity(workDirectory, target, payload.size)) return@synchronized false
                temporary = workDirectory.resolve(target.fileName.toString() + "." + UUID.randomUUID() + ".tmp")
                FileOutputStream(temporary.toFile()).use { output ->
                    output.write(payload)
                    output.fd.sync()
                }
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    return@synchronized false
                }
                temporary = null
                true
            } catch (_: Exception) {
                false
            } finally {
                temporary?.let { try { Files.deleteIfExists(it) } catch (_: Exception) { } }
            }
        }
    }

    override fun clear(workId: UUID) {
        val workDirectory = workDirectory(workId)
        synchronized(workLock(workId)) {
            try {
                if (!Files.isDirectory(workDirectory, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(workDirectory)
                    return
                }
                Files.newDirectoryStream(workDirectory).use { entries ->
                    for (entry in entries) deleteTree(entry)
                }
                Files.deleteIfExists(workDirectory)
            } catch (_: Exception) {
                // Cache cleanup must never fail collection/report persistence.
            }
        }
    }

    /** Explicit UI cancellation clears now and blocks a concurrently finishing fetch from restoring files. */
    override fun cancel(workId: UUID) {
        CANCELLED_WORK_IDS.add(cacheKey(workId))
        clear(workId)
    }

    internal fun isExplicitlyCancelled(workId: UUID): Boolean = isCancelled(workId)

    private fun encode(
        workId: UUID,
        videoAid: Long,
        cid: Long,
        segmentIndex: Int,
        items: List<CollectedDanmaku>,
    ): ByteArray? {
        if (items.size > MAX_ITEMS_PER_SEGMENT) return null
        val output = ByteArrayOutputStream(minOf(MAX_SEGMENT_BYTES, 4096))
        val data = DataOutputStream(output)
        data.writeInt(MAGIC)
        data.writeInt(VERSION)
        data.writeLong(workId.mostSignificantBits)
        data.writeLong(workId.leastSignificantBits)
        data.writeLong(videoAid)
        data.writeLong(cid)
        data.writeInt(segmentIndex)
        data.writeInt(items.size)
        for (item in items) {
            val text = item.content.toByteArray(Charsets.UTF_8)
            if (text.size > MAX_TEXT_BYTES || output.size().toLong() + RECORD_FIXED_BYTES + text.size > MAX_SEGMENT_BYTES) {
                return null
            }
            data.writeLong(item.progress)
            data.writeLong(item.mode)
            data.writeLong(item.color)
            data.writeLong(item.pool)
            data.writeInt(text.size)
            data.write(text)
        }
        data.flush()
        val body = output.toByteArray()
        if (body.size.toLong() + CHECKSUM_BYTES > MAX_SEGMENT_BYTES) return null
        val crc = CRC32().apply { update(body) }.value.toInt()
        val encoded = ByteArrayOutputStream(body.size + CHECKSUM_BYTES)
        encoded.write(body)
        DataOutputStream(encoded).writeInt(crc)
        return encoded.toByteArray()
    }

    private fun decode(
        bytes: ByteArray,
        expectedWorkId: UUID,
        expectedVideoAid: Long,
        expectedCid: Long,
        expectedSegmentIndex: Int,
    ): List<CollectedDanmaku>? {
        if (bytes.size.toLong() !in MIN_SEGMENT_BYTES..MAX_SEGMENT_BYTES.toLong()) return null
        return try {
            val bodySize = bytes.size - CHECKSUM_BYTES
            val expectedChecksum = ByteBuffer.wrap(bytes, bodySize, CHECKSUM_BYTES).int
            if (CRC32().apply { update(bytes, 0, bodySize) }.value.toInt() != expectedChecksum) return null
            DataInputStream(ByteArrayInputStream(bytes, 0, bodySize)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                if (input.readLong() != expectedWorkId.mostSignificantBits ||
                    input.readLong() != expectedWorkId.leastSignificantBits ||
                    input.readLong() != expectedVideoAid || input.readLong() != expectedCid ||
                    input.readInt() != expectedSegmentIndex
                ) return null
                val count = input.readInt()
                if (count !in 0..MAX_ITEMS_PER_SEGMENT) return null
                val result = ArrayList<CollectedDanmaku>(count)
                repeat(count) {
                    val progress = input.readLong()
                    val mode = input.readLong()
                    val color = input.readLong()
                    val pool = input.readLong()
                    val textLength = input.readInt()
                    if (textLength !in 0..MAX_TEXT_BYTES || textLength > input.available()) return null
                    val textBytes = ByteArray(textLength)
                    input.readFully(textBytes)
                    val content = Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(textBytes)).toString()
                    result += CollectedDanmaku(progress = progress, mode = mode, color = color, pool = pool, content = content)
                }
                if (input.available() != 0) null else result
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasCapacity(workDirectory: Path, target: Path, newBytes: Int): Boolean {
        var segmentCount = 0
        var totalBytes = 0L
        if (Files.isDirectory(workDirectory, LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(workDirectory, "*.seg").use { entries ->
                for (entry in entries) {
                    if (entry == target || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) continue
                    val size = try { Files.size(entry) } catch (_: Exception) { return false }
                    if (size > MAX_SEGMENT_BYTES) {
                        try { Files.deleteIfExists(entry) } catch (_: Exception) { return false }
                        continue
                    }
                    segmentCount++
                    if (segmentCount >= MAX_SEGMENTS_PER_WORK) return false
                    totalBytes += size
                    if (totalBytes + newBytes > MAX_BYTES_PER_WORK) return false
                }
            }
        }
        return segmentCount < MAX_SEGMENTS_PER_WORK && totalBytes + newBytes <= MAX_BYTES_PER_WORK
    }

    private fun removeAbandonedTemporaryFiles(workDirectory: Path) {
        Files.newDirectoryStream(workDirectory, "*.tmp").use { entries ->
            for (entry in entries) try { Files.deleteIfExists(entry) } catch (_: Exception) { }
        }
    }

    private fun deleteTree(path: Path) {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { entries -> for (entry in entries) deleteTree(entry) }
        }
        Files.deleteIfExists(path)
    }

    private fun validKey(videoAid: Long, cid: Long, segmentIndex: Int) = videoAid > 0 && cid > 0 && segmentIndex > 0

    private fun workDirectory(workId: UUID) = directory.resolve(workId.toString())

    private fun isCancelled(workId: UUID) = cacheKey(workId) in CANCELLED_WORK_IDS

    private fun cacheKey(workId: UUID) = directory.toString() + "|" + workId

    private fun segmentPath(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int) =
        workDirectory(workId).resolve("$videoAid-$cid-$segmentIndex.seg")

    private fun workLock(workId: UUID): Any = LOCKS.computeIfAbsent(directory.toString() + "|" + workId) { Any() }

    private companion object {
        const val MAGIC = 0x444D5347
        const val VERSION = 1
        const val MIN_SEGMENT_BYTES = 52L
        const val MAX_SEGMENT_BYTES = 4 * 1024 * 1024
        const val MAX_BYTES_PER_WORK = 32L * 1024 * 1024
        const val MAX_SEGMENTS_PER_WORK = 512
        const val MAX_ITEMS_PER_SEGMENT = 50_000
        const val MAX_TEXT_BYTES = 64 * 1024
        const val RECORD_FIXED_BYTES = 36L
        const val CHECKSUM_BYTES = 4
        val LOCKS = ConcurrentHashMap<String, Any>()
        val CANCELLED_WORK_IDS = ConcurrentHashMap.newKeySet<String>()
    }
}
