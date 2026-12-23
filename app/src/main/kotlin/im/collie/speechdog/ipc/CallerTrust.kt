/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import dev.notune.transcribe.BuildConfig

/**
 * Verifies Binder callers against the built-in table of trusted Collie project editions.
 * Uses Android's PackageManager.hasSigningCertificate (API 28+) and rejects multi-signer APKs.
 */
internal class CallerTrust(
    private val context: Context,
    private val trustedEntries: List<TrustedCaller> = defaultTrustedCallers(),
    private val debugSignerSha256: String = if (BuildConfig.DEBUG) BuildConfig.DEBUG_CLIENT_SIGNER_SHA256 else "",
) {
    data class TrustedCaller(val packageName: String, val certificateSha256: String)

    sealed interface Verdict {
        data class Authorized(val packageName: String, val uid: Int) : Verdict
        data class WrongKey(val packageName: String, val uid: Int) : Verdict
        data object Unauthorized : Verdict
    }

    fun check(callingUid: Int): Verdict {
        if (Build.VERSION.SDK_INT < 28 || callingUid < 0) return Verdict.Unauthorized
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(callingUid)?.toList().orEmpty()
        // Reject shared-UID packages to avoid ambiguous identity attribution.
        val pkg = packages.singleOrNull() ?: return Verdict.Unauthorized
        val info = runCatching {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        }.getOrNull() ?: return Verdict.Unauthorized
        val app = info.applicationInfo ?: return Verdict.Unauthorized
        val signing = info.signingInfo ?: return Verdict.Unauthorized
        if (info.packageName != pkg || app.packageName != pkg || app.uid != callingUid || !app.enabled || (app.flags and ApplicationInfo.FLAG_INSTALLED) == 0) {
            return Verdict.Unauthorized
        }
        if (signing.hasMultipleSigners()) return Verdict.Unauthorized

        // Check trusted release table first.
        val matchingEntries = trustedEntries.filter { it.packageName == pkg }
        for (entry in matchingEntries) {
            val certBytes = hexToBytes(entry.certificateSha256) ?: continue
            if (pm.hasSigningCertificate(pkg, certBytes, PackageManager.CERT_INPUT_SHA256)) {
                return Verdict.Authorized(pkg, callingUid)
            }
        }

        // In debug builds only, allow an explicitly configured test client signer (e.g. instrumentation tests).
        if (debugSignerSha256.isNotEmpty()) {
            val debugCert = hexToBytes(debugSignerSha256)
            if (debugCert != null && pm.hasSigningCertificate(pkg, debugCert, PackageManager.CERT_INPUT_SHA256)) {
                return Verdict.Authorized(pkg, callingUid)
            }
        }

        // Flag packages claiming a Collie package ID without a valid Collie signing key.
        if (matchingEntries.isNotEmpty()) {
            return Verdict.WrongKey(pkg, callingUid)
        }
        return Verdict.Unauthorized
    }

    companion object {
        const val COLLIE_PACKAGE = "im.collie.app"
        const val TRAILBLAZER_PACKAGE = "im.collie.app.trailblazer"

        // Public signing certificate SHA-256 fingerprints for official Collie editions.
        const val COLLIE_RELEASE_CERT_SHA256 =
            "f8cc0c0c052e5635c26fcd293c2b0af3e87d61ff7f2df3602a9af6e91f73c826"
        const val TRAILBLAZER_RELEASE_CERT_SHA256 =
            "a515c03498bce8852b835544910b09ccc11a3abbed23e826e9c62c002680fe98"

        fun defaultTrustedCallers(): List<TrustedCaller> = listOf(
            TrustedCaller(COLLIE_PACKAGE, COLLIE_RELEASE_CERT_SHA256),
            TrustedCaller(TRAILBLAZER_PACKAGE, TRAILBLAZER_RELEASE_CERT_SHA256),
        )

        internal fun hexToBytes(hex: String): ByteArray? {
            if (hex.length != 64) return null
            val out = ByteArray(32)
            for (i in 0 until 32) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
