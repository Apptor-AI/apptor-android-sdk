package com.apptorai.push.internal

import com.apptorai.push.ApptorEnvironment

/**
 * The per-environment base URLs of the public push API, each including the
 * `push/v1` prefix; request paths (`devices`, `events`, ...) are relative
 * to it.
 *
 * TODO(Task 5.1): the real addresses are not decided yet. Until then they
 * are null, exactly as in the iOS SDK (`Endpoints.swift`), and the app must
 * pass `ApptorOptions.baseUrl`.
 */
internal object Endpoints {
    val development: String? = null
    val staging: String? = null
    val production: String? = null

    fun url(environment: ApptorEnvironment): String? = when (environment) {
        ApptorEnvironment.DEVELOPMENT -> development
        ApptorEnvironment.STAGING -> staging
        ApptorEnvironment.PRODUCTION -> production
    }
}
