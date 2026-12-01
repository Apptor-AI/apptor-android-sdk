package com.apptorai.push.internal

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** What the app told the SDK, and what the SDK last queued. */
internal data class StoredInputs(
    val token: String? = null,
    val tokenType: String? = null,
    val customerId: String? = null,
    val pushConsent: Boolean = false,
    val lastSent: RegistrationState? = null,
    val lastSentAt: Long? = null,
    val lastSentInstallationId: UUID? = null,
    /**
     * The server [lastSent] went to: a hash of the app key and base URL, never
     * the key itself. Another key or base URL is another environment or app,
     * which has never seen this phone, so it registers at once.
     */
    val lastSentTarget: String? = null,
    /** `logout()` ran but its request is not queued yet. Saved with the cleared customer, in one write. */
    val pendingLogout: Boolean = false,
    /** The seq of the logout queued and not yet confirmed; registers wait until it is. */
    val logoutInFlight: Long? = null,
)

/**
 * [StoredInputs] in `noBackupFilesDir/apptor-state.json` (never backed up,
 * like the installation id it belongs to). Only the engine's thread uses it.
 */
internal class EngineStore(context: Context) {
    private val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)

    /** A missing or corrupt file reads as empty. Throws when it exists but cannot be read. */
    @Throws(IOException::class)
    fun load(): StoredInputs {
        val text = AtomicJsonFile.read(file) ?: return StoredInputs()
        return try {
            val json = JSONObject(text)
            StoredInputs(
                token = json.optStringOrNull("token"),
                tokenType = json.optStringOrNull("tokenType"),
                customerId = json.optStringOrNull("customerId"),
                pushConsent = json.optBoolean("pushConsent", false),
                lastSent = json.optJSONObject("lastSent")?.let { RegistrationState.fromJson(it) },
                lastSentAt = if (json.has("lastSentAt")) json.getLong("lastSentAt") else null,
                lastSentInstallationId = json.optStringOrNull("lastSentInstallationId")?.let(UUID::fromString),
                lastSentTarget = json.optStringOrNull("lastSentTarget"),
                pendingLogout = json.optBoolean("pendingLogout", false),
                logoutInFlight = if (json.has("logoutInFlight")) json.getLong("logoutInFlight") else null,
            )
        } catch (e: JSONException) {
            // Not the exception: org.json puts the input text, push token included, in its message.
            ApptorLog.error("push state file corrupt, starting empty")
            StoredInputs()
        } catch (e: IllegalArgumentException) {
            ApptorLog.error("push state file corrupt, starting empty")
            StoredInputs()
        }
    }

    /** False (logged) when it could not be written. */
    fun save(inputs: StoredInputs): Boolean {
        val json = JSONObject()
            .putOpt("token", inputs.token)
            .putOpt("tokenType", inputs.tokenType)
            .putOpt("customerId", inputs.customerId)
            .put("pushConsent", inputs.pushConsent)
            .putOpt("lastSent", inputs.lastSent?.toJson())
            .putOpt("lastSentAt", inputs.lastSentAt)
            .putOpt("lastSentInstallationId", inputs.lastSentInstallationId?.toString())
            .putOpt("lastSentTarget", inputs.lastSentTarget)
            .put("pendingLogout", inputs.pendingLogout)
            .putOpt("logoutInFlight", inputs.logoutInFlight)
        return try {
            AtomicJsonFile.write(file, json.toString())
            true
        } catch (e: IOException) {
            ApptorLog.error("push state not saved", e)
            false
        }
    }

    companion object {
        const val FILE_NAME = "apptor-state.json"
    }
}
