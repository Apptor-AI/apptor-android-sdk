package com.apptorai.push

import android.content.Context
import android.net.Uri

/**
 * Asked first when a notification tap carries a link, on the main thread.
 * Return true when the app opened [url] itself; false lets the SDK start
 * your launcher activity with [url] as its `intent.data`.
 *
 * [context] is a wrapper over the application context (not an activity):
 * every `startActivity` / `startActivities` through it adds
 * `Intent.FLAG_ACTIVITY_NEW_TASK`, so the activity you start opens in your
 * app's own task. Add `FLAG_ACTIVITY_CLEAR_TOP` or other flags yourself if
 * you need them. Do not keep it, or cast it to an Activity.
 */
fun interface ApptorUrlHandler {
    fun open(context: Context, url: Uri): Boolean
}
