/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.files

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BoundedCopyTest {
    @Test
    fun copiesStreamWithinLimitAndSpareSpace() {
        val dir = Files.createTempDirectory("speechdog-copy-test").toFile()
        try {
            val target = File(dir, "shared-audio")
            val payload = ByteArray(100_000) { (it % 251).toByte() }
            val copied = BoundedCopy.copyToFile(
                input = ByteArrayInputStream(payload),
                target = target,
                declaredLength = payload.size.toLong(),
                maxBytes = 200_000L,
                spareBytes = 10_000L,
                usableSpaceProvider = { 500_000L },
            )
            assertEquals(payload.size.toLong(), copied)
            assertArrayEquals(payload, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failsFastOnLowUsableSpaceOrExcessiveDeclaredLength() {
        val dir = Files.createTempDirectory("speechdog-copy-limit").toFile()
        try {
            val target = File(dir, "shared-audio")
            try {
                BoundedCopy.copyToFile(
                    input = ByteArrayInputStream(ByteArray(1024)),
                    target = target,
                    declaredLength = 1024L,
                    maxBytes = 200_000L,
                    spareBytes = 100_000L,
                    usableSpaceProvider = { 100_500L },
                )
                fail("Expected insufficient space error")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("space"))
            }
            assertFalse(target.exists())

            try {
                BoundedCopy.copyToFile(
                    input = ByteArrayInputStream(ByteArray(1024)),
                    target = target,
                    declaredLength = 500_000L,
                    maxBytes = 200_000L,
                    spareBytes = 0L,
                    usableSpaceProvider = { 1_000_000L },
                )
                fail("Expected declared length cap error")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("limit"))
            }
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deletesPartialFileWhenUnknownLengthStreamExceedsCap() {
        val dir = Files.createTempDirectory("speechdog-copy-overflow").toFile()
        try {
            val target = File(dir, "shared-audio")
            try {
                BoundedCopy.copyToFile(
                    input = ByteArrayInputStream(ByteArray(256 * 1024)),
                    target = target,
                    declaredLength = -1L,
                    maxBytes = 128 * 1024L,
                    spareBytes = 0L,
                    usableSpaceProvider = { 10_000_000L },
                )
                fail("Expected overflow error")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("limit"))
            }
            assertFalse("Partial shared-audio copy must be deleted on failure", target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
