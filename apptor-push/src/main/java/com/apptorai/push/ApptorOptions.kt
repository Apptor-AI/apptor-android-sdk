package com.apptorai.push

/** Which Apptor push API the SDK talks to when [ApptorOptions.baseUrl] is not set. */
enum class ApptorEnvironment { PRODUCTION, STAGING, DEVELOPMENT }

/** How much the SDK writes to Logcat (tag `ApptorPush`). Messages never contain the push token or the identity token. */
enum class LogLevel { DEBUG, INFO, WARN, ERROR, NONE }

/**
 * @property environment the push API used when [baseUrl] is not set.
 * @property baseUrl the push API base, including its `push/v1` prefix. Overrides [environment].
 * @property authHandler gives a signed identity token for a customer id; sent as `X-Apptor-Identity`.
 * @property urlHandler asked first when a notification tap carries a link.
 * @property notificationChannelId the channel Apptor notifications are posted to.
 * @property notificationChannelName that channel's user-visible name.
 * @property logLevel the lowest level written to Logcat.
 */
data class ApptorOptions(
    val environment: ApptorEnvironment = ApptorEnvironment.PRODUCTION,
    val baseUrl: String? = null,
    val authHandler: ApptorAuthHandler? = null,
    val urlHandler: ApptorUrlHandler? = null,
    val notificationChannelId: String = "promotions",
    val notificationChannelName: String = "Promotions",
    val logLevel: LogLevel = LogLevel.WARN,
)
