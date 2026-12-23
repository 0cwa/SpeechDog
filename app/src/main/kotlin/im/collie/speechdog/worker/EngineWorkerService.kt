/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.worker

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.util.Log
import dev.notune.transcribe.engine.Cpu
import dev.notune.transcribe.engine.Native
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated process (`:engine_worker`) that runs all transcribe.cpp and Silero VAD native
 * execution for SpeechDog's interactive UI, keyboard, panel, RecognitionService, file
 * transcription, and live subtitles. Holds zero Android permissions and no filesystem access.
 */
class EngineWorkerService : Service() {
    private val initialized = AtomicBoolean(false)
    @Volatile private var threads = 2
    private val nextToken = AtomicLong(1L)
    private val models = ConcurrentHashMap<Long, Long>()
    private val vads = ConcurrentHashMap<Long, Long>()

    private fun requireBroker() {
        if (Binder.getCallingUid() != applicationInfo.uid) {
            throw SecurityException("Only SpeechDog broker UID may bind EngineWorkerService")
        }
    }

    private fun ensureInitialized() {
        if (initialized.compareAndSet(false, true)) {
            val module = Native.initialize(Cpu.candidates(), applicationInfo.nativeLibraryDir)
            Log.i(TAG, "isolated engine ready: transcribe.cpp ${Native.version()}, $module, $threads threads")
        }
    }

    private fun fdPath(pfd: ParcelFileDescriptor, offset: Long, length: Long): String {
        require(offset >= 0L && length > 0L) { "Invalid descriptor range" }
        return "fd:${pfd.fd}@$offset+$length"
    }

    private val binder = object : IEngineWorker.Stub() {
        override fun workerUid(): Int {
            requireBroker()
            return Process.myUid()
        }

        override fun initialize(workerThreads: Int) {
            requireBroker()
            threads = workerThreads.coerceIn(1, 8)
            ensureInitialized()
        }

        override fun inspect(file: ParcelFileDescriptor, offset: Long, length: Long): Array<String>? {
            requireBroker()
            ensureInitialized()
            return file.use { pfd ->
                val status = IntArray(1)
                Native.inspect(fdPath(pfd, offset, length), status)
            }
        }

        override fun openModel(file: ParcelFileDescriptor, offset: Long, length: Long): Bundle {
            requireBroker()
            ensureInitialized()
            val status = IntArray(1)
            val nativeHandle = file.use { pfd ->
                Native.open(fdPath(pfd, offset, length), threads, status)
            }
            val token = if (nativeHandle != 0L) {
                val id = nextToken.getAndIncrement()
                models[id] = nativeHandle
                id
            } else {
                0L
            }
            return Bundle().apply {
                putLong(KEY_HANDLE, token)
                putInt(KEY_STATUS, status[0])
            }
        }

        override fun describeModel(handle: Long): Array<String>? {
            requireBroker()
            val nativeHandle = models[handle] ?: return null
            return Native.describe(nativeHandle)
        }

        override fun closeModel(handle: Long) {
            requireBroker()
            val nativeHandle = models.remove(handle) ?: return
            Native.close(nativeHandle)
        }

        override fun runModel(
            handle: Long,
            number: Long,
            pcm: SharedMemory,
            sampleCount: Int,
            language: String?,
            translateTo: String?,
        ): Bundle {
            requireBroker()
            val nativeHandle = models[handle]
            val samples = pcm.use { mem ->
                require(sampleCount in 0..MAX_SEGMENT_SAMPLES && mem.size >= sampleCount * 4) {
                    "Invalid PCM buffer size"
                }
                val mapped = mem.mapReadOnly()
                try {
                    val out = FloatArray(sampleCount)
                    mapped.order(ByteOrder.nativeOrder()).asFloatBuffer().get(out)
                    out
                } finally {
                    SharedMemory.unmap(mapped)
                }
            }
            if (nativeHandle == null) {
                return Bundle().apply {
                    putInt(KEY_STATUS, -1)
                    putString(KEY_TEXT, "")
                }
            }
            val status = IntArray(1)
            val text = Native.run(nativeHandle, number, samples, samples.size, language, translateTo, status)
                .toString(Charsets.UTF_8).trim()
            return Bundle().apply {
                putInt(KEY_STATUS, status[0])
                putString(KEY_TEXT, text)
            }
        }

        override fun cancelRun(handle: Long, number: Long) {
            requireBroker()
            val nativeHandle = models[handle] ?: return
            Native.cancel(nativeHandle, number)
        }

        override fun streamBegin(handle: Long, number: Long, language: String?): Int {
            requireBroker()
            val nativeHandle = models[handle] ?: return -1
            return Native.streamBegin(nativeHandle, number, language)
        }

        override fun streamFeed(handle: Long, number: Long, pcm: FloatArray, sampleCount: Int): Int {
            requireBroker()
            val nativeHandle = models[handle] ?: return -1
            require(sampleCount in 0..pcm.size) { "Invalid sampleCount" }
            return Native.streamFeed(nativeHandle, number, pcm, sampleCount)
        }

        override fun streamFinish(handle: Long, number: Long): Int {
            requireBroker()
            val nativeHandle = models[handle] ?: return -1
            return Native.streamFinish(nativeHandle, number)
        }

        override fun streamText(handle: Long): String {
            requireBroker()
            val nativeHandle = models[handle] ?: return ""
            return Native.streamText(nativeHandle).toString(Charsets.UTF_8)
        }

        override fun streamClose(handle: Long) {
            requireBroker()
            val nativeHandle = models[handle] ?: return
            Native.streamClose(nativeHandle)
        }

        override fun vadOpen(file: ParcelFileDescriptor, offset: Long, length: Long): Long {
            requireBroker()
            ensureInitialized()
            val nativeHandle = file.use { pfd ->
                Native.vadOpen(fdPath(pfd, offset, length))
            }
            if (nativeHandle == 0L) return 0L
            val token = nextToken.getAndIncrement()
            vads[token] = nativeHandle
            return token
        }

        override fun vadFeed(handle: Long, pcm: FloatArray, sampleCount: Int): FloatArray? {
            requireBroker()
            val nativeHandle = vads[handle] ?: return null
            require(sampleCount in 0..pcm.size) { "Invalid sampleCount" }
            return Native.vadFeed(nativeHandle, pcm, sampleCount)
        }

        override fun vadReset(handle: Long) {
            requireBroker()
            val nativeHandle = vads[handle] ?: return
            Native.vadReset(nativeHandle)
        }

        override fun vadClose(handle: Long) {
            requireBroker()
            val nativeHandle = vads.remove(handle) ?: return
            Native.vadClose(nativeHandle)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        for (handle in models.values) runCatching { Native.close(handle) }
        models.clear()
        for (handle in vads.values) runCatching { Native.vadClose(handle) }
        vads.clear()
        Process.killProcess(Process.myPid())
    }

    companion object {
        private const val TAG = "SpeechDogEngineWorker"
        const val KEY_HANDLE = "handle"
        const val KEY_STATUS = "status"
        const val KEY_TEXT = "text"
        // Up to 60 s of 16 kHz float PCM per single segment call.
        private const val MAX_SEGMENT_SAMPLES = 60 * 16_000
    }
}
