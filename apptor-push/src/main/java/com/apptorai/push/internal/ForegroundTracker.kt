package com.apptorai.push.internal

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * Calls [onForeground] each time the started-activity count goes from 0 to 1,
 * and [onResumed] on every activity resume (the notification-permission
 * dialog only pauses the activity, so a resume is where its answer shows).
 * An activity stopped for a configuration change (a rotation) keeps its
 * place in the count, and its recreated start is not counted again, so a
 * rotation is not a foreground. Main thread only.
 */
internal class ForegroundTracker(
    private val onForeground: () -> Unit,
    private val onResumed: () -> Unit = {},
) : Application.ActivityLifecycleCallbacks {
    private var started = 0
    private var changingConfigurations = 0

    override fun onActivityStarted(activity: Activity) {
        if (changingConfigurations > 0) {
            changingConfigurations-- // the recreated activity of a configuration change
            return
        }
        started++
        if (started == 1) onForeground()
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity.isChangingConfigurations) {
            changingConfigurations++
            return
        }
        if (started > 0) started--
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = onResumed()
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
