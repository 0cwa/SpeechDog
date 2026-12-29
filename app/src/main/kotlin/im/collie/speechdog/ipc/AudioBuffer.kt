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
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Sequential, request-scoped audio transfer into sealed read-only SharedMemory.
 *
 * Known-size descriptors stream directly into [SharedMemory] with a 16 KiB read buffer.
 * Unsized streams (pipes/sockets) buffer up to 512 KiB in small chunks and spill to an
 * immediately-unlinked private temp file in [cacheDir] when larger, avoiding a 32 MiB Dalvik
 * heap allocation alongside the 32 MiB [SharedMemory] region. Enforces both stall and total
 * read deadlines on a bounded daemon reader executor without mutating shared `O_NONBLOCK`
 * open-file-description flags, so a stalled caller pipe or stuck `read()` cannot pin the
 * global session slot.
 */
internal class AudioBuffer private constructor(
    private val ops: DescriptorOps,
    private val cacheDir: File? = null,
    private val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    constructor(
        source: ParcelFileDescriptor,
        cacheDir: File? = null,
        stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
        totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    ) : this(
        ops = PfdDescriptorOps(source),
        cacheDir = cacheDir,
        stallTimeoutMs = stallTimeoutMs,
        totalTimeoutMs = totalTimeoutMs,
    )

    private val revoked = AtomicBoolean(false)
    private val sourceClosed = AtomicBoolean(false)
    private val stateLock = ReentrantLock()
    private val stateChanged = stateLock.newCondition()
    private val bufferLock = Any()

    @Volatile
    private var readerThread: Thread? = null
    private var readerFinished = false
    private var readerError: Throwable? = null
    private var activeWritable: ByteBuffer? = null
    private var activeMemory: SharedMemory? = null
    private var resultMemory: SharedMemory? = null
    private var disposed = false

    @Throws(IOException::class)
    fun read(): SharedMemory {
        if (revoked.get()) {
            closeSourceOnce()
            throw IOException("Audio revoked")
        }
        val startNs = nanoTime()
        val lastProgressNs = AtomicLong(startNs)
        val totalDeadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs)
        val stallTimeoutNs = TimeUnit.MILLISECONDS.toNanos(stallTimeoutMs)

        val readerTask = Runnable {
            readerThread = Thread.currentThread()
            var localErr: Throwable? = null
            try {
                if (revoked.get()) throw IOException("Audio revoked")
                val statSize = ops.statSize
                val plan = resolveReadPlan(statSize) { ops.currentOffset() }
                when (plan) {
                    is ReadPlan.KnownSize -> readKnownSize(
                        expectedSize = plan.expectedBytes,
                        totalDeadlineNs = totalDeadlineNs,
                        lastProgressNs = lastProgressNs,
                    )
                    ReadPlan.Streaming -> readUnknownSize(
                        totalDeadlineNs = totalDeadlineNs,
                        lastProgressNs = lastProgressNs,
                    )
                }
                if (revoked.get()) throw IOException("Audio revoked")
                ops.checkError()
                synchronized(bufferLock) {
                    if (disposed || revoked.get()) throw IOException("Audio revoked")
                    val created = activeMemory ?: throw IOException("Empty audio")
                    activeMemory = null
                    resultMemory = created
                }
            } catch (e: ErrnoException) {
                localErr = IOException("Cannot create audio buffer", e)
            } catch (t: Throwable) {
                localErr = t
            } finally {
                readerThread = null
                Thread.interrupted()
                if (localErr != null) {
                    disposeActiveBuffers()
                }
                stateLock.withLock {
                    readerError = localErr
                    readerFinished = true
                    stateChanged.signalAll()
                }
            }
        }

        try {
            try {
                readerExecutor.execute(readerTask)
            } catch (e: RejectedExecutionException) {
                throw IOException("Audio reader busy", e)
            }

            stateLock.withLock {
                while (true) {
                    if (readerFinished) {
                        val err = readerError
                        if (err != null) {
                            throw (err as? IOException ?: IOException("Cannot create audio buffer", err))
                        }
                        if (revoked.get()) throw IOException("Audio revoked")
                        break
                    }
                    if (revoked.get()) throw IOException("Audio revoked")
                    val nowNs = nanoTime()
                    val totalRemainingNs = totalDeadlineNs - nowNs
                    if (totalRemainingNs <= 0L) throw IOException("Audio read deadline exceeded")
                    val stallRemainingNs = lastProgressNs.get() + stallTimeoutNs - nowNs
                    if (stallRemainingNs <= 0L) throw IOException("Audio stream stalled")
                    val waitNs = minOf(totalRemainingNs, stallRemainingNs)
                    try {
                        stateChanged.awaitNanos(waitNs)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Audio read interrupted", e)
                    }
                }
            }

            val finalMemory = synchronized(bufferLock) {
                if (disposed || revoked.get()) null else resultMemory.also { resultMemory = null }
            } ?: throw IOException("Audio revoked")
            var sealed = false
            try {
                if (!finalMemory.setProtect(OsConstants.PROT_READ) || revoked.get()) {
                    throw IOException("Audio revoked or sealing failed")
                }
                sealed = true
                return finalMemory
            } finally {
                if (!sealed) {
                    try {
                        finalMemory.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            abortTransfer()
            throw t
        } finally {
            closeSourceOnce()
        }
    }

    @Throws(IOException::class)
    private fun readKnownSize(
        expectedSize: Int,
        totalDeadlineNs: Long,
        lastProgressNs: AtomicLong,
    ) {
        val memory = SharedMemory.create("speechdog-audio", expectedSize)
        val writable = try {
            memory.mapReadWrite()
        } catch (t: Throwable) {
            try {
                memory.close()
            } catch (_: Throwable) {
            }
            throw t
        }
        synchronized(bufferLock) {
            if (disposed || revoked.get()) {
                try {
                    SharedMemory.unmap(writable)
                } catch (_: Throwable) {
                }
                try {
                    memory.close()
                } catch (_: Throwable) {
                }
                throw IOException("Audio revoked")
            }
            activeMemory = memory
            activeWritable = writable
        }
        var size = 0
        readLoop(
            stallTimeoutMs = stallTimeoutMs,
            totalDeadlineNs = totalDeadlineNs,
            revoked = revoked,
            nanoTime = nanoTime,
            lastProgressNs = lastProgressNs,
            pollSlice = ops::pollReadable,
            readChunk = ops::readChunk,
        ) { chunk, count ->
            synchronized(bufferLock) {
                if (disposed || revoked.get()) throw IOException("Audio revoked")
                if (count > expectedSize - size) throw IOException("Audio exceeds declared size")
                writable.put(chunk, 0, count)
                size += count
            }
        }
        if (size != expectedSize) throw IOException("Audio truncated before declared size")
        synchronized(bufferLock) {
            if (disposed || revoked.get()) throw IOException("Audio revoked")
            activeWritable = null
            SharedMemory.unmap(writable)
        }
    }

    @Throws(IOException::class)
    private fun readUnknownSize(
        totalDeadlineNs: Long,
        lastProgressNs: AtomicLong,
    ) {
        StagingBuffer(cacheDir).use { staging ->
            readLoop(
                stallTimeoutMs = stallTimeoutMs,
                totalDeadlineNs = totalDeadlineNs,
                revoked = revoked,
                nanoTime = nanoTime,
                lastProgressNs = lastProgressNs,
                pollSlice = ops::pollReadable,
                readChunk = ops::readChunk,
            ) { chunk, count ->
                if (revoked.get()) throw IOException("Audio revoked")
                staging.write(chunk, 0, count)
            }
            if (revoked.get()) throw IOException("Audio revoked")
            val total = staging.size
            if (total == 0) throw IOException("Empty audio")
            val created = SharedMemory.create("speechdog-audio", total)
            val writable = try {
                created.mapReadWrite()
            } catch (t: Throwable) {
                try {
                    created.close()
                } catch (_: Throwable) {
                }
                throw t
            }
            synchronized(bufferLock) {
                if (disposed || revoked.get()) {
                    try {
                        SharedMemory.unmap(writable)
                    } catch (_: Throwable) {
                    }
                    try {
                        created.close()
                    } catch (_: Throwable) {
                    }
                    throw IOException("Audio revoked")
                }
                activeMemory = created
                activeWritable = writable
            }
            staging.copyTo(revoked) { chunk, count ->
                synchronized(bufferLock) {
                    if (disposed || revoked.get()) throw IOException("Audio revoked")
                    writable.put(chunk, 0, count)
                }
            }
            synchronized(bufferLock) {
                if (disposed || revoked.get()) throw IOException("Audio revoked")
                activeWritable = null
                SharedMemory.unmap(writable)
            }
        }
    }

    private fun closeSourceOnce() {
        if (sourceClosed.compareAndSet(false, true)) {
            try {
                ops.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun disposeActiveBuffers() {
        val writableToUnmap: ByteBuffer?
        val memoryToClose: SharedMemory?
        val resultToClose: SharedMemory?
        synchronized(bufferLock) {
            disposed = true
            writableToUnmap = activeWritable
            activeWritable = null
            memoryToClose = activeMemory
            activeMemory = null
            resultToClose = resultMemory
            resultMemory = null
        }
        if (writableToUnmap != null) {
            try {
                SharedMemory.unmap(writableToUnmap)
            } catch (_: Throwable) {
            }
        }
        try {
            memoryToClose?.close()
        } catch (_: Throwable) {
        }
        try {
            resultToClose?.close()
        } catch (_: Throwable) {
        }
    }

    private fun abortTransfer() {
        revoked.set(true)
        readerThread?.interrupt()
        closeSourceOnce()
        disposeActiveBuffers()
        stateLock.withLock {
            stateChanged.signalAll()
        }
    }

    override fun close() {
        abortTransfer()
    }

    internal interface DescriptorOps : AutoCloseable {
        val statSize: Long
        fun currentOffset(): Long
        fun pollReadable(sliceMs: Int): Boolean
        fun readChunk(buffer: ByteArray): Int
        fun checkError()
    }

    private class PfdDescriptorOps(
        private val pfd: ParcelFileDescriptor,
    ) : DescriptorOps {
        private val fd: FileDescriptor = pfd.fileDescriptor
        private val pollFds = arrayOf(
            StructPollfd().apply {
                this.fd = this@PfdDescriptorOps.fd
                this.events = OsConstants.POLLIN.toShort()
            },
        )

        override val statSize: Long
            get() = pfd.statSize

        override fun currentOffset(): Long = Os.lseek(fd, 0L, OsConstants.SEEK_CUR)

        override fun pollReadable(sliceMs: Int): Boolean {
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

        override fun readChunk(buffer: ByteArray): Int =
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

        override fun checkError() {
            pfd.checkError()
        }

        override fun close() {
            pfd.close()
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
            copyTo(revoked) { chunk, count -> dest.put(chunk, 0, count) }
        }

        @Throws(IOException::class)
        fun copyTo(revoked: AtomicBoolean, writeChunk: (ByteArray, Int) -> Unit) {
            val file = raf
            if (file != null) {
                file.seek(0L)
                val buf = ByteArray(READ_CHUNK_BYTES)
                var remaining = size
                try {
                    while (remaining > 0) {
                        if (revoked.get()) throw IOException("Audio revoked")
                        val n = file.read(buf, 0, minOf(buf.size, remaining))
                        if (n < 0) throw IOException("Unexpected EOF in staged audio")
                        if (n > 0) {
                            writeChunk(buf, n)
                            remaining -= n
                        }
                    }
                } finally {
                    Arrays.fill(buf, 0.toByte())
                }
            } else {
                for (i in chunks.indices) {
                    if (revoked.get()) throw IOException("Audio revoked")
                    val chunk = chunks[i]
                    writeChunk(chunk, chunk.size)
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
        private const val MAX_READER_THREADS = 16
        private val readerThreadIds = AtomicInteger(0)
        private val readerExecutor = ThreadPoolExecutor(
            0,
            MAX_READER_THREADS,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            ThreadFactory { runnable ->
                Thread(runnable, "speechdog-audio-reader-${readerThreadIds.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )

        internal fun forTesting(
            ops: DescriptorOps,
            cacheDir: File? = null,
            stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
            totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
            nanoTime: () -> Long = System::nanoTime,
        ): AudioBuffer = AudioBuffer(
            ops = ops,
            cacheDir = cacheDir,
            stallTimeoutMs = stallTimeoutMs,
            totalTimeoutMs = totalTimeoutMs,
            nanoTime = nanoTime,
        )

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
            totalDeadlineNs: Long,
            revoked: AtomicBoolean,
            noinline nanoTime: () -> Long,
            lastProgressNs: AtomicLong,
            noinline pollSlice: (Int) -> Boolean,
            readChunk: (ByteArray) -> Int,
            onChunk: (ByteArray, Int) -> Unit,
        ) {
            val chunk = ByteArray(READ_CHUNK_BYTES)
            try {
                while (!revoked.get()) {
                    awaitReadableWithPoll(
                        stallTimeoutMs = stallTimeoutMs,
                        totalDeadlineNs = totalDeadlineNs,
                        revoked = revoked,
                        nanoTime = nanoTime,
                        stallStartNs = lastProgressNs.get(),
                        pollSlice = pollSlice,
                    )
                    val count = readChunk(chunk)
                    if (count == RETRY_READ) continue
                    if (count == -1) break
                    if (count == 0) continue
                    if (revoked.get()) throw IOException("Audio revoked")
                    onChunk(chunk, count)
                    lastProgressNs.set(nanoTime())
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
            val startNs = nanoTime()
            readLoop(
                stallTimeoutMs = stallTimeoutMs,
                totalDeadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs),
                revoked = revoked,
                nanoTime = nanoTime,
                lastProgressNs = AtomicLong(startNs),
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
            val startNs = nanoTime()
            readLoop(
                stallTimeoutMs = stallTimeoutMs,
                totalDeadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs),
                revoked = revoked,
                nanoTime = nanoTime,
                lastProgressNs = AtomicLong(startNs),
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
