package com.apptorai.push

import android.content.Context
import android.net.Uri

/**
 * Asked first when a notification tap carries a link. Return true when the
 * app opened [url] itself; false lets the SDK open it.
 */
fun interface ApptorUrlHandler {
    fun open(context: Context, url: Uri): Boolean
}
