/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.models

import dev.notune.transcribe.models.Catalog
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelIntegrityTest {
    @Test
    fun everyCatalogModelHasValidRegisteredSha256() {
        for (model in Catalog.models) {
            val digest = model.sha256
            assertNotNull("Missing sha256 for catalog model ${model.fileName}", digest)
            assertNotNull("Invalid sha256 hex for ${model.fileName}", ModelIntegrity.hexToBytes(digest!!))
        }
        assertEquals(
            "c69b7a5f9071a7afd8a1818ef7ae542c386c4b01ed0cac380c19a99947646bf9",
            Catalog.byFileName("parakeet-ultra-Q4_K_M.gguf")?.sha256,
        )
    }

    @Test
    fun verifySha256PassesOnExactMatchAndFailsClosedOnTamperOrBadHex() {
        val temp = Files.createTempFile("speechdog-model-", ".gguf").toFile()
        try {
            val bytes = "GGUF\u0003\u0000\u0000\u0000payload".toByteArray()
            temp.writeBytes(bytes)
            val expectedHex = MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

            assertTrue(ModelIntegrity.verifySha256(temp, expectedHex))
            assertTrue(ModelIntegrity.verifySha256(temp, expectedHex.uppercase()))
            assertFalse(ModelIntegrity.verifySha256(temp, "0".repeat(64)))
            assertFalse(ModelIntegrity.verifySha256(temp, "not-a-hex-digest"))
            assertFalse(ModelIntegrity.verifySha256(File(temp.parentFile, "nonexistent.gguf"), expectedHex))

            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            temp.writeBytes(bytes)
            assertFalse(ModelIntegrity.verifySha256(temp, expectedHex))
        } finally {
            temp.delete()
        }
    }
}
