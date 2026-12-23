package com.lbw597.bilibilianalyzer.data.collector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class CommentPageCheckpointStoreTest {
    @Test
    fun roundTripIsolatedByWorkVideoTypeAndModeAndOmitsUnneededNamesAndReplyText() {
        val workId = UUID.randomUUID()
        val otherWorkId = UUID.randomUUID()
        val root = Files.createTempDirectory("comment-page-checkpoint-test").toFile()
        try {
            val store = FileCommentPageCheckpointStore(root)
            val reply = CollectedCommentReply(91, 70, "private-name", "private-reply", 11, 3, 10)
            val comment = CollectedComment(10, 100, 20, "private-name", "synthetic body", 123, 5, 1,
                listOf(reply), upReplied = true)
            val checkpoint = CommentPageCheckpoint(25, 90, 4, false, listOf(comment))
            assertTrue(store.save(workId, 100, 1, 2, checkpoint))

            val reopened = FileCommentPageCheckpointStore(root)
            val loaded = reopened.load(workId, 100, 1, 2)!!
            assertEquals(25L, loaded.nextCursor)
            assertEquals(90L, loaded.reportedTotal)
            assertEquals(4, loaded.pagesFetched)
            assertEquals("synthetic body", loaded.comments.single().content)
            assertEquals("", loaded.comments.single().memberName)
            assertEquals(listOf(70L), loaded.comments.single().replies.map { it.mid })
            assertEquals("", loaded.comments.single().replies.single().content)
            assertNull(reopened.load(workId, 101, 1, 2))
            assertNull(reopened.load(workId, 100, 2, 2))
            assertNull(reopened.load(workId, 100, 1, 3))
            assertNull(reopened.load(otherWorkId, 100, 1, 2))

            reopened.clearVideo(workId, 100)
            assertNull(reopened.load(workId, 100, 1, 2))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun workCapacityRejectsTheNewVideoAndRetainsPreviouslySavedPages() {
        val workId = UUID.randomUUID()
        val root = Files.createTempDirectory("comment-page-work-capacity-test").toFile()
        try {
            val store = FileCommentPageCheckpointStore(root)
            val text = "x".repeat(16 * 1024)
            val checkpoint = CommentPageCheckpoint(2, 1000, 1, false,
                List(900) { index -> CollectedComment(index + 1L, 100, 2, "", text, 3, 4, 0) })
            for (aid in 100L..103L) assertTrue(store.save(workId, aid, 1, 2, checkpoint))

            assertFalse(store.save(workId, 104, 1, 2, checkpoint))
            assertEquals(900, store.load(workId, 100, 1, 2)?.comments?.size)
            assertNull(store.load(workId, 104, 1, 2))
            val totalBytes = root.resolve(workId.toString()).listFiles()!!.sumOf { it.length() }
            assertTrue(totalBytes <= 64L * 1024 * 1024)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptedAndOversizedCheckpointIsRejectedAndCancelledWorkCannotWrite() {
        val workId = UUID.randomUUID()
        val root = Files.createTempDirectory("comment-page-checkpoint-corrupt-test").toFile()
        try {
            val store = FileCommentPageCheckpointStore(root)
            val checkpoint = CommentPageCheckpoint(2, 1, 1, false,
                listOf(CollectedComment(1, 100, 2, "name", "body", 3, 4, 0)))
            assertTrue(store.save(workId, 100, 1, 2, checkpoint))
            val target = root.toPath().resolve(workId.toString()).resolve("100-1-2.cmt")
            val bytes = Files.readAllBytes(target)
            bytes[bytes.lastIndex - 1] = (bytes[bytes.lastIndex - 1].toInt() xor 0x40).toByte()
            Files.write(target, bytes)
            assertNull(store.load(workId, 100, 1, 2))

            Files.createDirectories(target.parent)
            Files.write(target, ByteArray(16 * 1024 * 1024 + 1))
            assertNull(store.load(workId, 100, 1, 2))
            assertFalse(store.save(workId, 100, 1, 2,
                checkpoint.copy(comments = listOf(checkpoint.comments.single().copy(content = "x".repeat(16 * 1024 + 1))))))
            assertFalse(store.save(workId, 100, 1, 2,
                checkpoint.copy(comments = List(20_001) { checkpoint.comments.single().copy(rpid = it.toLong() + 1) })))
            assertFalse(store.save(workId, 100, 1, 2,
                checkpoint.copy(comments = List(2) { checkpoint.comments.single() })))

            assertFalse(store.isExplicitlyCancelled(workId))
            store.cancel(workId)
            assertTrue(store.isExplicitlyCancelled(workId))
            assertFalse(store.save(workId, 100, 1, 2, checkpoint))
            assertNull(store.load(workId, 100, 1, 2))
        } finally {
            root.deleteRecursively()
        }
    }
}
