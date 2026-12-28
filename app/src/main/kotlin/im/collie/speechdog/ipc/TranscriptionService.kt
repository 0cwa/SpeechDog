/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import dev.notune.transcribe.app
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.ipc.v1.ITranscriptionService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Exported offline voice-note transcription service for Collie and future authorized callers.
 *
 * Authentication is performed per Binder UID via CallerTrust (signing certificate check, no
 * multi-step handshake). Each accepted session runs inside an ephemeral isolatedProcess worker
 * (`:collie_worker`) with verified teardown on completion or cancellation.
 */
class TranscriptionService : Service() {
    private lateinit var trust: CallerTrust

    private data class CallerKey(val uid: Int, val callbackToken: IBinder)

    private class TrackedSession(
        val key: CallerKey,
        val session: TranscriptionSession,
        val deathRecipient: IBinder.DeathRecipient,
    )

    private val binder = object : ITranscriptionService.Stub() {
        override fun getServiceInfo(): Bundle {
            requireAuthorizedCaller()
            val selected = app.models.selected()
            val sessionActive = synchronized(sessionLock) { active != null }
            val info = if (selected != null) {
                app.models.cachedInfo(selected) ?: if (!sessionActive) {
                    runBlocking { withTimeoutOrNull(10_000L) { app.models.info(selected) } }
                } else {
                    null
                }
            } else {
                null
            }
            val modelReady = selected != null && (selected.file == null || (selected.file.isFile && selected.file.length() > 0L))
            return Bundle().apply {
                putInt(KEY_API_VERSION, API_VERSION)
                putBoolean(KEY_MODEL_READY, modelReady)
                putString(KEY_MODEL_NAME, selected?.title.orEmpty())
                putStringArrayList(KEY_LANGUAGES, ArrayList(info?.languages.orEmpty()))
                putStringArrayList(KEY_FEATURES, ArrayList(SUPPORTED_FEATURES))
                putInt(KEY_MAX_AUDIO_BYTES, AudioBuffer.LIMIT)
                putInt(KEY_MAX_AUDIO_SECONDS, MAX_AUDIO_SECONDS)
            }
        }

        override fun transcribe(
            requestId: Long,
            audio: ParcelFileDescriptor?,
            mimeType: String?,
            options: Bundle?,
            callback: ITranscriptionCallback?,
        ): Long {
            val crossProcess = Binder.getCallingPid() != Process.myPid()
            var ownedAudio: ParcelFileDescriptor? = if (crossProcess) audio else null
            var lease: ParcelFileDescriptor? = null
            var handoffToSession = false
            try {
                // Authorize before touching options or model state, while guaranteeing FD cleanup on failure.
                val caller = requireAuthorizedCaller()
                if (audio == null) return 0L
                if (!crossProcess) {
                    ownedAudio = try {
                        ParcelFileDescriptor.dup(audio.fileDescriptor)
                    } catch (_: Exception) {
                        return 0L
                    }
                }
                val audioFd = ownedAudio ?: return 0L

                val normalizedMime = mimeType?.lowercase()?.trim().orEmpty()
                if (callback == null || normalizedMime !in SUPPORTED_MIMES) {
                    return 0L
                }
                val selected = app.models.selected()
                if (selected == null || (selected.file != null && (!selected.file.isFile || selected.file.length() <= 0L))) {
                    return 0L
                }

                val streaming = options?.getBoolean(OPT_STREAMING, false) ?: false
                val languageHint = options?.getString(OPT_LANGUAGE_HINT)
                val pcmSampleRate = options?.getInt(OPT_PCM_SAMPLE_RATE, 16_000) ?: 16_000
                val pcmChannelCount = options?.getInt(OPT_PCM_CHANNEL_COUNT, 1) ?: 1
                if (normalizedMime == "audio/pcm" && (pcmSampleRate !in 4_000..192_000 || pcmChannelCount !in 1..8)) {
                    return 0L
                }

                val acquiredLease = try {
                    WorkerLease.acquire(this@TranscriptionService)
                } catch (_: Exception) {
                    return 0L
                }
                lease = acquiredLease

                val key = CallerKey(caller.uid, callback.asBinder())
                val tracked: TrackedSession
                synchronized(sessionLock) {
                    if (active != null) return 0L
                    val id = ++nextSessionId
                    lateinit var ref: TrackedSession
                    val death = IBinder.DeathRecipient { dropCaller(ref) }
                    try {
                        key.callbackToken.linkToDeath(death, 0)
                    } catch (_: RemoteException) {
                        return 0L
                    }
                    val session = TranscriptionSession(
                        context = applicationContext,
                        id = id,
                        uid = caller.uid,
                        model = selected,
                        source = audioFd,
                        mimeType = normalizedMime,
                        pcmSampleRate = pcmSampleRate,
                        pcmChannelCount = pcmChannelCount,
                        languageHint = languageHint,
                        lease = acquiredLease,
                        client = callback,
                        streaming = streaming,
                        onSlotReleased = { confirmed ->
                            synchronized(sessionLock) {
                                if (confirmed) {
                                    recordConfirmedCompletionLocked(key, id)
                                }
                                if (active === ref) active = null
                            }
                        },
                        onFinished = {
                            unlink(ref)
                        },
                    )
                    ref = TrackedSession(key, session, death)
                    active = ref
                    tracked = ref
                    handoffToSession = true
                }

                tracked.session.start()
                return tracked.session.id
            } finally {
                if (!handoffToSession) {
                    runCatching { ownedAudio?.close() }
                    runCatching { lease?.close() }
                }
            }
        }

        override fun cancel(sessionId: Long, callback: ITranscriptionCallback?) {
            val caller = requireAuthorizedCaller()
            if (callback == null || sessionId <= 0L) {
                throw IllegalStateException("Unknown session")
            }
            val key = CallerKey(caller.uid, callback.asBinder())
            var session: TranscriptionSession? = null
            var alreadyConfirmed = false
            synchronized(sessionLock) {
                val current = active
                if (current != null && current.key == key && current.session.id == sessionId) {
                    session = current.session
                } else {
                    alreadyConfirmed = confirmedCompletions[key]?.containsKey(sessionId) == true
                }
            }
            if (alreadyConfirmed) return
            val target = session ?: throw IllegalStateException("Session teardown is not confirmed")
            target.cancel()
        }

        override fun ackSegment(sessionId: Long, sequence: Long, callback: ITranscriptionCallback?) {
            val caller = requireAuthorizedCaller()
            if (callback == null || sessionId <= 0L || sequence <= 0L) return
            val key = CallerKey(caller.uid, callback.asBinder())
            val session = synchronized(sessionLock) {
                val current = active
                if (current != null && current.key == key && current.session.id == sessionId) current.session else null
            }
            session?.acknowledge(sequence)
        }
    }

    private fun requireAuthorizedCaller(): CallerTrust.Verdict.Authorized {
        val uid = Binder.getCallingUid()
        return when (val verdict = trust.check(uid)) {
            is CallerTrust.Verdict.Authorized -> verdict
            is CallerTrust.Verdict.WrongKey -> {
                Log.w(TAG, "Rejected caller ${verdict.packageName} (uid=$uid): uses Collie package ID with untrusted signing key")
                throw SecurityException("Caller ${verdict.packageName} has an untrusted signing key")
            }
            CallerTrust.Verdict.Unauthorized -> {
                throw SecurityException("Caller uid=$uid is not authorized")
            }
        }
    }

    private fun unlink(ref: TrackedSession) {
        runCatching { ref.key.callbackToken.unlinkToDeath(ref.deathRecipient, 0) }
    }

    private fun dropCaller(expected: TrackedSession) {
        val toCancel = synchronized(sessionLock) {
            if (active === expected) expected.session else null
        }
        unlink(expected)
        toCancel?.requestCancel()
    }

    override fun onCreate() {
        super.onCreate()
        trust = CallerTrust(this)
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        val session = synchronized(sessionLock) { active?.session }
        if (session != null) {
            Thread({ session.requestCancel() }, "speechdog-destroy").start()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SpeechDogIpc"
        const val ACTION_TRANSCRIBE = "im.collie.speechdog.action.TRANSCRIBE"

        const val API_VERSION = 1
        const val MAX_AUDIO_SECONDS = 20 * 60

        const val KEY_API_VERSION = "api_version"
        const val KEY_MODEL_READY = "model_ready"
        const val KEY_MODEL_NAME = "model_name"
        const val KEY_LANGUAGES = "languages"
        const val KEY_FEATURES = "features"
        const val KEY_MAX_AUDIO_BYTES = "max_audio_bytes"
        const val KEY_MAX_AUDIO_SECONDS = "max_audio_seconds"

        const val OPT_STREAMING = "streaming"
        const val OPT_LANGUAGE_HINT = "language_hint"
        const val OPT_PCM_SAMPLE_RATE = "pcm_sample_rate"
        const val OPT_PCM_CHANNEL_COUNT = "pcm_channel_count"

        private val SUPPORTED_MIMES = setOf("audio/aac", "audio/mp4", "audio/pcm")
        private val SUPPORTED_FEATURES = listOf("segments", "audio/aac", "audio/mp4", "audio/pcm")

        private val sessionLock = Any()
        private var active: TrackedSession? = null
        private var nextSessionId = 0L
        private const val MAX_CONFIRMED_PER_CALLER = 64
        private const val MAX_CONFIRMED_CALLERS = 32
        private val confirmedCompletions = object : LinkedHashMap<CallerKey, LinkedHashMap<Long, Boolean>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CallerKey, LinkedHashMap<Long, Boolean>>): Boolean =
                size > MAX_CONFIRMED_CALLERS
        }

        private fun recordConfirmedCompletionLocked(key: CallerKey, sessionId: Long) {
            val map = confirmedCompletions.getOrPut(key) {
                object : LinkedHashMap<Long, Boolean>(16, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>): Boolean =
                        size > MAX_CONFIRMED_PER_CALLER
                }
            }
            map[sessionId] = true
        }
    }
}
