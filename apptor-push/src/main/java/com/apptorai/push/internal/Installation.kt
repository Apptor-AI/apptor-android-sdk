package com.apptorai.push.internal

import android.content.Context
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The installation id and the per-installation write counter `seq`, kept
 * together in one file, `noBackupFilesDir/apptor-installation.json`, so they
 * are always read and written as a pair. Never `SharedPreferences`: Auto
 * Backup would copy it to a new phone, which would then share this phone's id.
 *
 * The backend orders device writes by `seq` alone, so for a given id it only
 * ever goes up. A new id (missing or corrupt file) restarts it at 0.
 *
 * Nothing is cached in memory: every call reads the file under a process-wide
 * lock, so the app thread and a WorkManager worker never hand out the same seq.
 * All three functions throw [IOException] when the file cannot be read or
 * written; a seq that was not persisted is never returned.
 */
internal object Installation {
    const val FILE_NAME = "apptor-installation.json"
    private const val TAG = "ApptorPush"

    private data class Stored(val id: UUID, val seq: Long)

    private val lock = Any()

    @Throws(IOException::class)
    fun id(context: Context): UUID = synchronized(lock) { load(context).id }

    /** Increments `seq`, persists it, and returns the new value (1 first). */
    @Throws(IOException::class)
    fun nextSeq(context: Context): Long = synchronized(lock) {
        val next = load(context).let { it.copy(seq = it.seq + 1) }
        save(context, next)
        next.seq
    }

    /**
     * Sets the counter to `max(current, atLeast)` and returns it, so the next
     * [nextSeq] is above [atLeast]. Never lowers it. Used by the register flow
     * after the backend answers with a stored seq above the one sent.
     */
    @Throws(IOException::class)
    fun raiseSeqTo(context: Context, atLeast: Long): Long = synchronized(lock) {
        val current = load(context)
        if (atLeast > current.seq) {
            save(context, current.copy(seq = atLeast))
            atLeast
        } else {
            current.seq
        }
    }

    /**
     * Resyncs to the backend's stored seq after a write [sent] whose answer
     * [answered] did not match, but only while [sent] is still the newest seq
     * handed out: once a newer write exists its own answer decides, and this
     * returns null without touching the counter (so a late answer never
     * lowers the counter under a newer write). Returns the seq to resend with.
     *
     * - Answered above [sent] (the write was stale): `max(current, answered) + 1`.
     * - Answered below [sent] (an unverified seq more than the backend's window
     *   above its stored one was refused): `answered + 1`, the one case where
     *   the counter goes down.
     */
    @Throws(IOException::class)
    fun resyncSeq(context: Context, answered: Long, sent: Long): Long? = synchronized(lock) {
        val current = load(context)
        if (current.seq != sent || answered == sent) return null
        val next = if (answered > sent) maxOf(current.seq, answered) + 1 else maxOf(answered, 0) + 1
        save(context, current.copy(seq = next))
        next
    }

    private fun file(context: Context) = File(context.noBackupFilesDir, FILE_NAME)

    /** Caller holds the lock. */
    private fun load(context: Context): Stored {
        val text = AtomicJsonFile.read(file(context)) // throws only if unreadable
        if (text != null) {
            parse(text)?.let { return it }
            Log.e(TAG, "installation file is corrupt, starting a new installation")
        }
        val fresh = Stored(UUID.randomUUID(), 0)
        save(context, fresh)
        return fresh
    }

    private fun parse(text: String): Stored? = try {
        val json = JSONObject(text)
        val seq = json.getLong("seq")
        if (seq < 0) null else Stored(UUID.fromString(json.getString("id")), seq)
    } catch (e: JSONException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun save(context: Context, stored: Stored) {
        val json = JSONObject().put("id", stored.id.toString()).put("seq", stored.seq)
        AtomicJsonFile.write(file(context), json.toString())
    }
}
