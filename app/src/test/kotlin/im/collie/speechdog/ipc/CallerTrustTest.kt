/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerTrustTest {
    @Test
    fun defaultTrustedCallersIncludeBothCollieAndTrailBlazerWithDistinctCerts() {
        val callers = CallerTrust.defaultTrustedCallers()
        assertEquals(2, callers.size)
        val byPkg = callers.associateBy { it.packageName }
        assertEquals(CallerTrust.COLLIE_RELEASE_CERT_SHA256, byPkg[CallerTrust.COLLIE_PACKAGE]?.certificateSha256)
        assertEquals(CallerTrust.TRAILBLAZER_RELEASE_CERT_SHA256, byPkg[CallerTrust.TRAILBLAZER_PACKAGE]?.certificateSha256)
        assertTrue(CallerTrust.COLLIE_RELEASE_CERT_SHA256 != CallerTrust.TRAILBLAZER_RELEASE_CERT_SHA256)
        assertNotNull(CallerTrust.hexToBytes(CallerTrust.COLLIE_RELEASE_CERT_SHA256))
        assertNotNull(CallerTrust.hexToBytes(CallerTrust.TRAILBLAZER_RELEASE_CERT_SHA256))
    }

    @Test
    fun hexToBytesValidatesLengthAndCharacters() {
        assertNull(CallerTrust.hexToBytes(""))
        assertNull(CallerTrust.hexToBytes("abcd"))
        assertNull(CallerTrust.hexToBytes("g".repeat(64)))
        val bytes = CallerTrust.hexToBytes("01" + "00".repeat(31))
        assertNotNull(bytes)
        assertEquals(32, bytes!!.size)
        assertEquals(1.toByte(), bytes[0])
    }
}
