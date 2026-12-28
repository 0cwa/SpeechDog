/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException

/**
 * Acquires an exclusive non-blocking flock on a content-free lock inode.
 * The open file description is duplicated into `:collie_worker`, so the OS releases
 * the lock only after both the broker and the isolated worker process exit.
 * Never delete or replace this inode while a worker may still hold its lock.
 */
internal object WorkerLease {
    init {
        System.loadLibrary("speechdog_lock")
    }

    @JvmStatic
    private external fun tryExclusiveLock(fd: Int): Boolean

    @JvmStatic
    external fun nativeGetFlags(fd: Int): Int

    @JvmStatic
    external fun nativeSetFlags(fd: Int, flags: Int): Int

    @Throws(IOException::class)
    fun acquire(context: Context): ParcelFileDescriptor {
        val directory = context.noBackupFilesDir ?: throw IOException("Worker lease directory unavailable")
        val fd = ParcelFileDescriptor.open(
            File(directory, "collie_worker.lock"),
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE,
        )
        try {
            if (!tryExclusiveLock(fd.fd)) {
                throw IOException("Worker lease unavailable")
            }
            return fd
        } catch (t: Throwable) {
            runCatching { fd.close() }
            if (t is IOException) throw t
            throw IOException("Cannot acquire worker lease", t)
        }
    }
}
