/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sequential, request-scoped audio transfer into sealed read-only SharedMemory.
 *
 * Known-size descriptors stream directly into [SharedMemory] with a 16 KiB read buffer.
 * Unsized streams (pipes/sockets) buffer up to 512 KiB in small chunks and spill to an
 * immediately-unlinked private temp file in [cacheDir] when larger, avoiding a 32 MiB Dalvik
 * heap allocation alongside the 32 MiB [SharedMemory] region. Enforces both stall and total
 * read deadlines so a stalled caller pipe cannot pin the global session slot.
 */
internal class AudioBuffer(
    private val source: ParcelFileDescriptor,
    private val cacheDir: File? = null,
    private val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
) : AutoCloseable {
    private val revoked = AtomicBoolean(false)

    @Throws(IOException::class)
    fun read(): SharedMemory {
        val knownSize = source.statSize
        if (knownSize > LIMIT) throw IOException("Audio exceeds limit")

        var memory: SharedMemory? = null
        try {
            ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                val fd = source.fileDescriptor
                val poller = { totalDeadlineNs: Long -> awaitReadable(fd, totalDeadlineNs) }
                memory = if (knownSize > 0L) {
                    readKnownSize(input, knownSize.toInt(), poller)
                } else {
                    readUnknownSize(input, poller)
                }
                if (revoked.get()) throw IOException("Audio revoked")
                source.checkError()
            }
            val result = memory ?: throw IOException("Empty audio")
            if (!result.setProtect(OsConstants.PROT_READ) || revoked.get()) {
                throw IOException("Audio revoked or sealing failed")
            }
            memory = null
            return result
        } catch (e: ErrnoException) {
            throw IOException("Cannot create audio buffer", e)
        } finally {
            memory?.close()
        }
    }

    @Throws(IOException::class)
    private fun readKnownSize(
        input: InputStream,
        expectedSize: Int,
        awaitReady: (Long) -> Unit,
    ): SharedMemory {
        val memory = SharedMemory.create("speechdog-audio", expectedSize)
        var returned = false
        try {
            val writable = memory.mapReadWrite()
            try {
                readBoundedKnownSize(
                    input = input,
                    expectedSize = expectedSize,
                    totalTimeoutMs = totalTimeoutMs,
                    revoked = revoked,
                    awaitReady = awaitReady,
                    sink = writable,
                )
            } finally {
                SharedMemory.unmap(writable)
            }
            returned = true
            return memory
        } finally {
            if (!returned) memory.close()
        }
    }

    @Throws(IOException::class)
    private fun readUnknownSize(
        input: InputStream,
        awaitReady: (Long) -> Unit,
    ): SharedMemory {
        val staging = StagingBuffer(cacheDir)
        var memory: SharedMemory? = null
        try {
            streamToStaging(
                input = input,
                staging = staging,
                totalTimeoutMs = totalTimeoutMs,
                revoked = revoked,
                awaitReady = awaitReady,
            )
            val total = staging.size
            if (total == 0) throw IOException("Empty audio")
            val created = SharedMemory.create("speechdog-audio", total)
            memory = created
            val writable = created.mapReadWrite()
            try {
                staging.copyTo(writable, revoked)
            } finally {
                SharedMemory.unmap(writable)
            }
            val result = created
            memory = null
            return result
        } finally {
            staging.close()
            memory?.close()
        }
    }

    @Throws(IOException::class)
    private fun awaitReadable(fd: FileDescriptor, totalDeadlineNs: Long) {
        val pollFds = arrayOf(
            StructPollfd().apply {
                this.fd = fd
                this.events = OsConstants.POLLIN.toShort()
            },
        )
        awaitReadableWithPoll(
            stallTimeoutMs = stallTimeoutMs,
            totalDeadlineNs = totalDeadlineNs,
            revoked = revoked,
        ) { sliceMs ->
            pollFds[0].revents = 0
            val ready = try {
                Os.poll(pollFds, sliceMs)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) return@awaitReadableWithPoll false
                throw IOException("Audio poll failed", e)
            }
            if (ready > 0) {
                val revents = pollFds[0].revents.toInt()
                if ((revents and OsConstants.POLLNVAL) != 0) {
                    throw IOException("Invalid audio descriptor")
                }
                true
            } else {
                false
            }
        }
    }

    override fun close() {
        revoked.set(true)
        try {
            source.close()
        } catch (_: Throwable) {
        }
    }

    internal class StagingBuffer(
        private val cacheDir: File?,
        private val spillThresholdBytes: Int = IN_MEMORY_SPILL_BYTES,
        private val spareCacheBytes: Long = SPARE_CACHE_BYTES,
    ) : AutoCloseable {
        private val chunks = ArrayList<ByteArray>()
        private var raf: RandomAccessFile? = null
        private var lastSpaceCheckBucket = -1
        var size: Int = 0
            private set

        @Throws(IOException::class)
        fun write(data: ByteArray, offset: Int, count: Int) {
            if (count <= 0) return
            if (count > LIMIT - size) throw IOException("Audio exceeds limit")
            val nextSize = size + count
            if (raf == null && nextSize > spillThresholdBytes && cacheDir != null) {
                spillToUnlinkedFile(nextSize)
            }
            val file = raf
            if (file != null) {
                val bucket = nextSize / CACHE_SPACE_CHECK_INTERVAL_BYTES
                if (bucket != lastSpaceCheckBucket) {
                    if (cacheDir != null && cacheDir.usableSpace < spareCacheBytes + CACHE_SPACE_CHECK_INTERVAL_BYTES) {
                        throw IOException("Insufficient cache space for audio")
                    }
                    lastSpaceCheckBucket = bucket
                }
                file.write(data, offset, count)
            } else {
                chunks.add(data.copyOfRange(offset, offset + count))
            }
            size = nextSize
        }

        @Throws(IOException::class)
        private fun spillToUnlinkedFile(neededAtLeast: Int) {
            val dir = cacheDir ?: return
            dir.mkdirs()
            if (dir.usableSpace < neededAtLeast.toLong() + spareCacheBytes) {
                throw IOException("Insufficient cache space for audio")
            }
            val tmp = File.createTempFile("speechdog-audio-", ".tmp", dir)
            val opened = try {
                RandomAccessFile(tmp, "rw")
            } finally {
                // Immediately unlink so no path remains on disk and kernel reclaims on close/crash.
                tmp.delete()
            }
            raf = opened
            for (chunk in chunks) {
                opened.write(chunk)
                Arrays.fill(chunk, 0.toByte())
            }
            chunks.clear()
            lastSpaceCheckBucket = neededAtLeast / CACHE_SPACE_CHECK_INTERVAL_BYTES
        }

        @Throws(IOException::class)
        fun copyTo(dest: ByteBuffer, revoked: AtomicBoolean) {
            val file = raf
            if (file != null) {
                val channel = file.channel
                channel.position(0L)
                while (dest.hasRemaining()) {
                    if (revoked.get()) throw IOException("Audio revoked")
                    val n = channel.read(dest)
                    if (n < 0) throw IOException("Unexpected EOF in staged audio")
                }
            } else {
                for (i in chunks.indices) {
                    if (revoked.get()) throw IOException("Audio revoked")
                    val chunk = chunks[i]
                    dest.put(chunk)
                    Arrays.fill(chunk, 0.toByte())
                }
                chunks.clear()
            }
        }

        override fun close() {
            for (chunk in chunks) Arrays.fill(chunk, 0.toByte())
            chunks.clear()
            try {
                raf?.close()
            } catch (_: Throwable) {
            }
            raf = null
        }
    }

    companion object {
        const val LIMIT = 32 * 1024 * 1024
        const val DEFAULT_STALL_TIMEOUT_MS = 20_000L
        const val DEFAULT_TOTAL_TIMEOUT_MS = 45_000L
        internal const val IN_MEMORY_SPILL_BYTES = 512 * 1024
        internal const val SPARE_CACHE_BYTES = 32L * 1024L * 1024L
        private const val CACHE_SPACE_CHECK_INTERVAL_BYTES = 1024 * 1024
        private const val POLL_SLICE_MS = 500L
        private const val READ_CHUNK_BYTES = 16_384

        @Throws(IOException::class)
        internal fun awaitReadableWithPoll(
            stallTimeoutMs: Long,
            totalDeadlineNs: Long,
            revoked: AtomicBoolean,
            nanoTime: () -> Long = System::nanoTime,
            pollSlice: (Int) -> Boolean,
        ) {
            val stallStartNs = nanoTime()
            while (true) {
                if (revoked.get()) throw IOException("Audio revoked")
                val nowNs = nanoTime()
                val totalRemainingMs = TimeUnit.NANOSECONDS.toMillis(totalDeadlineNs - nowNs)
                if (totalRemainingMs <= 0L) throw IOException("Audio read deadline exceeded")
                val stallRemainingMs = stallTimeoutMs - TimeUnit.NANOSECONDS.toMillis(nowNs - stallStartNs)
                if (stallRemainingMs <= 0L) throw IOException("Audio stream stalled")
                val sliceMs = minOf(POLL_SLICE_MS, totalRemainingMs, stallRemainingMs).toInt().coerceAtLeast(1)
                if (pollSlice(sliceMs)) return
            }
        }

        @Throws(IOException::class)
        internal fun readBoundedKnownSize(
            input: InputStream,
            expectedSize: Int,
            totalTimeoutMs: Long,
            revoked: AtomicBoolean,
            awaitReady: (Long) -> Unit,
            sink: ByteBuffer,
            nanoTime: () -> Long = System::nanoTime,
        ) {
            val chunk = ByteArray(READ_CHUNK_BYTES)
            val totalDeadlineNs = nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs)
            var size = 0
            try {
                while (!revoked.get()) {
                    awaitReady(totalDeadlineNs)
                    val count = input.read(chunk)
                    if (count == -1) break
                    if (count == 0) continue
                    if (count > expectedSize - size) throw IOException("Audio exceeds declared size")
                    if (revoked.get()) throw IOException("Audio revoked")
                    sink.put(chunk, 0, count)
                    size += count
                }
                if (revoked.get()) throw IOException("Audio revoked")
                if (size != expectedSize) throw IOException("Audio truncated before declared size")
            } finally {
                Arrays.fill(chunk, 0.toByte())
            }
        }

        @Throws(IOException::class)
        internal fun streamToStaging(
            input: InputStream,
            staging: StagingBuffer,
            totalTimeoutMs: Long,
            revoked: AtomicBoolean,
            awaitReady: (Long) -> Unit,
            nanoTime: () -> Long = System::nanoTime,
        ) {
            val chunk = ByteArray(READ_CHUNK_BYTES)
            val totalDeadlineNs = nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs)
            try {
                while (!revoked.get()) {
                    awaitReady(totalDeadlineNs)
                    val count = input.read(chunk)
                    if (count == -1) break
                    if (count == 0) continue
                    if (revoked.get()) throw IOException("Audio revoked")
                    staging.write(chunk, 0, count)
                }
                if (revoked.get()) throw IOException("Audio revoked")
            } finally {
                Arrays.fill(chunk, 0.toByte())
            }
        }
    }
}
