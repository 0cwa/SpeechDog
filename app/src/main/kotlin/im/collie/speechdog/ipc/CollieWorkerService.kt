/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import android.util.Log
import dev.notune.transcribe.audio.Resampler
import dev.notune.transcribe.dictation.Segmenter
import dev.notune.transcribe.engine.Cpu
import dev.notune.transcribe.engine.Engine
import dev.notune.transcribe.engine.LanguageChoice
import dev.notune.transcribe.engine.ModelInfo
import dev.notune.transcribe.engine.Native
import dev.notune.transcribe.engine.TextJoiner
import dev.notune.transcribe.engine.Vad
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.sqrt

/**
 * Ephemeral one-session-per-process isolated worker (`:collie_worker`, `android:isolatedProcess="true"`).
 * Decodes untrusted AAC/M4A (via pure-Rust Symphonia) or raw PCM, runs Silero VAD and
 * transcribe.cpp using read-only FDs passed by the broker, emits timed segments, and exits
 * immediately upon completion or cancellation so the broker's WorkerLease and linkToDeath
 * confirm full teardown.
 */
class CollieWorkerService : Service() {
    private class PreviewBudget {
        private var count = 0
        private var bytes = 0
        private var full = false

        fun accept(text: String): Boolean {
            if (full) return false
            val size = text.toByteArray(StandardCharsets.UTF_8).size
            if (size == 0 || size > 4096 || count >= 4096 || bytes + size > MAX_TRANSCRIPT_BYTES) {
                full = true
                return false
            }
            count++
            bytes += size
            return true
        }
    }

    private class VadLeveler {
        private var level = 0f

        fun level(frame: FloatArray): FloatArray {
            var energy = 0f
            for (x in frame) energy += x * x
            level = maxOf(sqrt(energy / frame.size), level * 0.9f)
            val gain = (0.05f / maxOf(level, 1e-6f)).coerceIn(1f, 32f)
            return if (gain == 1f) frame else FloatArray(frame.size) { (frame[it] * gain).coerceIn(-1f, 1f) }
        }
    }

    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val modelLock = ReentrantReadWriteLock()
    private var activeModelPtr = 0L
    private val activeRunNumber = AtomicLong(0L)

    private fun requireBroker() {
        if (Binder.getCallingUid() != applicationInfo.uid) {
            throw SecurityException("Not the broker UID")
        }
    }

    private fun terminate() {
        if (!stopped.compareAndSet(false, true)) return
        Thread({
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            Process.killProcess(Process.myPid())
        }, "speechdog-collie-watchdog").start()
        runCatching { AudioDecoderNative.cancel() }
        modelLock.read {
            val handle = activeModelPtr
            val runNo = activeRunNumber.get()
            if (handle != 0L) {
                runCatching { Native.cancel(handle, maxOf(1L, runNo + 10_000L)) }
            }
        }
    }

    private fun closeActiveModel() {
        modelLock.write {
            val handle = activeModelPtr
            if (handle != 0L) {
                activeModelPtr = 0L
                runCatching { Native.close(handle) }
            }
        }
    }

    private val binder = object : ICollieWorker.Stub() {
        override fun workerUid(): Int {
            requireBroker()
            return Process.myUid()
        }

        override fun transcribe(
            audio: SharedMemory,
            mimeType: String,
            pcmSampleRate: Int,
            pcmChannelCount: Int,
            languageHint: String?,
            modelFd: ParcelFileDescriptor,
            modelOffset: Long,
            modelLength: Long,
            vadFd: ParcelFileDescriptor,
            vadOffset: Long,
            vadLength: Long,
            lease: ParcelFileDescriptor,
            threads: Int,
            callback: ICollieWorkerCallback,
            streaming: Boolean,
        ) {
            requireBroker()
            if (stopped.get() || !started.compareAndSet(false, true)) {
                runCatching { audio.close() }
                runCatching { modelFd.close() }
                runCatching { vadFd.close() }
                runCatching { lease.close() }
                throw IllegalStateException("Worker unavailable")
            }
            synchronized(CollieWorkerService::class.java) {
                processLease = lease
            }
            try {
                callback.asBinder().linkToDeath({ terminate() }, 0)
            } catch (_: RemoteException) {
                runCatching { audio.close() }
                runCatching { modelFd.close() }
                runCatching { vadFd.close() }
                terminate()
                return
            }

            Thread({
                try {
                    Thread.sleep(INFERENCE_TIMEOUT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                terminate()
            }, "speechdog-collie-deadline").start()

            Thread(null, {
                runSession(
                    audio = audio,
                    mimeType = mimeType,
                    pcmSampleRate = pcmSampleRate,
                    pcmChannelCount = pcmChannelCount,
                    languageHint = languageHint,
                    modelFd = modelFd,
                    modelOffset = modelOffset,
                    modelLength = modelLength,
                    vadFd = vadFd,
                    vadOffset = vadOffset,
                    vadLength = vadLength,
                    threads = threads.coerceIn(1, 8),
                    callback = callback,
                    streaming = streaming,
                )
            }, "speechdog-collie-worker", 8L shl 20).start()
        }

        override fun cancel() {
            requireBroker()
            terminate()
        }
    }

    private fun validRange(offset: Long, length: Long): Boolean =
        offset >= 0L && length > 0L && offset <= Long.MAX_VALUE - length

    private fun runSession(
        audio: SharedMemory,
        mimeType: String,
        pcmSampleRate: Int,
        pcmChannelCount: Int,
        languageHint: String?,
        modelFd: ParcelFileDescriptor,
        modelOffset: Long,
        modelLength: Long,
        vadFd: ParcelFileDescriptor,
        vadOffset: Long,
        vadLength: Long,
        threads: Int,
        callback: ICollieWorkerCallback,
        streaming: Boolean,
    ) {
        var vadHandle = 0L
        try {
            if (audio.size <= 0 || audio.size > AudioBuffer.LIMIT) {
                deliverError(callback, TranscriptionErrors.ERROR_INVALID_AUDIO)
                return
            }
            if (!validRange(modelOffset, modelLength) || !validRange(vadOffset, vadLength)) {
                deliverError(callback, TranscriptionErrors.ERROR_NO_MODEL)
                return
            }
            if (stopped.get()) return

            runCatching { callback.onStarted() }

            // 1. Decode audio inside isolated worker. Never reset CANCELLED on this single-use worker.
            val pcm: FloatArray? = audio.use { mem ->
                val mapped = mem.mapReadOnly()
                try {
                    if (stopped.get()) return
                    when (mimeType.lowercase()) {
                        "audio/aac", "audio/mp4" -> AudioDecoderNative.decodePcm16k(mapped)
                        "audio/pcm" -> decodeRawPcm(mapped, pcmSampleRate, pcmChannelCount)
                        else -> null
                    }
                } finally {
                    SharedMemory.unmap(mapped)
                }
            }
            if (stopped.get()) return
            if (pcm == null || pcm.isEmpty() || pcm.size > MAX_DECODED_SAMPLES) {
                deliverError(callback, TranscriptionErrors.ERROR_INVALID_AUDIO)
                return
            }

            // 2. Initialize native transcribe.cpp backend and load VAD + ASR models via FD ranges.
            Native.initialize(Cpu.candidates(), applicationInfo.nativeLibraryDir)
            vadHandle = vadFd.use { pfd ->
                Native.vadOpen("fd:${pfd.fd}@$vadOffset+$vadLength")
            }
            if (vadHandle == 0L) {
                deliverError(callback, TranscriptionErrors.ERROR_FAILED)
                return
            }

            val openStatus = IntArray(1)
            val openedModel = modelFd.use { pfd ->
                Native.open("fd:${pfd.fd}@$modelOffset+$modelLength", threads, openStatus)
            }
            if (openedModel == 0L) {
                deliverError(callback, TranscriptionErrors.ERROR_FAILED)
                return
            }
            modelLock.write {
                if (stopped.get()) {
                    runCatching { Native.close(openedModel) }
                    return
                }
                activeModelPtr = openedModel
            }

            val modelInfo = ModelInfo.parse(Native.describe(openedModel))
            val language = LanguageChoice.resolve(
                modelInfo,
                LanguageChoice.AUTOMATIC,
                listOfNotNull(languageHint?.takeIf { it.isNotBlank() }),
            )

            // 3. Segment audio using Silero VAD + upstream Segmenter so we get accurate startMs/endMs.
            val segments = segmentAudio(pcm, vadHandle)
            if (stopped.get()) return

            val budget = PreviewBudget()
            val texts = mutableListOf<String>()
            var totalBytes = 0
            var lastStartMs = 0L

            for (segment in segments) {
                if (stopped.get()) return
                val piece = extractRanges(pcm, segment.ranges)
                if (piece.isEmpty()) continue
                val startMs = ((segment.ranges.first().first * 1000L) / SAMPLE_RATE).coerceAtLeast(lastStartMs)
                val endMs = (((segment.ranges.last().last + 1L) * 1000L) / SAMPLE_RATE).coerceAtLeast(startMs)
                val text = transcribePiece(openedModel, piece, language)
                if (stopped.get()) return
                if (text.isEmpty()) continue

                val utf8Size = text.toByteArray(StandardCharsets.UTF_8).size
                if (totalBytes + utf8Size > MAX_TRANSCRIPT_BYTES) {
                    deliverError(callback, TranscriptionErrors.ERROR_FAILED)
                    return
                }
                totalBytes += utf8Size
                texts += text
                lastStartMs = startMs
                if (streaming && budget.accept(text)) {
                    runCatching { callback.onSegment(startMs, endMs, text) }
                }
            }

            if (stopped.get()) return
            val finalText = TextJoiner.join(texts)
            if (finalText.toByteArray(StandardCharsets.UTF_8).size > MAX_TRANSCRIPT_BYTES) {
                deliverError(callback, TranscriptionErrors.ERROR_FAILED)
                return
            }
            runCatching { callback.onResult(finalText) }
        } catch (t: Throwable) {
            Log.e(TAG, "isolated transcription failed: ${t.message}")
            if (!stopped.get()) deliverError(callback, TranscriptionErrors.ERROR_FAILED)
        } finally {
            runCatching { modelFd.close() }
            runCatching { vadFd.close() }
            runCatching { audio.close() }
            closeActiveModel()
            if (vadHandle != 0L) runCatching { Native.vadClose(vadHandle) }
            // Always exit the ephemeral worker process once the session finishes.
            Process.killProcess(Process.myPid())
        }
    }

    private fun deliverError(callback: ICollieWorkerCallback, code: Int) {
        if (!stopped.get()) {
            runCatching { callback.onError(code) }
        }
    }

    private fun decodeRawPcm(mapped: java.nio.ByteBuffer, sampleRate: Int, channels: Int): FloatArray? {
        if (sampleRate !in 4_000..192_000 || channels !in 1..8) return null
        val size = mapped.remaining()
        val frameBytes = 2 * channels
        if (size == 0 || size % frameBytes != 0) return null
        val frames = size / frameBytes
        if (frames.toLong() * SAMPLE_RATE / sampleRate > MAX_DECODED_SAMPLES) return null
        val shorts = mapped.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val mono = FloatArray(frames) { frame ->
            if (stopped.get()) return null
            var sum = 0f
            val base = frame * channels
            for (c in 0 until channels) sum += shorts[base + c]
            sum / channels / 32768f
        }
        if (sampleRate == SAMPLE_RATE) return mono
        val resampler = Resampler(sampleRate, SAMPLE_RATE)
        val body = resampler.process(mono, mono.size)
        val tail = resampler.flush()
        val combined = if (tail.isEmpty()) body else body + tail
        return if (combined.size > MAX_DECODED_SAMPLES) combined.copyOf(MAX_DECODED_SAMPLES) else combined
    }

    private fun segmentAudio(pcm: FloatArray, vadHandle: Long): List<Segmenter.Segment> {
        val segmenter = Segmenter(Vad.FRAME)
        val leveler = VadLeveler()
        val out = mutableListOf<Segmenter.Segment>()
        val frame = FloatArray(Vad.FRAME)
        var offset = 0
        while (offset < pcm.size) {
            if (stopped.get()) return emptyList()
            val n = minOf(Vad.FRAME, pcm.size - offset)
            pcm.copyInto(frame, 0, offset, offset + n)
            if (n < Vad.FRAME) frame.fill(0f, n, Vad.FRAME)
            val prob = Native.vadFeed(vadHandle, leveler.level(frame), Vad.FRAME)?.lastOrNull() ?: 0f
            segmenter.add(prob)?.let { out += it }
            offset += Vad.FRAME
        }
        segmenter.finish()?.let { out += it }
        return out
    }

    private fun extractRanges(pcm: FloatArray, ranges: List<LongRange>): FloatArray {
        var total = 0
        for (r in ranges) {
            val from = r.first.coerceIn(0L, pcm.size.toLong()).toInt()
            val to = (r.last + 1L).coerceIn(0L, pcm.size.toLong()).toInt()
            if (to > from) total += (to - from)
        }
        val out = FloatArray(total)
        var at = 0
        for (r in ranges) {
            val from = r.first.coerceIn(0L, pcm.size.toLong()).toInt()
            val to = (r.last + 1L).coerceIn(0L, pcm.size.toLong()).toInt()
            if (to > from) {
                pcm.copyInto(out, at, from, to)
                at += (to - from)
            }
        }
        return out
    }

    private fun transcribePiece(modelHandle: Long, pcm: FloatArray, language: String?): String {
        if (stopped.get()) return ""
        val audio = if (pcm.size < SAMPLE_RATE) pcm.copyOf(SAMPLE_RATE) else pcm
        val status = IntArray(1)
        val runNo = activeRunNumber.incrementAndGet()
        val text = modelLock.read {
            if (activeModelPtr != modelHandle || stopped.get()) return ""
            Native.run(modelHandle, runNo, audio, audio.size, language, null, status)
                .toString(Charsets.UTF_8).trim()
        }
        return when (status[0]) {
            Native.OK -> text
            Native.TRUNCATED, Native.REPETITION -> {
                if (audio.size < 4 * SAMPLE_RATE || stopped.get()) return text
                val cut = Engine.quietestPoint(audio)
                val first = transcribePiece(modelHandle, audio.copyOfRange(0, cut), language)
                val second = transcribePiece(modelHandle, audio.copyOfRange(cut, audio.size), language)
                TextJoiner.join(listOf(first, second))
            }
            else -> throw IllegalStateException("transcribe.cpp error ${status[0]}")
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    /** Kill immediately on unbind so Android's Cached App Freezer cannot hold WorkerLease open. */
    override fun onDestroy() {
        Process.killProcess(Process.myPid())
    }

    companion object {
        private const val TAG = "SpeechDogCollieWorker"
        private const val SAMPLE_RATE = 16_000
        private const val MAX_SECONDS = 20 * 60
        private const val MAX_DECODED_SAMPLES = MAX_SECONDS * SAMPLE_RATE
        private const val MAX_TRANSCRIPT_BYTES = 256 * 1024
        private const val INFERENCE_TIMEOUT_MS = 30L * 60L * 1000L

        // Retained until process exit, including while native cancellation is in progress.
        @Suppress("unused")
        private var processLease: ParcelFileDescriptor? = null
    }
}
