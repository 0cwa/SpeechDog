/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean

/** Sequential, request-scoped audio transfer into sealed read-only SharedMemory; no disk copy. */
internal class AudioBuffer(private val source: ParcelFileDescriptor) : AutoCloseable {
    private val revoked = AtomicBoolean(false)

    @Throws(IOException::class)
    fun read(): SharedMemory {
        val chunk = ByteArray(16_384)
        var data = ByteArray(64 * 1024)
        var size = 0
        var memory: SharedMemory? = null
        try {
            ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                while (!revoked.get()) {
                    val count = input.read(chunk)
                    if (count == -1) break
                    if (count > LIMIT - size) throw IOException("Audio exceeds limit")
                    if (revoked.get()) throw IOException("Audio revoked")
                    if (size + count > data.size) {
                        val nextSize = minOf(LIMIT, maxOf(data.size * 2, size + count))
                        val grown = ByteArray(nextSize)
                        System.arraycopy(data, 0, grown, 0, size)
                        Arrays.fill(data, 0.toByte())
                        data = grown
                    }
                    System.arraycopy(chunk, 0, data, size, count)
                    size += count
                }
                if (revoked.get()) throw IOException("Audio revoked")
                source.checkError()
            }
            if (revoked.get()) throw IOException("Audio revoked")
            if (size == 0) throw IOException("Empty audio")
            memory = SharedMemory.create("speechdog-audio", size)
            val writable: ByteBuffer = memory.mapReadWrite()
            try {
                writable.put(data, 0, size)
            } finally {
                SharedMemory.unmap(writable)
            }
            if (!memory.setProtect(OsConstants.PROT_READ) || revoked.get()) {
                throw IOException("Audio revoked or sealing failed")
            }
            val result = memory
            memory = null
            return result
        } catch (e: ErrnoException) {
            throw IOException("Cannot create audio buffer", e)
        } finally {
            Arrays.fill(chunk, 0.toByte())
            Arrays.fill(data, 0.toByte())
            memory?.close()
        }
    }

    override fun close() {
        revoked.set(true)
        runCatching { source.close() }
    }

    companion object {
        const val LIMIT = 32 * 1024 * 1024
    }
}
