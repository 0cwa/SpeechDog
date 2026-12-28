/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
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
}
