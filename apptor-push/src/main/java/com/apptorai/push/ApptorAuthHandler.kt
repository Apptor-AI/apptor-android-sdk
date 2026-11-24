package com.apptorai.push

/**
 * Gives a signed identity token for [customerId], or null when there is none.
 *
 * Called on a background thread right before each register that carries a
 * customer is sent (not when it is queued), so a queued register always
 * gets a fresh token. It may block, for example on a network call, for up
 * to 10 seconds; after that, or if it throws, the register is sent without
 * an identity token and a warning is logged. The token is never logged.
 */
fun interface ApptorAuthHandler {
    fun identityToken(customerId: String): String?
}
