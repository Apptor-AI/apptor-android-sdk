package com.apptorai.push.internal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.apptorai.push.LogLevel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ApptorLogTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        listOf(RequestQueue.FILE_NAME, Installation.FILE_NAME, ReceiveConfig.FILE_NAME)
            .forEach { File(context.noBackupFilesDir, it).delete() }
        ApptorLog.resetForTesting()
        ShadowLog.reset()
    }

    @After
    fun tearDown() = ApptorLog.resetForTesting()

    private fun logs() = ShadowLog.getLogsForTag(ApptorLog.TAG)

    private fun corruptQueueAndInstallation() {
        File(context.noBackupFilesDir, RequestQueue.FILE_NAME).writeText("not json")
        File(context.noBackupFilesDir, Installation.FILE_NAME).writeText("not json")
        RequestQueue(context).pending()
        Installation.id(context)
    }

    @Test
    fun theQueueAndInstallationLogThroughApptorLogAtTheDefaultLevel() {
        corruptQueueAndInstallation()
        assertTrue(logs().any { it.msg.contains("push queue file corrupt") })
        assertTrue(logs().any { it.msg.contains("installation file is corrupt") })
    }

    @Test
    fun levelNoneSilencesEverything() {
        ApptorLog.level = LogLevel.NONE
        ApptorLog.debug("d")
        ApptorLog.info("i")
        ApptorLog.warn("w")
        ApptorLog.error("e", RuntimeException())
        corruptQueueAndInstallation()
        assertTrue(ShadowLog.getLogs().isEmpty())
    }

    @Test
    fun aColdProcessUsesTheLevelTheLastInitializeSaved() {
        ReceiveConfig.save(context, ReceiveConfig(baseUrl = "https://x", appKey = "k", logLevel = LogLevel.NONE))
        ApptorLog.adoptSavedLevel(context)
        ApptorLog.error("e")
        assertTrue(logs().isEmpty())
    }

    @Test
    fun aSavedLevelNeverOverridesTheOneInitializeSetInThisProcess() {
        ReceiveConfig.save(context, ReceiveConfig(baseUrl = "https://x", appKey = "k", logLevel = LogLevel.NONE))
        ApptorLog.level = LogLevel.ERROR
        ApptorLog.adoptSavedLevel(context)
        assertEquals(LogLevel.ERROR, ApptorLog.level)
    }

    @Test
    fun withNothingSavedAColdProcessLogsAtWarn() {
        ApptorLog.adoptSavedLevel(context)
        ApptorLog.info("hidden")
        ApptorLog.warn("shown")
        assertEquals(listOf("shown"), logs().map { it.msg })
    }
}
