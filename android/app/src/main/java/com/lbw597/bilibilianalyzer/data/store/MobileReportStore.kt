package com.lbw597.bilibilianalyzer.data.store

import com.lbw597.bilibilianalyzer.MobileReport
import com.lbw597.bilibilianalyzer.MobileReportDecoder
import com.lbw597.bilibilianalyzer.ReportSummary
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Public metadata is read from the manifest without opening any report payload. */
data class StoredMobileReport(
    val storageKey: String,
    val reportId: String,
    val contentHash: String,
    val exportedAt: String,
    val seriesNumber: Long?,
    val seriesName: String,
    val collectorStatus: String,
    val sizeBytes: Int,
    val summary: ReportSummary,
)

internal data class StoredCompletedCollectionReport(
    val metadata: StoredMobileReport,
    val report: MobileReport,
)

class MobileReportConflictException(message: String) : IllegalStateException(message)
class MobileReportStoreException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Stores validated JSON atomically; callers must pass a child of Android Context.filesDir. */
class MobileReportStore(private val privateDirectory: File) {
    private val directory: Path = privateDirectory.toPath().toAbsolutePath().normalize()

    /** Validate and persist a report; same report ID and bytes return the existing index row. */
    fun save(json: ByteArray): StoredMobileReport {
        if (json.size > MobileReportDecoder.MAX_BYTES) {
            throw MobileReportStoreException("Report exceeds the 8 MiB limit")
        }
        val payload = json.copyOf()
        val report = try {
            MobileReportDecoder.decode(payload)
        } catch (error: RuntimeException) {
            throw MobileReportStoreException("Report is invalid: ${error.message}", error)
        }
        val hash = sha256(payload)
        return withStoreLock {
            val entries = readIndex()
            val previous = entries.firstOrNull { it.reportId == report.reportId }
            if (previous != null) {
                if (previous.contentHash != hash) {
                    throw MobileReportConflictException(
                        "report_id '${report.reportId}' already exists with different content",
                    )
                }
                readPayload(previous) // Do not claim idempotent success for a broken index reference.
                return@withStoreLock previous
            }

            val storageKey = UUID.randomUUID().toString()
            val entry = report.toStoredMetadata(storageKey, hash, payload.size)
            val payloadPath = payloadPath(storageKey)
            val tempPayloadPath = directory.resolve("$storageKey.json.tmp")
            writeAtomic(tempPayloadPath, payloadPath, payload)
            try {
                writeIndex(entries + entry)
            } catch (error: Exception) {
                try {
                    Files.deleteIfExists(payloadPath)
                } catch (cleanupError: Exception) {
                    error.addSuppressed(cleanupError)
                }
                throw error
            }
            entry
        }
    }

    /** Lists index metadata only; report JSON files are not opened or decoded. */
    fun list(): List<StoredMobileReport> = withStoreLock { readIndex().toList() }

    /** Reopens and validates the stored JSON after process restart. */
    fun load(storageKey: String): MobileReport = withStoreLock {
        val entry = readIndex().firstOrNull { it.storageKey == storageKey }
            ?: throw NoSuchElementException("Stored report does not exist")
        MobileReportDecoder.decode(readPayload(entry))
    }

    /** Finds a completed collection written by the specified Work UUID. */
    internal fun findCompletedCollection(reportId: String, sourceRunId: String): StoredCompletedCollectionReport? =
        withStoreLock {
            val entry = readIndex().firstOrNull { it.reportId == reportId } ?: return@withStoreLock null
            if (entry.collectorStatus !in setOf("complete", "unknown")) return@withStoreLock null
            val report = MobileReportDecoder.decode(readPayload(entry))
            if (report.reportId != reportId || report.sourceRunId != sourceRunId ||
                report.collectorStatus !in setOf("complete", "unknown")
            ) return@withStoreLock null
            StoredCompletedCollectionReport(entry, report)
        }

    /** Removes the manifest row atomically, then deletes the unreferenced private payload. */
    fun delete(storageKey: String): Boolean = withStoreLock {
        requireSafeStorageKey(storageKey)
        val entries = readIndex()
        val entry = entries.firstOrNull { it.storageKey == storageKey } ?: return@withStoreLock false
        writeIndex(entries.filterNot { it.storageKey == storageKey })
        try {
            Files.deleteIfExists(payloadPath(entry.storageKey))
        } catch (error: Exception) {
            throw MobileReportStoreException("Index entry was removed but payload cleanup failed", error)
        }
        true
    }

    private fun MobileReport.toStoredMetadata(storageKey: String, hash: String, size: Int) =
        StoredMobileReport(
            storageKey = storageKey,
            reportId = reportId,
            contentHash = hash,
            exportedAt = exportedAt,
            seriesNumber = seriesNumber,
            seriesName = seriesName,
            collectorStatus = collectorStatus,
            sizeBytes = size,
            summary = summary,
        )

    private fun readPayload(entry: StoredMobileReport): ByteArray {
        val file = payloadPath(entry.storageKey)
        val size = try { Files.size(file) } catch (error: Exception) {
            throw MobileReportStoreException("Stored report payload is unavailable", error)
        }
        if (size > MobileReportDecoder.MAX_BYTES || size != entry.sizeBytes.toLong()) {
            throw MobileReportStoreException("Stored report payload size does not match the index")
        }
        val bytes = try { Files.readAllBytes(file) } catch (error: Exception) {
            throw MobileReportStoreException("Stored report payload cannot be read", error)
        }
        if (sha256(bytes) != entry.contentHash) {
            throw MobileReportStoreException("Stored report payload hash does not match the index")
        }
        return bytes
    }

    private fun readIndex(): List<StoredMobileReport> {
        val indexPath = directory.resolve(INDEX_NAME)
        if (!Files.exists(indexPath)) return emptyList()
        val size = Files.size(indexPath)
        if (size > MAX_INDEX_BYTES) throw MobileReportStoreException("Report index exceeds its size limit")
        val bytes = Files.readAllBytes(indexPath)
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: Exception) {
            throw MobileReportStoreException("Report index is not valid UTF-8", error)
        }
        val lines = text.split('\n')
        if (lines.firstOrNull() != INDEX_HEADER) throw MobileReportStoreException("Unsupported report index format")
        val rows = lines.drop(1).filter { it.isNotEmpty() }
        if (rows.size > MAX_REPORTS) throw MobileReportStoreException("Report index has too many entries")
        val entries = rows.map(::parseIndexRow)
        if (entries.map { it.storageKey }.toSet().size != entries.size ||
            entries.map { it.reportId }.toSet().size != entries.size
        ) throw MobileReportStoreException("Report index contains duplicate entries")
        return entries
    }

    private fun parseIndexRow(line: String): StoredMobileReport {
        val fields = line.split('\t')
        if (fields.size != INDEX_FIELD_COUNT) throw MobileReportStoreException("Malformed report index row")
        val key = fields[0]
        requireSafeStorageKey(key)
        val reportId = decodeField(fields[1])
        val hash = fields[2]
        if (!HASH_PATTERN.matches(hash)) throw MobileReportStoreException("Malformed report hash")
        val exportedAt = decodeField(fields[3])
        val seriesName = decodeField(fields[4])
        val seriesNumber: Long? = if (fields[5] == "-") {
            null
        } else {
            fields[5].toLongOrNull()?.takeIf { it > 0 }
                ?: throw MobileReportStoreException("Malformed series number")
        }
        val status = fields[6]
        if (status !in setOf("complete", "partial", "unknown")) {
            throw MobileReportStoreException("Malformed collector status")
        }
        val size = parseNonNegativeInt(fields[7], "size").also {
            if (it > MobileReportDecoder.MAX_BYTES) throw MobileReportStoreException("Indexed report exceeds 8 MiB")
        }
        val summary = ReportSummary(
            videos = parseNonNegativeLong(fields[8], "videos"),
            comments = parseNonNegativeLong(fields[9], "comments"),
            subReplies = parseNonNegativeLong(fields[10], "sub replies"),
            danmaku = parseNonNegativeLong(fields[11], "danmaku"),
            views = parseNonNegativeLong(fields[12], "views"),
        )
        return StoredMobileReport(key, reportId, hash, exportedAt, seriesNumber, seriesName, status, size, summary)
    }

    private fun writeIndex(entries: List<StoredMobileReport>) {
        if (entries.size > MAX_REPORTS) throw MobileReportStoreException("Report store is full")
        val text = buildString {
            append(INDEX_HEADER).append('\n')
            entries.forEach { entry ->
                append(entry.storageKey).append('\t')
                append(encodeField(entry.reportId)).append('\t')
                append(entry.contentHash).append('\t')
                append(encodeField(entry.exportedAt)).append('\t')
                append(encodeField(entry.seriesName)).append('\t')
                append(entry.seriesNumber?.toString() ?: "-").append('\t')
                append(entry.collectorStatus).append('\t')
                append(entry.sizeBytes).append('\t')
                append(entry.summary.videos).append('\t')
                append(entry.summary.comments).append('\t')
                append(entry.summary.subReplies).append('\t')
                append(entry.summary.danmaku).append('\t')
                append(entry.summary.views).append('\n')
            }
        }
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > MAX_INDEX_BYTES) throw MobileReportStoreException("Report index exceeds its size limit")
        val indexPath = directory.resolve(INDEX_NAME)
        writeAtomic(directory.resolve("$INDEX_NAME.tmp"), indexPath, bytes)
    }

    private fun writeAtomic(temp: Path, target: Path, bytes: ByteArray) {
        try {
            FileOutputStream(temp.toFile()).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (error: AtomicMoveNotSupportedException) {
                throw MobileReportStoreException("Private storage does not support atomic replacement", error)
            }
        } catch (error: Exception) {
            try { Files.deleteIfExists(temp) } catch (cleanupError: Exception) { error.addSuppressed(cleanupError) }
            if (error is MobileReportStoreException) throw error
            throw MobileReportStoreException("Atomic report write failed", error)
        }
    }

    private fun payloadPath(storageKey: String): Path {
        requireSafeStorageKey(storageKey)
        return directory.resolve("$storageKey.json")
    }

    private fun requireSafeStorageKey(storageKey: String) {
        if (!STORAGE_KEY_PATTERN.matches(storageKey)) throw MobileReportStoreException("Invalid storage key")
    }

    private fun encodeField(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeField(value: String): String = try {
        val bytes = Base64.getUrlDecoder().decode(value)
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (error: Exception) {
        throw MobileReportStoreException("Malformed encoded index field", error)
    }

    private fun parseNonNegativeLong(value: String, label: String): Long =
        value.toLongOrNull()?.takeIf { it >= 0 } ?: throw MobileReportStoreException("Malformed $label count")

    private fun parseNonNegativeInt(value: String, label: String): Int =
        value.toIntOrNull()?.takeIf { it >= 0 } ?: throw MobileReportStoreException("Malformed $label value")

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun <T> withStoreLock(action: () -> T): T {
        try {
            Files.createDirectories(directory)
            val lockKey = directory.toFile().canonicalPath
            val processLock = processLocks.computeIfAbsent(lockKey) { ReentrantLock() }
            return processLock.withLock {
                FileChannel.open(directory.resolve(LOCK_NAME), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                    val fileLock = channel.lock()
                    try { action() } finally { fileLock.release() }
                }
            }
        } catch (error: MobileReportStoreException) {
            throw error
        } catch (error: MobileReportConflictException) {
            throw error
        } catch (error: Exception) {
            throw MobileReportStoreException("Private report store operation failed", error)
        }
    }

    private companion object {
        const val INDEX_NAME = "index.tsv"
        const val LOCK_NAME = ".store.lock"
        const val INDEX_HEADER = "bilibili-mobile-report-index\t1"
        const val INDEX_FIELD_COUNT = 13
        const val MAX_REPORTS = 10_000
        const val MAX_INDEX_BYTES = 4 * 1024 * 1024
        val STORAGE_KEY_PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        val HASH_PATTERN = Regex("^[0-9a-f]{64}$")
        val processLocks = ConcurrentHashMap<String, ReentrantLock>()
    }
}
