package com.apptorai.push.internal

import com.apptorai.push.ApptorEnvironment
import com.apptorai.push.ApptorOptions

/**
 * The base URL of the public push API, including the `push/v1` prefix;
 * request paths (`devices`, `events`, ...) are relative to it.
 *
 * Every environment is served by the same public gateway: it picks the
 * environment from the app key's prefix (`pk.<env>.…`), so the app key, not
 * [ApptorEnvironment], decides which backend a request reaches. The same is
 * true of the iOS SDK (`Endpoints.swift`).
 */
internal object Endpoints {
    const val GATEWAY = "https://apptor-apim.azure-api.net/push/v1"

    @Suppress("UNUSED_PARAMETER") // kept so a per-environment address can return without an API change
    fun url(environment: ApptorEnvironment): String = GATEWAY

    /** [ApptorOptions.baseUrl] when set (trimmed, not blank), else the gateway. */
    fun baseUrl(options: ApptorOptions): String =
        options.baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: url(options.environment)
}
