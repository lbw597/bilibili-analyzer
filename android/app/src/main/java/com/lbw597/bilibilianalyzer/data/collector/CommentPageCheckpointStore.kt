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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/** Bounded durable state for one comment sort cursor. Usernames and reply text are intentionally omitted. */
data class CommentPageCheckpoint(
    val nextCursor: Long?,
    val reportedTotal: Long?,
    val pagesFetched: Int,
    val endedExplicitly: Boolean,
    val comments: List<CollectedComment>,
)

interface CommentPageCheckpointStore {
    fun load(workId: UUID, videoAid: Long, commentType: Int, sortMode: Int): CommentPageCheckpoint?
    fun save(workId: UUID, videoAid: Long, commentType: Int, sortMode: Int, checkpoint: CommentPageCheckpoint): Boolean
    fun clearVideo(workId: UUID, videoAid: Long)
    fun clear(workId: UUID)
    fun cancel(workId: UUID)
    fun isExplicitlyCancelled(workId: UUID): Boolean
}

object EmptyCommentPageCheckpointStore : CommentPageCheckpointStore {
    override fun load(workId: UUID, videoAid: Long, commentType: Int, sortMode: Int): CommentPageCheckpoint? = null
    override fun save(workId: UUID, videoAid: Long, commentType: Int, sortMode: Int, checkpoint: CommentPageCheckpoint) = false
    override fun clearVideo(workId: UUID, videoAid: Long) = Unit
    override fun clear(workId: UUID) = Unit
    override fun cancel(workId: UUID) = Unit
    override fun isExplicitlyCancelled(workId: UUID) = false
}

/** App-private, CRC-protected atomic files, isolated by Work UUID/video/type/sort mode. */
class FileCommentPageCheckpointStore(private val privateDirectory: File) : CommentPageCheckpointStore {
    private val directory: Path = privateDirectory.toPath().toAbsolutePath().normalize()

    override fun load(workId: UUID, videoAid: Long, commentType: Int, sortMode: Int): CommentPageCheckpoint? {
        if (!validKey(videoAid, commentType, sortMode) || isExplicitlyCancelled(workId)) return null
        val target = checkpointPath(workId, videoAid, commentType, sortMode)
        return synchronized(workLock(workId)) {
            if (isExplicitlyCancelled(workId) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return@synchronized null
            try {
                val size = Files.size(target)
                if (size !in MIN_FILE_BYTES..MAX_FILE_BYTES.toLong()) {
                    Files.deleteIfExists(target)
                    return@synchronized null
                }
                decode(Files.readAllBytes(target), workId, videoAid, commentType, sortMode)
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
        commentType: Int,
        sortMode: Int,
        checkpoint: CommentPageCheckpoint,
    ): Boolean {
        if (!validKey(videoAid, commentType, sortMode) || isExplicitlyCancelled(workId)) return false
        val bytes = encode(workId, videoAid, commentType, sortMode, checkpoint) ?: return false
        val workDirectory = workDirectory(workId)
        val target = checkpointPath(workId, videoAid, commentType, sortMode)
        return synchronized(workLock(workId)) {
            if (isExplicitlyCancelled(workId)) return@synchronized false
            var temporary: Path? = null
            try {
                Files.createDirectories(workDirectory)
                removeAbandonedTemporaryFiles(workDirectory)
                if (!hasCapacity(workDirectory, target, bytes.size)) return@synchronized false
                temporary = workDirectory.resolve(target.fileName.toString() + "." + UUID.randomUUID() + ".tmp")
                FileOutputStream(temporary.toFile()).use { output ->
                    output.write(bytes)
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

    override fun clearVideo(workId: UUID, videoAid: Long) {
        if (videoAid <= 0) return
        val workDirectory = workDirectory(workId)
        synchronized(workLock(workId)) {
            try {
                if (!Files.isDirectory(workDirectory, LinkOption.NOFOLLOW_LINKS)) return
                val prefix = "$videoAid-"
                Files.newDirectoryStream(workDirectory, "*.cmt").use { entries ->
                    for (entry in entries) if (entry.fileName.toString().startsWith(prefix)) Files.deleteIfExists(entry)
                }
                val empty = Files.newDirectoryStream(workDirectory).use { entries -> !entries.iterator().hasNext() }
                if (empty) Files.deleteIfExists(workDirectory)
            } catch (_: Exception) { }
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
                    for (entry in entries) if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(entry)
                }
                Files.deleteIfExists(workDirectory)
            } catch (_: Exception) { }
        }
    }

    override fun cancel(workId: UUID) {
        CANCELLED_WORK_IDS[cacheKey(workId)] = System.currentTimeMillis()
        pruneCancellationTombstones()
        clear(workId)
    }

    override fun isExplicitlyCancelled(workId: UUID): Boolean {
        val key = cacheKey(workId)
        val cancelledAt = CANCELLED_WORK_IDS[key] ?: return false
        if (System.currentTimeMillis() - cancelledAt <= CANCEL_TOMBSTONE_TTL_MILLIS) return true
        CANCELLED_WORK_IDS.remove(key, cancelledAt)
        return false
    }

    private fun hasCapacity(workDirectory: Path, target: Path, newBytes: Int): Boolean {
        var total = 0L
        Files.newDirectoryStream(workDirectory, "*.cmt").use { entries ->
            for (entry in entries) {
                if (entry == target || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) continue
                val size = try { Files.size(entry) } catch (_: Exception) { return false }
                if (size > MAX_FILE_BYTES) {
                    try { Files.deleteIfExists(entry) } catch (_: Exception) { return false }
                    continue
                }
                total += size
                if (total + newBytes > MAX_BYTES_PER_WORK) return false
            }
        }
        return total + newBytes <= MAX_BYTES_PER_WORK
    }

    private fun removeAbandonedTemporaryFiles(workDirectory: Path) {
        Files.newDirectoryStream(workDirectory, "*.tmp").use { entries ->
            for (entry in entries) try { Files.deleteIfExists(entry) } catch (_: Exception) { }
        }
    }

    private fun pruneCancellationTombstones() {
        val now = System.currentTimeMillis()
        CANCELLED_WORK_IDS.entries.removeIf { now - it.value > CANCEL_TOMBSTONE_TTL_MILLIS }
        if (CANCELLED_WORK_IDS.size > MAX_CANCELLATION_TOMBSTONES) {
            CANCELLED_WORK_IDS.entries.sortedBy { it.value }
                .take(CANCELLED_WORK_IDS.size - MAX_CANCELLATION_TOMBSTONES)
                .forEach { CANCELLED_WORK_IDS.remove(it.key, it.value) }
        }
    }

    private fun encode(
        workId: UUID,
        videoAid: Long,
        commentType: Int,
        sortMode: Int,
        checkpoint: CommentPageCheckpoint,
    ): ByteArray? {
        if (checkpoint.pagesFetched !in 0..MAX_PAGES || checkpoint.comments.size > MAX_COMMENTS ||
            checkpoint.comments.map { it.rpid }.distinct().size != checkpoint.comments.size ||
            checkpoint.nextCursor?.let { it <= 0 } == true || checkpoint.reportedTotal?.let { it < 0 } == true ||
            (checkpoint.endedExplicitly && checkpoint.nextCursor != null)
        ) return null
        val output = ByteArrayOutputStream(minOf(MAX_FILE_BYTES, 4096))
        val data = DataOutputStream(output)
        data.writeInt(MAGIC)
        data.writeInt(VERSION)
        data.writeLong(workId.mostSignificantBits)
        data.writeLong(workId.leastSignificantBits)
        data.writeLong(videoAid)
        data.writeInt(commentType)
        data.writeInt(sortMode)
        data.writeInt(checkpoint.pagesFetched)
        data.writeBoolean(checkpoint.nextCursor != null)
        checkpoint.nextCursor?.let(data::writeLong)
        data.writeBoolean(checkpoint.reportedTotal != null)
        checkpoint.reportedTotal?.let(data::writeLong)
        data.writeBoolean(checkpoint.endedExplicitly)
        data.writeInt(checkpoint.comments.size)
        var replyCount = 0
        for (comment in checkpoint.comments) {
            if (comment.rpid <= 0 || comment.mid < 0 || comment.ctime < 0 || comment.like < 0 || comment.rcount < 0 ||
                comment.replies.any { it.mid < 0 }
            ) return null
            if (comment.replies.size > MAX_REPLIES_PER_COMMENT) return null
            replyCount += comment.replies.size
            if (replyCount > MAX_REPLIES) return null
            data.writeLong(comment.rpid)
            data.writeLong(comment.mid)
            if (!writeText(data, comment.content)) return null
            data.writeLong(comment.ctime)
            data.writeLong(comment.like)
            data.writeLong(comment.rcount)
            data.writeBoolean(comment.upReplied)
            data.writeInt(comment.replies.size)
            comment.replies.forEach { data.writeLong(it.mid) }
            if (output.size() > MAX_FILE_BYTES - CHECKSUM_BYTES) return null
        }
        data.flush()
        val body = output.toByteArray()
        if (body.size + CHECKSUM_BYTES > MAX_FILE_BYTES) return null
        val checksum = CRC32().apply { update(body) }.value.toInt()
        return ByteArrayOutputStream(body.size + CHECKSUM_BYTES).also { encoded ->
            encoded.write(body)
            DataOutputStream(encoded).writeInt(checksum)
        }.toByteArray()
    }

    private fun decode(
        bytes: ByteArray,
        expectedWorkId: UUID,
        expectedVideoAid: Long,
        expectedCommentType: Int,
        expectedSortMode: Int,
    ): CommentPageCheckpoint? {
        if (bytes.size.toLong() !in MIN_FILE_BYTES..MAX_FILE_BYTES.toLong()) return null
        return try {
            val bodySize = bytes.size - CHECKSUM_BYTES
            val expectedChecksum = ByteBuffer.wrap(bytes, bodySize, CHECKSUM_BYTES).int
            if (CRC32().apply { update(bytes, 0, bodySize) }.value.toInt() != expectedChecksum) return null
            DataInputStream(ByteArrayInputStream(bytes, 0, bodySize)).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) return null
                if (input.readLong() != expectedWorkId.mostSignificantBits ||
                    input.readLong() != expectedWorkId.leastSignificantBits || input.readLong() != expectedVideoAid ||
                    input.readInt() != expectedCommentType || input.readInt() != expectedSortMode
                ) return null
                val pages = input.readInt()
                if (pages !in 0..MAX_PAGES) return null
                val nextCursor = if (input.readBoolean()) input.readLong() else null
                val total = if (input.readBoolean()) input.readLong() else null
                val ended = input.readBoolean()
                if (nextCursor?.let { it <= 0 } == true || total?.let { it < 0 } == true || (ended && nextCursor != null)) return null
                val count = input.readInt()
                if (count !in 0..MAX_COMMENTS) return null
                val comments = ArrayList<CollectedComment>(count)
                var replyTotal = 0
                repeat(count) {
                    if (input.available() < COMMENT_FIXED_BYTES) return null
                    val rpid = input.readLong()
                    val mid = input.readLong()
                    val content = readText(input) ?: return null
                    val ctime = input.readLong()
                    val likes = input.readLong()
                    val rcount = input.readLong()
                    val upReplied = input.readBoolean()
                    val perCommentReplies = input.readInt()
                    if (rpid <= 0 || mid < 0 || ctime < 0 || likes < 0 || rcount < 0 ||
                        perCommentReplies !in 0..MAX_REPLIES_PER_COMMENT
                    ) return null
                    replyTotal += perCommentReplies
                    if (replyTotal > MAX_REPLIES || input.available().toLong() < perCommentReplies.toLong() * 8L) return null
                    val replies = List(perCommentReplies) { index ->
                        val replyMid = input.readLong()
                        if (replyMid < 0) return null
                        CollectedCommentReply(rpid = index.toLong(), mid = replyMid, memberName = "", content = "",
                            ctime = 0, like = 0, parentRpid = rpid)
                    }
                    comments += CollectedComment(
                        rpid = rpid, oid = expectedVideoAid, mid = mid, memberName = "", content = content,
                        ctime = ctime, like = likes, rcount = rcount, replies = replies, upReplied = upReplied,
                    )
                }
                if (input.available() != 0 || comments.map { it.rpid }.distinct().size != comments.size) return null
                CommentPageCheckpoint(nextCursor, total, pages, ended, comments)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeText(output: DataOutputStream, text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXT_BYTES) return false
        output.writeInt(bytes.size)
        output.write(bytes)
        return true
    }

    private fun readText(input: DataInputStream): String? {
        val length = input.readInt()
        if (length !in 0..MAX_TEXT_BYTES || length > input.available()) return null
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { null }
    }

    private fun validKey(videoAid: Long, commentType: Int, sortMode: Int) = videoAid > 0 && commentType in 1..32 && sortMode in 1..16
    private fun workDirectory(workId: UUID) = directory.resolve(workId.toString())
    private fun checkpointPath(workId: UUID, videoAid: Long, commentType: Int, sortMode: Int) =
        workDirectory(workId).resolve("$videoAid-$commentType-$sortMode.cmt")
    private fun cacheKey(workId: UUID) = directory.toString() + "|" + workId
    private fun workLock(workId: UUID): Any = LOCKS[(cacheKey(workId).hashCode() and Int.MAX_VALUE) % LOCKS.size]

    private companion object {
        const val MAGIC = 0x434D4350
        const val VERSION = 1
        const val CHECKSUM_BYTES = 4
        const val MIN_FILE_BYTES = 55L
        const val MAX_FILE_BYTES = 16 * 1024 * 1024
        const val MAX_BYTES_PER_WORK = 64L * 1024 * 1024
        const val MAX_COMMENTS = 20_000
        const val MAX_REPLIES = 50_000
        const val MAX_REPLIES_PER_COMMENT = 2_000
        const val MAX_TEXT_BYTES = 16 * 1024
        const val MAX_PAGES = 100_000
        const val COMMENT_FIXED_BYTES = 8L * 5 + 1 + 8
        const val MAX_CANCELLATION_TOMBSTONES = 4096
        const val CANCEL_TOMBSTONE_TTL_MILLIS = 6L * 60L * 60L * 1000L
        val LOCKS = Array(64) { Any() }
        val CANCELLED_WORK_IDS = ConcurrentHashMap<String, Long>()
    }
}
