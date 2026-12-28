/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.files

import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Copies non-seekable `content://` audio streams to cache storage with free-space and size-cap
 * enforcement so a hostile or broken provider cannot exhaust device storage.
 */
internal object BoundedCopy {
    const val MAX_SHARED_AUDIO_BYTES = 512L * 1024L * 1024L
    const val SPARE_CACHE_BYTES = 100L * 1024L * 1024L

    @Throws(IOException::class)
    fun copyToFile(
        input: InputStream,
        target: File,
        declaredLength: Long,
        maxBytes: Long = MAX_SHARED_AUDIO_BYTES,
        spareBytes: Long = SPARE_CACHE_BYTES,
        usableSpaceProvider: (File) -> Long = { it.usableSpace },
        checkActive: () -> Unit = {},
    ): Long {
        if (declaredLength > maxBytes) {
            throw IOException("Shared audio exceeds size limit ($declaredLength > $maxBytes)")
        }
        val parent = target.parentFile ?: target
        parent.mkdirs()
        val free = usableSpaceProvider(parent) - spareBytes
        if (free <= 0L) {
            throw IOException("Not enough free cache space for shared audio")
        }
        if (declaredLength > 0L && declaredLength > free) {
            throw IOException("Not enough free cache space for declared audio ($declaredLength > $free)")
        }
        val cap = minOf(maxBytes, free)
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        var completed = false
        try {
            target.outputStream().use { output ->
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > cap - copied) {
                        throw IOException("Shared audio exceeds cache limit ($cap bytes)")
                    }
                    output.write(buffer, 0, count)
                    copied += count
                }
            }
            completed = true
            return copied
        } finally {
            if (!completed) {
                target.delete()
            }
        }
    }
}
