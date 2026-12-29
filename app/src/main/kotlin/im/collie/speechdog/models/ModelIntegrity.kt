/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.models

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Verified Hugging Face LFS SHA-256 digests for models in [dev.notune.transcribe.models.Catalog].
 * Missing entries (e.g. user-imported custom models) skip catalog digest checks; any model with a
 * registered digest fails closed on mismatch.
 */
internal object ModelIntegrity {
    private val CATALOG_SHA256: Map<String, String> = mapOf(
        "parakeet-ultra-Q4_K_M.gguf" to "c69b7a5f9071a7afd8a1818ef7ae542c386c4b01ed0cac380c19a99947646bf9",
        "cohere-transcribe-2.0-nano-Q4_K_M.gguf" to "96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81",
        "cohere-transcribe-2.0-Q4_K_M.gguf" to "27ce7f9d9a69bf00353e8d69a17a4a79f070fad993a3e836ab76514589da8890",
        "nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf" to "41c99fa5fb6f3d35f68e79adc3e755eca2232a8d921178bd647b71194792b8fd",
        "gigaam-multilingual-v2-e2e-rnnt-Q4_K_M.gguf" to "787de12c943d14c947376447260da75272e92a1ff3eb981203b3985fb82379b6",
        "canary-1b-v2-Q4_K_M.gguf" to "49e0a67e219bec95a254c2348460b6350e75a7ac6f93a131e48244b4c7cb53b9",
        "whisper-small-Q4_K_M.gguf" to "b204d2005a3e5d4fe6153bd61e5e8b32e757ff7b017ac8f61c6f051c2f80e939",
        "parakeet-tdt_ctc-110m-Q4_K_M.gguf" to "486414fd90185a8c8a4ced7c123cfb133ff4f7958426c6b8bd9049946b56b448",
    )

    fun catalogSha256(fileName: String): String? =
        CATALOG_SHA256.entries.firstOrNull { it.key.equals(fileName, ignoreCase = true) }?.value

    fun verifySha256(file: File, expectedHex: String, checkActive: () -> Unit = {}): Boolean {
        val expected = hexToBytes(expectedHex) ?: return false
        if (!file.isFile) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        FileInputStream(file).use { input ->
            while (true) {
                checkActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return MessageDigest.isEqual(digest.digest(), expected)
    }

    internal fun hexToBytes(hex: String): ByteArray? {
        val normalized = hex.trim()
        if (normalized.length != 64) return null
        val out = ByteArray(32)
        for (i in out.indices) {
            val hi = Character.digit(normalized[i * 2], 16)
            val lo = Character.digit(normalized[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
