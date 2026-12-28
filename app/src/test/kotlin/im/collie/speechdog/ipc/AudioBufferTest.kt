/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.system.ErrnoException
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AudioBufferTest {
    @Test
    fun awaitReadableWithPollFailsOnStallTimeout() {
        val clockNs = AtomicLong(0L)
        val revoked = AtomicBoolean(false)
        try {
            AudioBuffer.awaitReadableWithPoll(
                stallTimeoutMs = 20_000L,
                totalDeadlineNs = 45_000L * 1_000_000L,
                revoked = revoked,
                nanoTime = { clockNs.get() },
            ) { sliceMs ->
                clockNs.addAndGet(sliceMs * 1_000_000L)
                false
            }
            fail("Expected stall timeout")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("stalled"))
            assertEquals(20_000L * 1_000_000L, clockNs.get())
        }
    }

    @Test
    fun awaitReadableWithPollFailsOnTotalDeadlineBeforeStall() {
        val clockNs = AtomicLong(44_500L * 1_000_000L)
        val revoked = AtomicBoolean(false)
        try {
            AudioBuffer.awaitReadableWithPoll(
                stallTimeoutMs = 20_000L,
                totalDeadlineNs = 45_000L * 1_000_000L,
                revoked = revoked,
                nanoTime = { clockNs.get() },
            ) { sliceMs ->
                clockNs.addAndGet(sliceMs * 1_000_000L)
                false
            }
            fail("Expected total deadline timeout")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("deadline"))
        }
    }

    @Test
    fun awaitReadableWithPollAbortsImmediatelyWhenRevoked() {
        val revoked = AtomicBoolean(true)
        try {
            AudioBuffer.awaitReadableWithPoll(
                stallTimeoutMs = 20_000L,
                totalDeadlineNs = Long.MAX_VALUE,
                revoked = revoked,
            ) {
                fail("Poll must not run after revocation")
                false
            }
            fail("Expected revocation IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("revoked"))
        }
    }

    @Test
    fun readBoundedKnownSizeStreamsExactPayloadWithoutFullArrayCopy() {
        val payload = ByteArray(100_000) { (it * 31).toByte() }
        val sink = ByteBuffer.allocate(payload.size)
        val revoked = AtomicBoolean(false)
        AudioBuffer.readBoundedKnownSize(
            input = ByteArrayInputStream(payload),
            expectedSize = payload.size,
            totalTimeoutMs = 10_000L,
            revoked = revoked,
            awaitReady = {},
            sink = sink,
        )
        assertEquals(payload.size, sink.position())
        assertArrayEquals(payload, sink.array())
    }

    @Test
    fun readBoundedKnownSizeRejectsTruncatedAndOversizedStreams() {
        val revoked = AtomicBoolean(false)
        try {
            AudioBuffer.readBoundedKnownSize(
                input = ByteArrayInputStream(ByteArray(10)),
                expectedSize = 20,
                totalTimeoutMs = 10_000L,
                revoked = revoked,
                awaitReady = {},
                sink = ByteBuffer.allocate(20),
            )
            fail("Expected truncation failure")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("truncated"))
        }

        try {
            AudioBuffer.readBoundedKnownSize(
                input = ByteArrayInputStream(ByteArray(25)),
                expectedSize = 20,
                totalTimeoutMs = 10_000L,
                revoked = revoked,
                awaitReady = {},
                sink = ByteBuffer.allocate(20),
            )
            fail("Expected oversized failure")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("exceeds"))
        }
    }

    @Test
    fun stagingBufferSpillsAboveThresholdIntoUnlinkedTempFileAndPreservesBytes() {
        val cacheDir = Files.createTempDirectory("speechdog-audio-test").toFile()
        try {
            val payload = ByteArray(800_000) { (it * 17 + 3).toByte() }
            val staging = AudioBuffer.StagingBuffer(
                cacheDir = cacheDir,
                spillThresholdBytes = 256 * 1024,
                spareCacheBytes = 0L,
            )
            staging.use {
                AudioBuffer.streamToStaging(
                    input = ByteArrayInputStream(payload),
                    staging = it,
                    totalTimeoutMs = 10_000L,
                    revoked = AtomicBoolean(false),
                    awaitReady = {},
                )
                assertEquals(payload.size, it.size)
                // Temp file is immediately unlinked from the directory on spill.
                assertEquals(emptyList<String>(), cacheDir.list()?.toList().orEmpty())

                val dest = ByteBuffer.allocate(payload.size)
                it.copyTo(dest, AtomicBoolean(false))
                assertArrayEquals(payload, dest.array())
            }
            assertEquals(emptyList<String>(), cacheDir.list()?.toList().orEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun spuriousPollWakeupWithEagainRespectsStallAndTotalDeadlines() {
        val clockNs = AtomicLong(0L)
        val revoked = AtomicBoolean(false)
        try {
            AudioBuffer.readBoundedKnownSize(
                expectedSize = 1024,
                stallTimeoutMs = 20_000L,
                totalTimeoutMs = 45_000L,
                revoked = revoked,
                sink = ByteBuffer.allocate(1024),
                nanoTime = { clockNs.get() },
                pollSlice = { _ ->
                    // Simulate spurious poll wakeup every 500 ms.
                    clockNs.addAndGet(500L * 1_000_000L)
                    true
                },
                readChunk = { AudioBuffer.RETRY_READ },
            )
            fail("Expected stall timeout on continuous EAGAIN")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("stalled"))
            assertEquals(20_000L * 1_000_000L, clockNs.get())
        }

        // When total deadline is closer than stall timeout, total deadline fires first.
        val shortTotalClockNs = AtomicLong(0L)
        val staging = AudioBuffer.StagingBuffer(cacheDir = null)
        staging.use {
            try {
                AudioBuffer.streamToStaging(
                    staging = it,
                    stallTimeoutMs = 20_000L,
                    totalTimeoutMs = 5_000L,
                    revoked = revoked,
                    nanoTime = { shortTotalClockNs.get() },
                    pollSlice = { _ ->
                        shortTotalClockNs.addAndGet(500L * 1_000_000L)
                        true
                    },
                    readChunk = { AudioBuffer.RETRY_READ },
                )
                fail("Expected total deadline timeout on continuous EAGAIN")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("deadline"))
                assertEquals(5_000L * 1_000_000L, shortTotalClockNs.get())
            }
        }
    }

    @Test
    fun transientEagainFollowedByDataResetsStallTimer() {
        val clockNs = AtomicLong(0L)
        val revoked = AtomicBoolean(false)
        val payload = ByteArray(16) { (it + 1).toByte() }
        val sink = ByteBuffer.allocate(payload.size)
        val reads = AtomicInteger(0)
        AudioBuffer.readBoundedKnownSize(
            expectedSize = payload.size,
            stallTimeoutMs = 20_000L,
            totalTimeoutMs = 45_000L,
            revoked = revoked,
            sink = sink,
            nanoTime = { clockNs.get() },
            pollSlice = { _ ->
                clockNs.addAndGet(3_000L * 1_000_000L)
                true
            },
            readChunk = { buf ->
                when (reads.getAndIncrement()) {
                    // 5 * 3s = 15s of EAGAIN before first chunk (< 20s stall)
                    0, 1, 2, 3, 4 -> AudioBuffer.RETRY_READ
                    5 -> {
                        payload.copyInto(buf, endIndex = 8)
                        8
                    }
                    // Another 5 * 3s = 15s of EAGAIN (< 20s stall, total 33s < 45s)
                    6, 7, 8, 9, 10 -> AudioBuffer.RETRY_READ
                    11 -> {
                        payload.copyInto(buf, startIndex = 8, endIndex = 16)
                        8
                    }
                    else -> -1
                }
            },
        )
        assertArrayEquals(payload, sink.array())
    }

    @Test
    fun resolveReadPlanHandlesPrePositionedAndUnseekableDescriptors() {
        val file = Files.createTempFile("speechdog-prepos", ".bin").toFile()
        try {
            val header = ByteArray(512) { 0x11.toByte() }
            val audio = ByteArray(1536) { (it * 7 + 5).toByte() }
            file.writeBytes(header + audio)

            FileInputStream(file).use { fis ->
                fis.channel.position(512L)
                val plan = AudioBuffer.resolveReadPlan(fis.channel.size()) { fis.channel.position() }
                assertEquals(AudioBuffer.ReadPlan.KnownSize(audio.size), plan)

                val sink = ByteBuffer.allocate(audio.size)
                AudioBuffer.readBoundedKnownSize(
                    input = fis,
                    expectedSize = (plan as AudioBuffer.ReadPlan.KnownSize).expectedBytes,
                    revoked = AtomicBoolean(false),
                    sink = sink,
                )
                assertArrayEquals(audio, sink.array())
            }

            // statSize < offset or equal falls back to streaming rather than failing as truncated.
            assertEquals(
                AudioBuffer.ReadPlan.Streaming,
                AudioBuffer.resolveReadPlan(statSize = 100L) { 200L },
            )
            assertEquals(
                AudioBuffer.ReadPlan.Streaming,
                AudioBuffer.resolveReadPlan(statSize = 100L) { 100L },
            )
            // Unseekable FD (ESPIPE) falls back to streaming.
            assertEquals(
                AudioBuffer.ReadPlan.Streaming,
                AudioBuffer.resolveReadPlan(statSize = 100L) {
                    throw ErrnoException("lseek", OsConstants.ESPIPE)
                },
            )
            // Remaining bytes within LIMIT succeed even if total statSize exceeds LIMIT.
            assertEquals(
                AudioBuffer.ReadPlan.KnownSize(1024),
                AudioBuffer.resolveReadPlan(statSize = AudioBuffer.LIMIT + 1024L) {
                    AudioBuffer.LIMIT.toLong()
                },
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun stagingBufferFailsClosedBeforeWritingWhenSpillUnlinkFails() {
        val cacheDir = Files.createTempDirectory("speechdog-audio-unlink-fail").toFile()
        try {
            var capturedTmp: File? = null
            val staging = AudioBuffer.StagingBuffer(
                cacheDir = cacheDir,
                spillThresholdBytes = 1024,
                spareCacheBytes = 0L,
                unlinkTempFile = { file ->
                    capturedTmp = file
                    false
                },
            )
            staging.use {
                it.write(ByteArray(512) { 0x5A.toByte() }, 0, 512)
                try {
                    it.write(ByteArray(1024) { 0x3C.toByte() }, 0, 1024)
                    fail("Expected spill unlink failure")
                } catch (e: IOException) {
                    assertTrue(e.message.orEmpty().contains("unlink"))
                }
                assertEquals(512, it.size)
            }
            assertTrue(capturedTmp != null)
            assertEquals(emptyList<String>(), cacheDir.list()?.toList().orEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }
}
