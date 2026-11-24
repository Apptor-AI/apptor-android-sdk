package com.apptorai.push.internal

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Whole-file text reads and crash-safe writes for the SDK's small JSON files. */
internal object AtomicJsonFile {
    /** The file's text, or null when there is no file. Throws when it exists but cannot be read. */
    @Throws(IOException::class)
    fun read(file: File): String? = if (file.exists()) file.readText(Charsets.UTF_8) else null

    /**
     * Writes a temporary file next to [file], syncs it, then renames it over
     * [file]. A rename within one directory is atomic, so a crash leaves either
     * the old file or the new one, never half of one.
     */
    @Throws(IOException::class)
    fun write(file: File, text: String) {
        val dir = file.absoluteFile.parentFile ?: throw IOException("no parent directory for $file")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir")
        val tmp = File.createTempFile(file.name, ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("cannot rename $tmp to $file")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
