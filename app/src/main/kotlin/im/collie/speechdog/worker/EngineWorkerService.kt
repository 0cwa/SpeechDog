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
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Isolated process (`:engine_worker`) that runs all transcribe.cpp and Silero VAD native
 * execution for SpeechDog's interactive UI, keyboard, panel, RecognitionService, file
 * transcription, and live subtitles. Holds zero Android permissions and no filesystem access.
 */
class EngineWorkerService : Service() {
    private class GuardedHandle(var ptr: Long) {
        val lock = ReentrantReadWriteLock()
    }

    private val initialized = AtomicBoolean(false)
    @Volatile private var threads = 2
    private val nextToken = AtomicLong(1L)
    private val models = ConcurrentHashMap<Long, GuardedHandle>()
    private val vads = ConcurrentHashMap<Long, GuardedHandle>()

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
        require(offset >= 0L && length > 0L && offset <= Long.MAX_VALUE - length) {
            "Invalid descriptor range"
        }
        return "fd:${pfd.fd}@$offset+$length"
    }

    private inline fun <T> withModel(token: Long, default: T, block: (Long) -> T): T {
        val entry = models[token] ?: return default
        return entry.lock.read {
            val ptr = entry.ptr
            if (ptr == 0L) default else block(ptr)
        }
    }

    private inline fun <T> withVad(token: Long, default: T, block: (Long) -> T): T {
        val entry = vads[token] ?: return default
        return entry.lock.read {
            val ptr = entry.ptr
            if (ptr == 0L) default else block(ptr)
        }
    }

    private fun closeModelEntry(entry: GuardedHandle) {
        entry.lock.write {
            val ptr = entry.ptr
            if (ptr != 0L) {
                entry.ptr = 0L
                Native.close(ptr)
            }
        }
    }

    private fun closeVadEntry(entry: GuardedHandle) {
        entry.lock.write {
            val ptr = entry.ptr
            if (ptr != 0L) {
                entry.ptr = 0L
                Native.vadClose(ptr)
            }
        }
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
                models[id] = GuardedHandle(nativeHandle)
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
            return withModel(handle, null) { ptr -> Native.describe(ptr) }
        }

        override fun closeModel(handle: Long) {
            requireBroker()
            val entry = models.remove(handle) ?: return
            closeModelEntry(entry)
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
            return withModel(
                handle,
                Bundle().apply {
                    putInt(KEY_STATUS, -1)
                    putString(KEY_TEXT, "")
                },
            ) { ptr ->
                val status = IntArray(1)
                val text = Native.run(ptr, number, samples, samples.size, language, translateTo, status)
                    .toString(Charsets.UTF_8).trim()
                Bundle().apply {
                    putInt(KEY_STATUS, status[0])
                    putString(KEY_TEXT, text)
                }
            }
        }

        override fun cancelRun(handle: Long, number: Long) {
            requireBroker()
            withModel(handle, Unit) { ptr -> Native.cancel(ptr, number) }
        }

        override fun streamBegin(handle: Long, number: Long, language: String?): Int {
            requireBroker()
            return withModel(handle, -1) { ptr -> Native.streamBegin(ptr, number, language) }
        }

        override fun streamFeed(handle: Long, number: Long, pcm: FloatArray, sampleCount: Int): Int {
            requireBroker()
            require(sampleCount in 0..pcm.size) { "Invalid sampleCount" }
            return withModel(handle, -1) { ptr -> Native.streamFeed(ptr, number, pcm, sampleCount) }
        }

        override fun streamFinish(handle: Long, number: Long): Int {
            requireBroker()
            return withModel(handle, -1) { ptr -> Native.streamFinish(ptr, number) }
        }

        override fun streamText(handle: Long): String {
            requireBroker()
            return withModel(handle, "") { ptr -> Native.streamText(ptr).toString(Charsets.UTF_8) }
        }

        override fun streamClose(handle: Long) {
            requireBroker()
            withModel(handle, Unit) { ptr -> Native.streamClose(ptr) }
        }

        override fun vadOpen(file: ParcelFileDescriptor, offset: Long, length: Long): Long {
            requireBroker()
            ensureInitialized()
            val nativeHandle = file.use { pfd ->
                Native.vadOpen(fdPath(pfd, offset, length))
            }
            if (nativeHandle == 0L) return 0L
            val token = nextToken.getAndIncrement()
            vads[token] = GuardedHandle(nativeHandle)
            return token
        }

        override fun vadFeed(handle: Long, pcm: FloatArray, sampleCount: Int): FloatArray? {
            requireBroker()
            require(sampleCount in 0..pcm.size) { "Invalid sampleCount" }
            return withVad(handle, null) { ptr -> Native.vadFeed(ptr, pcm, sampleCount) }
        }

        override fun vadReset(handle: Long) {
            requireBroker()
            withVad(handle, Unit) { ptr -> Native.vadReset(ptr) }
        }

        override fun vadClose(handle: Long) {
            requireBroker()
            val entry = vads.remove(handle) ?: return
            closeVadEntry(entry)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        for (key in models.keys.toList()) {
            models.remove(key)?.let { runCatching { closeModelEntry(it) } }
        }
        for (key in vads.keys.toList()) {
            vads.remove(key)?.let { runCatching { closeVadEntry(it) } }
        }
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
