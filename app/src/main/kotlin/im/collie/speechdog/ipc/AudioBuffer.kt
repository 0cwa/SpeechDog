/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.os.Build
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
import java.io.InterruptedIOException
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
        val statSize = source.statSize
        var memory: SharedMemory? = null
        try {
            source.use { pfd ->
                val fd = pfd.fileDescriptor
                val originalFlags = getFileFlags(pfd)
                val addedNonBlocking = (originalFlags and OsConstants.O_NONBLOCK) == 0
                if (addedNonBlocking) {
                    setFileFlags(pfd, originalFlags or OsConstants.O_NONBLOCK)
                }
                try {
                    val plan = resolveReadPlan(statSize) { Os.lseek(fd, 0L, OsConstants.SEEK_CUR) }
                    val pollFds = arrayOf(
                        StructPollfd().apply {
                            this.fd = fd
                            this.events = OsConstants.POLLIN.toShort()
                        },
                    )
                    val pollSlice: (Int) -> Boolean = { sliceMs -> pollOnce(pollFds, sliceMs) }
                    val readChunk: (ByteArray) -> Int = { buf -> readFdNonBlocking(fd, buf) }
                    memory = when (plan) {
                        is ReadPlan.KnownSize -> readKnownSize(
                            expectedSize = plan.expectedBytes,
                            pollSlice = pollSlice,
                            readChunk = readChunk,
                        )
                        ReadPlan.Streaming -> readUnknownSize(
                            pollSlice = pollSlice,
                            readChunk = readChunk,
                        )
                    }
                    if (revoked.get()) throw IOException("Audio revoked")
                    pfd.checkError()
                } finally {
                    if (addedNonBlocking) {
                        try {
                            setFileFlags(pfd, originalFlags)
                        } catch (_: Throwable) {
                        }
                    }
                }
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
        expectedSize: Int,
        pollSlice: (Int) -> Boolean,
        readChunk: (ByteArray) -> Int,
    ): SharedMemory {
        val memory = SharedMemory.create("speechdog-audio", expectedSize)
        var returned = false
        try {
            val writable = memory.mapReadWrite()
            try {
                readBoundedKnownSize(
                    expectedSize = expectedSize,
                    stallTimeoutMs = stallTimeoutMs,
                    totalTimeoutMs = totalTimeoutMs,
                    revoked = revoked,
                    sink = writable,
                    pollSlice = pollSlice,
                    readChunk = readChunk,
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
        pollSlice: (Int) -> Boolean,
        readChunk: (ByteArray) -> Int,
    ): SharedMemory {
        val staging = StagingBuffer(cacheDir)
        var memory: SharedMemory? = null
        try {
            streamToStaging(
                staging = staging,
                stallTimeoutMs = stallTimeoutMs,
                totalTimeoutMs = totalTimeoutMs,
                revoked = revoked,
                pollSlice = pollSlice,
                readChunk = readChunk,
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
    private fun pollOnce(pollFds: Array<StructPollfd>, sliceMs: Int): Boolean {
        pollFds[0].revents = 0
        val ready = try {
            Os.poll(pollFds, sliceMs)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR) return false
            throw IOException("Audio poll failed", e)
        }
        if (ready > 0) {
            val revents = pollFds[0].revents.toInt()
            if ((revents and OsConstants.POLLNVAL) != 0) {
                throw IOException("Invalid audio descriptor")
            }
            return true
        }
        return false
    }

    @Throws(IOException::class)
    private fun readFdNonBlocking(fd: FileDescriptor, buffer: ByteArray): Int =
        try {
            val n = Os.read(fd, buffer, 0, buffer.size)
            if (n == 0) -1 else n
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) {
                RETRY_READ
            } else {
                throw IOException("Audio read failed", e)
            }
        } catch (_: InterruptedIOException) {
            RETRY_READ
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
        private val unlinkTempFile: (File) -> Boolean = File::delete,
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
            var opened: RandomAccessFile? = null
            var unlinked = false
            try {
                opened = RandomAccessFile(tmp, "rw")
                // Immediately unlink so no path remains on disk and kernel reclaims on close/crash.
                unlinked = unlinkTempFile(tmp)
                if (!unlinked) {
                    throw IOException("Unable to unlink audio spill file")
                }
                raf = opened
                opened = null
            } finally {
                try {
                    opened?.close()
                } catch (_: Throwable) {
                }
                if (!unlinked) {
                    tmp.delete()
                }
            }
            val file = raf ?: return
            for (chunk in chunks) {
                file.write(chunk)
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

    internal sealed interface ReadPlan {
        data class KnownSize(val expectedBytes: Int) : ReadPlan
        data object Streaming : ReadPlan
    }

    companion object {
        const val LIMIT = 32 * 1024 * 1024
        const val DEFAULT_STALL_TIMEOUT_MS = 20_000L
        const val DEFAULT_TOTAL_TIMEOUT_MS = 45_000L
        internal const val IN_MEMORY_SPILL_BYTES = 512 * 1024
        internal const val SPARE_CACHE_BYTES = 32L * 1024L * 1024L
        internal const val RETRY_READ = -2
        private const val CACHE_SPACE_CHECK_INTERVAL_BYTES = 1024 * 1024
        private const val POLL_SLICE_MS = 500L
        private const val READ_CHUNK_BYTES = 16_384

        @Throws(IOException::class)
        private fun getFileFlags(pfd: ParcelFileDescriptor): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_GETFL, 0)
            } else {
                val flags = WorkerLease.nativeGetFlags(pfd.fd)
                if (flags < 0) throw IOException("Cannot inspect audio descriptor flags")
                flags
            }

        @Throws(IOException::class)
        private fun setFileFlags(pfd: ParcelFileDescriptor, flags: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_SETFL, flags)
            } else if (WorkerLease.nativeSetFlags(pfd.fd, flags) < 0) {
                throw IOException("Cannot configure non-blocking audio descriptor")
            }
        }

        @Throws(IOException::class)
        internal fun resolveReadPlan(statSize: Long, currentOffset: () -> Long): ReadPlan {
            if (statSize <= 0L) return ReadPlan.Streaming
            val offset = try {
                currentOffset()
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.ESPIPE) return ReadPlan.Streaming
                throw IOException("Cannot inspect audio descriptor offset", e)
            }
            if (offset < 0L || statSize <= offset) return ReadPlan.Streaming
            val remaining = statSize - offset
            if (remaining > LIMIT) throw IOException("Audio exceeds limit")
            return ReadPlan.KnownSize(remaining.toInt())
        }

        @Throws(IOException::class)
        internal fun awaitReadableWithPoll(
            stallTimeoutMs: Long,
            totalDeadlineNs: Long,
            revoked: AtomicBoolean,
            nanoTime: () -> Long = System::nanoTime,
            stallStartNs: Long = nanoTime(),
            pollSlice: (Int) -> Boolean,
        ) {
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
        private inline fun readLoop(
            stallTimeoutMs: Long,
            totalTimeoutMs: Long,
            revoked: AtomicBoolean,
            noinline nanoTime: () -> Long,
            noinline pollSlice: (Int) -> Boolean,
            readChunk: (ByteArray) -> Int,
            onChunk: (ByteArray, Int) -> Unit,
        ) {
            val chunk = ByteArray(READ_CHUNK_BYTES)
            val startNs = nanoTime()
            val totalDeadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs)
            var stallStartNs = startNs
            try {
                while (!revoked.get()) {
                    awaitReadableWithPoll(
                        stallTimeoutMs = stallTimeoutMs,
                        totalDeadlineNs = totalDeadlineNs,
                        revoked = revoked,
                        nanoTime = nanoTime,
                        stallStartNs = stallStartNs,
                        pollSlice = pollSlice,
                    )
                    val count = readChunk(chunk)
                    if (count == RETRY_READ) continue
                    if (count == -1) break
                    if (count == 0) continue
                    if (revoked.get()) throw IOException("Audio revoked")
                    onChunk(chunk, count)
                    stallStartNs = nanoTime()
                }
                if (revoked.get()) throw IOException("Audio revoked")
            } finally {
                Arrays.fill(chunk, 0.toByte())
            }
        }

        @Throws(IOException::class)
        internal fun readBoundedKnownSize(
            expectedSize: Int,
            stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
            totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
            revoked: AtomicBoolean,
            sink: ByteBuffer,
            nanoTime: () -> Long = System::nanoTime,
            pollSlice: (Int) -> Boolean = { true },
            readChunk: (ByteArray) -> Int,
        ) {
            var size = 0
            readLoop(
                stallTimeoutMs = stallTimeoutMs,
                totalTimeoutMs = totalTimeoutMs,
                revoked = revoked,
                nanoTime = nanoTime,
                pollSlice = pollSlice,
                readChunk = readChunk,
            ) { chunk, count ->
                if (count > expectedSize - size) throw IOException("Audio exceeds declared size")
                sink.put(chunk, 0, count)
                size += count
            }
            if (size != expectedSize) throw IOException("Audio truncated before declared size")
        }

        @Throws(IOException::class)
        internal fun readBoundedKnownSize(
            input: InputStream,
            expectedSize: Int,
            totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
            revoked: AtomicBoolean,
            awaitReady: (Long) -> Unit = {},
            sink: ByteBuffer,
            nanoTime: () -> Long = System::nanoTime,
        ) {
            val totalDeadlineNs = nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs)
            readBoundedKnownSize(
                expectedSize = expectedSize,
                totalTimeoutMs = totalTimeoutMs,
                revoked = revoked,
                sink = sink,
                nanoTime = nanoTime,
                pollSlice = {
                    awaitReady(totalDeadlineNs)
                    true
                },
                readChunk = { input.read(it) },
            )
        }

        @Throws(IOException::class)
        internal fun streamToStaging(
            staging: StagingBuffer,
            stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
            totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
            revoked: AtomicBoolean,
            nanoTime: () -> Long = System::nanoTime,
            pollSlice: (Int) -> Boolean = { true },
            readChunk: (ByteArray) -> Int,
        ) {
            readLoop(
                stallTimeoutMs = stallTimeoutMs,
                totalTimeoutMs = totalTimeoutMs,
                revoked = revoked,
                nanoTime = nanoTime,
                pollSlice = pollSlice,
                readChunk = readChunk,
            ) { chunk, count ->
                staging.write(chunk, 0, count)
            }
        }

        @Throws(IOException::class)
        internal fun streamToStaging(
            input: InputStream,
            staging: StagingBuffer,
            totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
            revoked: AtomicBoolean,
            awaitReady: (Long) -> Unit = {},
            nanoTime: () -> Long = System::nanoTime,
        ) {
            val totalDeadlineNs = nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs)
            streamToStaging(
                staging = staging,
                totalTimeoutMs = totalTimeoutMs,
                revoked = revoked,
                nanoTime = nanoTime,
                pollSlice = {
                    awaitReady(totalDeadlineNs)
                    true
                },
                readChunk = { input.read(it) },
            )
        }
    }
}
