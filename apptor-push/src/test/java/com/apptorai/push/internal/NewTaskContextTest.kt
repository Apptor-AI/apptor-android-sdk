package com.apptorai.push.internal

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NewTaskContextTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun startActivityAddsNewTaskAndKeepsTheCallersFlags() {
        val original = Intent(Intent.ACTION_VIEW, Uri.parse("myapp://x")).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        NewTaskContext(app).startActivity(original)

        val started = shadowOf(app).nextStartedActivity
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertEquals(Uri.parse("myapp://x"), started.data)
        assertEquals(0, original.flags and Intent.FLAG_ACTIVITY_NEW_TASK) // the caller's intent is not changed
    }

    @Test
    fun startActivityWithOptionsAddsNewTask() {
        NewTaskContext(app).startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("myapp://y")), null)
        assertTrue(shadowOf(app).nextStartedActivity.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }
}
