package com.lbw597.bilibilianalyzer.data.collector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class DanmakuSegmentCheckpointStoreTest {
    @Test
    fun atomicallyPersistsBoundedSegmentPayloadScopedByWorkVideoCidAndSegment() {
        val firstWorkId = UUID.randomUUID()
        val secondWorkId = UUID.randomUUID()
        val temp = Files.createTempDirectory("danmaku-segment-checkpoint-test").toFile()
        try {
            val store = FileDanmakuSegmentCheckpointStore(temp)
            val item = CollectedDanmaku(
                id = 987,
                progress = 1_200,
                mode = 1,
                color = 0xFFFFFF,
                midHash = "must-not-be-persisted",
                content = "synthetic danmaku",
                ctime = 1_700_000_000,
                pool = 0,
                action = "must-not-be-persisted",
            )
            assertTrue(store.save(firstWorkId, 101, 201, 1, listOf(item)))
            assertTrue(store.save(firstWorkId, 101, 201, 2, emptyList()))
            assertTrue(store.save(secondWorkId, 101, 201, 1, listOf(item)))

            val restored = store.load(firstWorkId, 101, 201, 1)
            assertEquals(listOf(item.copy(id = 0, midHash = "", ctime = 0, action = "")), restored)
            assertEquals(emptyList<CollectedDanmaku>(), store.load(firstWorkId, 101, 201, 2))
            assertNull(store.load(firstWorkId, 101, 202, 1))
            assertNull(store.load(firstWorkId, 102, 201, 1))
            assertEquals(listOf(item.copy(id = 0, midHash = "", ctime = 0, action = "")),
                store.load(secondWorkId, 101, 201, 1))

            val corrupted = temp.toPath().resolve(firstWorkId.toString()).resolve("101-201-1.seg")
            assertTrue(Files.size(corrupted) <= 4L * 1024L * 1024L)
            val validButTampered = Files.readAllBytes(corrupted)
            validButTampered[55] = (validButTampered[55].toInt() xor 1).toByte()
            Files.write(corrupted, validButTampered)
            assertNull(store.load(firstWorkId, 101, 201, 1))
            assertEquals(emptyList<CollectedDanmaku>(), store.load(firstWorkId, 101, 201, 2))
            assertEquals(listOf(item.copy(id = 0, midHash = "", ctime = 0, action = "")),
                store.load(secondWorkId, 101, 201, 1))

            assertFalse(store.save(firstWorkId, 101, 201, 3,
                listOf(CollectedDanmaku(content = "x".repeat(64 * 1024 + 1)))))
            assertFalse(store.save(firstWorkId, 101, 201, 4,
                List(65) { CollectedDanmaku(content = "x".repeat(64 * 1024)) }))
            assertFalse(store.save(firstWorkId, 101, 201, 5, List(50_001) { CollectedDanmaku() }))
            store.cancel(secondWorkId)
            assertNull(store.load(secondWorkId, 101, 201, 1))
            assertFalse(store.save(secondWorkId, 101, 201, 1, listOf(item)))
            assertEquals(emptyList<CollectedDanmaku>(), store.load(firstWorkId, 101, 201, 2))
            val firstWorkDirectory = temp.toPath().resolve(firstWorkId.toString())
            repeat(511) { index ->
                Files.write(firstWorkDirectory.resolve("bounded-$index.seg"), byteArrayOf(0))
            }
            assertFalse(store.save(firstWorkId, 101, 201, 6, emptyList()))
            store.clear(firstWorkId)
            assertNull(store.load(firstWorkId, 101, 201, 2))
        } finally {
            temp.deleteRecursively()
        }
    }
}
