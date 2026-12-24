package com.lbw597.bilibilianalyzer.data.store

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MobileReportStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun savesSafelyAndRestoresAfterStoreRecreation() {
        val directory = temporaryFolder.newFolder("private-reports")
        val json = reportJson()
        val store = MobileReportStore(directory)

        val metadata = store.save(json)

        assertEquals("synthetic-report-101-v1", metadata.reportId)
        assertNotEquals(metadata.reportId, metadata.storageKey)
        assertTrue(metadata.storageKey.matches(Regex("^[0-9a-f-]{36}$")))
        assertEquals(json.size, metadata.sizeBytes)
        assertEquals(1, store.list().size)
        assertEquals(metadata, MobileReportStore(directory).list().single())
        assertEquals(metadata.reportId, MobileReportStore(directory).load(metadata.storageKey).reportId)
        assertTrue(Files.isRegularFile(directory.toPath().resolve("${metadata.storageKey}.json")))
        assertTrue(Files.isRegularFile(directory.toPath().resolve("index.tsv")))
    }

    @Test
    fun identicalImportIsIdempotentAndChangedSameIdConflicts() {
        val directory = temporaryFolder.newFolder("idempotent")
        val store = MobileReportStore(directory)
        val original = reportJson()
        val first = store.save(original)
        val repeated = store.save(original.copyOf())
        assertEquals(first, repeated)
        assertEquals(1, store.list().size)

        val changed = String(original, Charsets.UTF_8)
            .replace("合成作者", "另一位作者")
            .toByteArray(Charsets.UTF_8)
        assertThrows(MobileReportConflictException::class.java) { store.save(changed) }
        assertEquals(listOf(first), store.list())
        assertEquals("合成作者", store.load(first.storageKey).videos.single().ownerName)
    }

    @Test
    fun completedCollectionLookupLoadsOnlyMatchingValidatedTerminalReports() {
        val directory = temporaryFolder.newFolder("completed-work-lookup")
        val store = MobileReportStore(directory)
        val workId = java.util.UUID.randomUUID()
        val reportId = "android-work-$workId"
        val sourceRunId = "android-work-run-$workId"
        val partial = reportJson()
            .toString(Charsets.UTF_8)
            .replace("synthetic-report-101-v1", reportId)
            .replace("synthetic-run-101", sourceRunId)
            .replace("\"collector_status\":\"complete\"", "\"collector_status\":\"partial\"")
            .toByteArray(Charsets.UTF_8)
        store.save(partial)
        assertEquals(null, store.findCompletedCollection(reportId, sourceRunId))

        val completeWorkId = java.util.UUID.randomUUID()
        val completeId = "android-work-$completeWorkId"
        val completeRunId = "android-work-run-$completeWorkId"
        val complete = reportJson()
            .toString(Charsets.UTF_8)
            .replace("synthetic-report-101-v1", completeId)
            .replace("synthetic-run-101", completeRunId)
            .toByteArray(Charsets.UTF_8)
        val metadata = store.save(complete)

        val restored = store.findCompletedCollection(completeId, completeRunId)
        assertEquals(metadata, restored?.metadata)
        assertEquals(completeId, restored?.report?.reportId)
        assertEquals(completeRunId, restored?.report?.sourceRunId)
        assertEquals("complete", restored?.report?.collectorStatus)
        assertEquals(null, store.findCompletedCollection(completeId, "different-work"))
    }

    @Test
    fun rejectsOversizeAndInvalidInputWithoutWritingPayloadOrIndex() {
        val directory = temporaryFolder.newFolder("rejected")
        val store = MobileReportStore(directory)
        assertThrows(MobileReportStoreException::class.java) {
            store.save(ByteArray(8 * 1024 * 1024 + 1))
        }
        assertTrue(directory.listFiles().isNullOrEmpty())
        assertThrows(MobileReportStoreException::class.java) { store.save("not JSON".toByteArray()) }
        assertTrue(directory.listFiles().isNullOrEmpty())
    }

    @Test
    fun listUsesOnlyIndexAndDeleteRemovesIndexAndPayload() {
        val directory = temporaryFolder.newFolder("index-only")
        val store = MobileReportStore(directory)
        val entry = store.save(reportJson())
        Files.delete(directory.toPath().resolve("${entry.storageKey}.json"))

        // Listing is an index operation and stays available even when a payload is missing.
        assertEquals(listOf(entry), store.list())
        assertThrows(MobileReportStoreException::class.java) { store.load(entry.storageKey) }
        assertTrue(store.delete(entry.storageKey))
        assertTrue(store.list().isEmpty())
        assertFalse(store.delete(entry.storageKey))
    }

    @Test
    fun concurrentStoreInstancesKeepIndexRowsAcrossAtomicReplacements() {
        val directory = temporaryFolder.newFolder("atomic-index")
        val first = MobileReportStore(directory)
        val second = MobileReportStore(directory)
        first.save(reportJson())
        val another = String(reportJson(), Charsets.UTF_8)
            .replace("synthetic-report-101-v1", "synthetic-report-102-v1")
            .toByteArray(Charsets.UTF_8)
        val secondMetadata = second.save(another)

        val restored = MobileReportStore(directory).list()
        assertEquals(2, restored.size)
        assertTrue(restored.any { it.reportId == "synthetic-report-102-v1" })
        assertTrue(restored.all { it.storageKey != secondMetadata.reportId })
    }

    private fun reportJson(): ByteArray =
        """
        {
          "schema_version":"1.0",
          "kind":"bilibili-analyzer.mobile-report",
          "report_id":"synthetic-report-101-v1",
          "exported_at":"2026-12-21T10:00:00+08:00",
          "source":{
            "run_id":"synthetic-run-101",
            "series":{"number":101,"name":"合成期"},
            "generated_at_raw":"2026-12-21 10:00",
            "timezone":null,
            "collector_status":"complete",
            "completed_videos":1,
            "planned_videos":1
          },
          "summary":{"videos":1,"comments":2,"sub_replies":1,"danmaku":1,"views":1234},
          "videos":[{
            "aid":"1001","bvid":null,"title":"合成视频","owner_name":"合成作者",
            "bilibili_url":null,"duration_seconds":120,
            "collection":{"strategy":"time","completeness":"partial","reported_total":10},
            "metrics":{"views":1234,"comments":2,"sub_replies":1,"danmaku":1,"danmaku_density_per_minute":0.5},
            "sentiment":{
              "method":"dictionary","model_id":null,"model_revision":null,"context":"comment_only",
              "counts":{"positive":1,"neutral":1,"negative":0},
              "classified_comments":2,"abstained_comments":0,"unprocessed_comments":0,
              "total_comments":2,"coverage_ratio":1
            },
            "top_comments":[{"text":"合成评论摘录","likes":2,"replies":1}],
            "peaks":[{"second":30,"density_per_6_seconds":1,"samples":["合成弹幕"],"bilibili_url":null}]
          }]
        }
        """.trimIndent().toByteArray(Charsets.UTF_8)
}
