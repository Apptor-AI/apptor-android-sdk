package com.apptorai.push.internal

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.drawable.AdaptiveIconDrawable
import android.net.Uri
import android.os.Build
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.apptorai.push.ApptorOptions
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Draws an Apptor push.
 *
 * - On `options.notificationChannelId`, created (as `notificationChannelName`,
 *   default importance) when missing.
 * - Small icon and colour from the app's
 *   `com.google.firebase.messaging.default_notification_icon` / `_color`
 *   meta-data, else the app icon.
 * - The image is fetched by [imageFetcher] (https, jpeg/png/gif, 10 MB,
 *   10 s, at most 1024 px) and dropped on any failure. Never on the main
 *   thread: called there, it posts without the image.
 * - Notification tag [TAG] and id `did.hashCode()`, so a redelivered push
 *   replaces its own notification (and alerts only once).
 * - The content intent opens [ApptorTapActivity] with the delivery id and
 *   the link; immutable, one request code per delivery.
 * - Nothing is drawn when the OS would not show it ([osPushAllowed]).
 */
internal object NotificationRenderer {
    const val TAG = "apptor"
    const val ICON_META_DATA = "com.google.firebase.messaging.default_notification_icon"
    const val COLOR_META_DATA = "com.google.firebase.messaging.default_notification_color"

    @Volatile
    var imageFetcher: ImageFetcher = HttpsImageFetcher

    @Volatile
    var isMainThread: () -> Boolean = ::onMainThread

    fun notificationId(deliveryId: String) = deliveryId.hashCode()

    /** True when posted; false when the OS would not show it or posting failed. */
    fun show(context: Context, payload: PushPayload, options: ApptorOptions): Boolean {
        val app = context.applicationContext
        val channelId = options.notificationChannelId
        ensureChannel(app, channelId, options.notificationChannelName)
        if (!osPushAllowed(app, channelId)) {
            ApptorLog.info("notifications are off for this app or its channel; the push was not drawn")
            return false
        }
        val image = payload.image?.let { url ->
            if (isMainThread()) {
                ApptorLog.warn("Apptor.handleMessage called on the main thread; the push is drawn without its image")
                null
            } else {
                try {
                    imageFetcher.fetch(url)
                } catch (e: Exception) {
                    null
                } catch (e: OutOfMemoryError) {
                    null
                }
            }
        }
        val builder = NotificationCompat.Builder(app, channelId)
            .setSmallIcon(smallIcon(app))
            .setContentTitle(payload.title)
            .setContentText(payload.body)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(tapIntent(app, payload))
        color(app)?.let { builder.setColor(it) }
        if (image != null) {
            builder.setLargeIcon(image)
                .setStyle(NotificationCompat.BigPictureStyle().bigPicture(image).bigLargeIcon(null as Bitmap?))
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(payload.body))
        }
        return try {
            app.getSystemService(NotificationManager::class.java)
                .notify(TAG, notificationId(payload.deliveryId), builder.build())
            true
        } catch (e: SecurityException) {
            ApptorLog.warn("the push could not be posted: ${e.message}")
            false
        }
    }

    /**
     * Whether the OS would show it: notifications enabled for the app, on API
     * 33+ (for an app targeting 33+) the POST_NOTIFICATIONS permission, which
     * the app asks for (the SDK never declares or requests it), and the
     * channel not blocked.
     */
    fun osPushAllowed(context: Context, channelId: String): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            context.applicationInfo.targetSdkVersion >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(channelId)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        }
        return true
    }

    private fun ensureChannel(context: Context, id: String, name: String) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(id) != null) return
        manager.createNotificationChannel(NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun tapIntent(context: Context, payload: PushPayload): PendingIntent {
        val intent = Intent(context, ApptorTapActivity::class.java)
            // Its own data, so deliveries whose ids share a hash (the request code) never share one PendingIntent.
            .setData(Uri.fromParts("apptor", payload.deliveryId, null))
            .putExtra(ApptorTapActivity.EXTRA_DELIVERY_ID, payload.deliveryId)
            .putExtra(ApptorTapActivity.EXTRA_LINK, payload.link)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        return PendingIntent.getActivity(
            context,
            notificationId(payload.deliveryId),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun metaData(context: Context) = try {
        context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /**
     * The meta-data icon, else the app icon, else the platform default, each
     * only when [isValidIcon]: on API 26 an adaptive small icon makes the
     * system throw "Bad notification posted" on the app's main thread, later
     * and uncatchably (FCM's own builder guards against it the same way).
     */
    fun smallIcon(context: Context): Int {
        val configured = metaData(context)?.getInt(ICON_META_DATA, 0) ?: 0
        if (isValidIcon(context, configured)) return configured
        val appIcon = context.applicationInfo.icon
        if (isValidIcon(context, appIcon)) return appIcon
        return android.R.drawable.sym_def_app_icon
    }

    private fun isValidIcon(context: Context, id: Int): Boolean {
        if (id == 0 || !resourceExists(context, id)) return false
        if (Build.VERSION.SDK_INT != 26) return true
        return try {
            context.resources.getDrawable(id, null) !is AdaptiveIconDrawable
        } catch (e: Resources.NotFoundException) {
            false
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun color(context: Context): Int? {
        val id = metaData(context)?.getInt(COLOR_META_DATA, 0) ?: 0
        if (id == 0) return null
        return try {
            ContextCompat.getColor(context, id)
        } catch (e: Exception) {
            null
        }
    }

    private fun resourceExists(context: Context, id: Int) = try {
        context.resources.getResourceName(id)
        true
    } catch (e: Exception) {
        false
    }

    private fun onMainThread() = Looper.myLooper() == Looper.getMainLooper()

    fun resetForTesting() {
        imageFetcher = HttpsImageFetcher
        isMainThread = ::onMainThread
    }
}

/** Fetches a notification image; null on any failure. Blocking. */
internal fun interface ImageFetcher {
    fun fetch(url: String): Bitmap?
}

/**
 * The default [ImageFetcher]: https only (a redirect may not leave https),
 * a 2xx answer of type jpeg, png or gif whose decoded format is one of those
 * too (a gif shows its first frame), at most [MAX_BYTES] read (abandoned
 * beyond), all of it within [TIMEOUT_MILLIS], scaled to at most [MAX_SIDE] px
 * on the longest side.
 */
internal object HttpsImageFetcher : ImageFetcher {
    const val TIMEOUT_MILLIS = 10_000L
    const val MAX_BYTES = 10 * 1024 * 1024
    const val MAX_SIDE = 1024

    private val allowedContentTypes = setOf("image/jpeg", "image/jpg", "image/pjpeg", "image/png", "image/gif")
    private val allowedDecodedTypes = setOf("image/jpeg", "image/png", "image/gif")

    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "apptor-push-image").apply { isDaemon = true }
    }

    override fun fetch(url: String): Bitmap? {
        if (!isAllowedUrl(url)) return null
        val connection = AtomicReference<HttpURLConnection?>()
        val future = try {
            pool.submit(Callable { download(url, connection) })
        } catch (e: RejectedExecutionException) {
            return null
        }
        return try {
            future.get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            ApptorLog.info("the push image took longer than ${TIMEOUT_MILLIS / 1000} s; drawn without it")
            future.cancel(true)
            connection.get()?.disconnect()
            null
        } catch (e: ExecutionException) {
            null
        } catch (e: InterruptedException) {
            future.cancel(true)
            connection.get()?.disconnect()
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun download(url: String, holder: AtomicReference<HttpURLConnection?>): Bitmap? {
        val connection = URL(url).openConnection() as? HttpsURLConnection ?: return null
        holder.set(connection)
        try {
            connection.connectTimeout = TIMEOUT_MILLIS.toInt()
            connection.readTimeout = TIMEOUT_MILLIS.toInt()
            connection.instanceFollowRedirects = true // HttpURLConnection never follows a redirect to another protocol
            connection.useCaches = false
            connection.setRequestProperty("Accept", "image/jpeg, image/png, image/gif")
            if (connection.responseCode !in 200..299) return null
            if (!connection.url.protocol.equals("https", ignoreCase = true)) return null
            if (!isAllowedContentType(connection.contentType)) return null
            val length = connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
            if (length != null && length > MAX_BYTES) return null
            val bytes = connection.inputStream.use { readCapped(it, MAX_BYTES) } ?: return null
            return decode(bytes)
        } catch (e: IOException) {
            return null
        } finally {
            connection.disconnect()
        }
    }

    fun isAllowedUrl(url: String): Boolean = try {
        val uri = URI(url)
        uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty()
    } catch (e: URISyntaxException) {
        false
    }

    fun isAllowedContentType(contentType: String?): Boolean =
        contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) in allowedContentTypes

    fun isAllowedDecodedType(mimeType: String?): Boolean = mimeType?.lowercase(Locale.ROOT) in allowedDecodedTypes

    /** All of [input], or null when it is longer than [max] bytes (reading stops there). */
    fun readCapped(input: InputStream, max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > max) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** [width] x [height] scaled down (never up) so the longest side is at most [maxSide]. */
    fun scaledSize(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
        val longest = max(width, height)
        if (longest <= maxSide) return width to height
        val scale = maxSide.toDouble() / longest
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (!isAllowedDecodedType(bounds.outMimeType) || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val (width, height) = scaledSize(decoded.width, decoded.height, MAX_SIDE)
        if (width == decoded.width && height == decoded.height) return decoded
        val scaled = Bitmap.createScaledBitmap(decoded, width, height, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }
}
