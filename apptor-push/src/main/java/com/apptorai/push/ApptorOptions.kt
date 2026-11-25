package com.apptorai.push

/**
 * Kept for compatibility; it no longer changes anything. Every environment
 * is served by the same public gateway, which picks the environment from the
 * app key's prefix (`pk.<env>.…`): use the app key of the environment you
 * want.
 */
enum class ApptorEnvironment { PRODUCTION, STAGING, DEVELOPMENT }

/** How much the SDK writes to Logcat (tag `ApptorPush`). Messages never contain the push token or the identity token. */
enum class LogLevel { DEBUG, INFO, WARN, ERROR, NONE }

/**
 * @property environment no effect: the app key decides the environment (see [ApptorEnvironment]).
 * @property baseUrl the push API base, including its `push/v1` prefix. Unset, the SDK uses the
 *   public gateway `https://apptor-apim.azure-api.net/push/v1`; set it only to reach another
 *   server (a local backend, a proxy).
 * @property authHandler gives a signed identity token for a customer id; sent as `X-Apptor-Identity`.
 *   Under the backend's default app setting (identity mode `required`) a
 *   customer is linked, and receives pushes, only with a valid token: see
 *   [ApptorAuthHandler].
 * @property urlHandler asked first when a notification tap carries a link.
 * @property notificationChannelId the channel Apptor notifications are posted to.
 * @property notificationChannelName that channel's user-visible name.
 * @property logLevel the lowest level written to Logcat.
 *
 * From Java, use [Builder] (`new ApptorOptions.Builder().baseUrl(...).build()`);
 * the constructor's overloads only cover leading arguments.
 */
data class ApptorOptions @JvmOverloads constructor(
    val environment: ApptorEnvironment = ApptorEnvironment.PRODUCTION,
    val baseUrl: String? = null,
    val authHandler: ApptorAuthHandler? = null,
    val urlHandler: ApptorUrlHandler? = null,
    val notificationChannelId: String = "promotions",
    val notificationChannelName: String = "Promotions",
    val logLevel: LogLevel = LogLevel.WARN,
) {
    /** Builds [ApptorOptions] one setting at a time, for Java callers. Unset settings keep their defaults. */
    class Builder {
        private var options = ApptorOptions()

        // Explicit return types: a public API never exposes an inferred one.
        fun environment(value: ApptorEnvironment): Builder = apply { options = options.copy(environment = value) }
        fun baseUrl(value: String?): Builder = apply { options = options.copy(baseUrl = value) }
        fun authHandler(value: ApptorAuthHandler?): Builder = apply { options = options.copy(authHandler = value) }
        fun urlHandler(value: ApptorUrlHandler?): Builder = apply { options = options.copy(urlHandler = value) }
        fun notificationChannelId(value: String): Builder = apply { options = options.copy(notificationChannelId = value) }
        fun notificationChannelName(value: String): Builder = apply { options = options.copy(notificationChannelName = value) }
        fun logLevel(value: LogLevel): Builder = apply { options = options.copy(logLevel = value) }
        fun build(): ApptorOptions = options
    }
}
