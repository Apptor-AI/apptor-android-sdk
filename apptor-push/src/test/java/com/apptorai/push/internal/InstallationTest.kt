package com.apptorai.push.internal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Collections
import java.util.UUID
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class InstallationTest {
    private lateinit var context: Context
    private lateinit var file: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        file = File(context.noBackupFilesDir, Installation.FILE_NAME)
        file.delete()
    }

    @Test
    fun idIsStableAcrossCalls() {
        val first = Installation.id(context)
        assertEquals(first, Installation.id(context))
        assertEquals(first, Installation.id(context))
    }

    @Test
    fun idIsNewAfterTheNoBackupFileIsDeleted() {
        val first = Installation.id(context)
        assertTrue(file.exists())
        file.delete()
        assertNotEquals(first, Installation.id(context))
    }

    @Test
    fun idAndSeqLiveInTheNoBackupFileNotSharedPreferences() {
        val id = Installation.id(context)
        Installation.nextSeq(context)
        val stored = JSONObject(file.readText())
        assertEquals(id.toString(), stored.getString("id"))
        assertEquals(1L, stored.getLong("seq"))
        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        assertFalse(prefsDir.listFiles().orEmpty().any { it.readText().contains(id.toString()) })
    }

    @Test
    fun nextSeqCountsOneTwoThreeFromTheFileEachTime() {
        // Nothing is cached in memory: each call reads the file, exactly as a
        // fresh process would after a restart.
        assertEquals(1L, Installation.nextSeq(context))
        assertEquals(1L, JSONObject(file.readText()).getLong("seq"))
        assertEquals(2L, Installation.nextSeq(context))
        // Simulate another process having written the file: it is re-read.
        val id = Installation.id(context)
        file.writeText(JSONObject().put("id", id.toString()).put("seq", 2L).toString())
        assertEquals(3L, Installation.nextSeq(context))
        assertEquals(id, Installation.id(context))
    }

    @Test
    fun seqRestartsWithANewInstallation() {
        Installation.nextSeq(context)
        Installation.nextSeq(context)
        file.delete()
        assertEquals(1L, Installation.nextSeq(context))
    }

    @Test
    fun raiseSeqToMovesTheCounterUpButNeverDown() {
        Installation.nextSeq(context) // 1
        assertEquals(10L, Installation.raiseSeqTo(context, 10))
        assertEquals(11L, Installation.nextSeq(context))
        assertEquals(11L, Installation.raiseSeqTo(context, 5))
        assertEquals(12L, Installation.nextSeq(context))
    }

    @Test
    fun aCorruptFileStartsANewInstallation() {
        file.parentFile?.mkdirs()
        file.writeText("{not json")
        val id = Installation.id(context)
        assertEquals(id, Installation.id(context))
        assertEquals(1L, Installation.nextSeq(context))
    }

    @Test
    fun writesLeaveNoTemporaryFiles() {
        repeat(5) { Installation.nextSeq(context) }
        val leftovers = context.noBackupFilesDir.listFiles().orEmpty()
            .filter { it.name.endsWith(".tmp") }
        assertTrue(leftovers.toString(), leftovers.isEmpty())
    }

    @Test
    fun concurrentNextSeqNeverHandsOutTheSameValueTwice() {
        Installation.id(context)
        val seen = Collections.synchronizedList(mutableListOf<Long>())
        (1..8).map { thread { repeat(25) { seen += Installation.nextSeq(context) } } }.forEach { it.join() }
        assertEquals((1L..200L).toList(), seen.sorted())
    }

    @Test
    fun idIsAUuid() {
        val id = Installation.id(context)
        assertEquals(id, UUID.fromString(id.toString()))
    }

    @Test
    fun resyncAboveTheSentSeqRaisesTheCounterPastTheAnswer() {
        repeat(3) { Installation.nextSeq(context) } // counter 3, the newest write sent 3
        assertEquals(51L, Installation.resyncSeq(context, answered = 50, sent = 3))
        assertEquals(52L, Installation.nextSeq(context))
    }

    @Test
    fun resyncBelowTheSentSeqLowersTheCounterToTheAnswerPlusOne() {
        Installation.raiseSeqTo(context, 2_000)
        assertEquals(2_001L, Installation.nextSeq(context))
        assertEquals(6L, Installation.resyncSeq(context, answered = 5, sent = 2_001))
        assertEquals(7L, Installation.nextSeq(context))
    }

    @Test
    fun aLateAnswerToAnOlderWriteNeverMovesTheCounter() {
        repeat(7) { Installation.nextSeq(context) } // sent 7
        repeat(3) { Installation.nextSeq(context) } // newer writes 8..10
        assertEquals(null, Installation.resyncSeq(context, answered = 3, sent = 7))
        assertEquals(null, Installation.resyncSeq(context, answered = 50, sent = 7))
        assertEquals(11L, Installation.nextSeq(context))
    }

    @Test
    fun anEqualAnswerIsNotAResync() {
        repeat(4) { Installation.nextSeq(context) }
        assertEquals(null, Installation.resyncSeq(context, answered = 4, sent = 4))
        assertEquals(5L, Installation.nextSeq(context))
    }
}
