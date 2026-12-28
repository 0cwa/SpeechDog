/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SharedMemory
import dev.notune.transcribe.app
import dev.notune.transcribe.engine.Cpu
import dev.notune.transcribe.models.InstalledModel
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.worker.ModelDescriptor
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal object TranscriptionErrors {
    const val ERROR_FAILED = 1
    const val ERROR_CANCELLED = 2
    const val ERROR_TEARDOWN_UNCONFIRMED = 3
    const val ERROR_NO_MODEL = 4
    const val ERROR_INVALID_AUDIO = 5
    const val ERROR_BUSY = 6
    const val ERROR_UNAUTHORIZED = 7
}

/**
 * Manages one isolated `:collie_worker` transcription session.
 * Publishes exactly one terminal callback and blocks `cancel()` until worker process exit
 * is confirmed via Binder `linkToDeath` and `WorkerLease` release.
 */
internal class TranscriptionSession(
    private val context: Context,
    val id: Long,
    val uid: Int,
    private val model: InstalledModel,
    source: ParcelFileDescriptor,
    private val mimeType: String,
    private val pcmSampleRate: Int,
    private val pcmChannelCount: Int,
    private val languageHint: String?,
    private val lease: ParcelFileDescriptor,
    private val client: ITranscriptionCallback,
    private val streaming: Boolean,
    private val onSlotReleased: (Boolean) -> Unit,
    private val onFinished: () -> Unit,
) {
    private val audio = AudioBuffer(source, context.cacheDir)
    private val lock = Any()
    private val terminalLock = Any()
    private val ended = AtomicBoolean(false)
    private val finishedCalled = AtomicBoolean(false)
    private val terminationRequested = CountDownLatch(1)
    private val pendingText = AtomicReference<String?>(null)
    private val prepareDone = CountDownLatch(1)
    private val connectionReady = CountDownLatch(1)
    private val workerObserved = CountDownLatch(1)
    private val cleanupDone = CountDownLatch(1)

    @Volatile private var workerUid = -1
    @Volatile private var teardownConfirmed = false

    private var nextSequence = 0L
    private var outstandingSequence = 0L
    private var lastSegmentStart = 0L
    private var segmentBytes = 0
    private var segmentCount = 0
    private var previewsFull = false

    private class WorkerRef(val binder: IBinder) {
        val worker: ICollieWorker = ICollieWorker.Stub.asInterface(binder)
        val died = CountDownLatch(1)
    }

    private var worker: WorkerRef? = null
    private var bound = false
    private var inputsReady = false
    private var fenced = false
    private var observeAfterFence = false
    private var cancelled = false
    private var handoffAttempted = false

    private var memory: SharedMemory? = null
    private var modelDesc: ModelDescriptor? = null
    private var vadDesc: ModelDescriptor? = null

    fun start() {
        Thread({ prepare() }, "speechdog-prepare").start()
        Thread({
            try {
                if (!prepareDone.await(60, TimeUnit.SECONDS)) {
                    complete(null, TranscriptionErrors.ERROR_FAILED)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "speechdog-transfer-deadline").start()
    }

    private fun prepare() {
        var failedCode = 0
        try {
            if (ended.get()) return
            // Release main interactive engine's worker memory so we avoid holding two loaded models at once.
            runCatching { context.app.engine.releaseMemory() }

            if (synchronized(lock) { fenced || ended.get() }) return
            val didBind = try {
                context.bindService(
                    Intent(context, CollieWorkerService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                )
            } catch (e: SecurityException) {
                runCatching { context.unbindService(connection) }
                throw e
            }
            val unbindImmediately = synchronized(lock) {
                if (!didBind) {
                    bound = false
                    true
                } else if (fenced || ended.get()) {
                    bound = false
                    true
                } else {
                    bound = true
                    false
                }
            }
            if (unbindImmediately) {
                runCatching { context.unbindService(connection) }
                if (!didBind) failedCode = TranscriptionErrors.ERROR_FAILED
                return
            }

            Thread({
                try {
                    if (!connectionReady.await(10, TimeUnit.SECONDS)) {
                        val expired = synchronized(lock) {
                            val stillWaiting = connectionReady.count != 0L
                            if (stillWaiting) fenced = true
                            stillWaiting
                        }
                        if (expired) complete(null, TranscriptionErrors.ERROR_FAILED)
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }, "speechdog-bind-deadline").start()

            if (ended.get()) return
            val localModel = ModelDescriptor.forModel(context, model)
            synchronized(lock) {
                if (ended.get() || fenced) {
                    localModel.close()
                    return
                }
                modelDesc = localModel
            }

            val localVad = ModelDescriptor.forAsset(context, "vad.gguf")
            synchronized(lock) {
                if (ended.get() || fenced) {
                    localVad.close()
                    return
                }
                vadDesc = localVad
            }

            val localAudio = try {
                audio.read()
            } catch (_: Exception) {
                failedCode = TranscriptionErrors.ERROR_INVALID_AUDIO
                return
            }
            synchronized(lock) {
                if (ended.get() || fenced) {
                    localAudio.close()
                    return
                }
                memory = localAudio
                inputsReady = true
            }
        } catch (_: Exception) {
            failedCode = TranscriptionErrors.ERROR_FAILED
        } finally {
            prepareDone.countDown()
            if (failedCode != 0) complete(null, failedCode)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            Thread({ connectWorker(binder) }, "speechdog-connect").start()
        }

        private fun connectWorker(binder: IBinder) {
            val ref = WorkerRef(binder)
            val current = ref.worker
            try {
                synchronized(lock) {
                    if ((fenced && !observeAfterFence) || worker != null) return
                    worker = ref
                }
                try {
                    binder.linkToDeath({ ref.died.countDown() }, 0)
                } catch (_: DeadObjectException) {
                    ref.died.countDown()
                    complete(null, TranscriptionErrors.ERROR_FAILED)
                    return
                } finally {
                    workerObserved.countDown()
                }
                if (ended.get()) return

                val actualUid = current.workerUid()
                val appId = actualUid % 100_000
                if (appId !in 99_000..99_999) {
                    throw SecurityException("Not an isolated worker (uid=$actualUid)")
                }
                synchronized(lock) {
                    if (fenced) return
                    workerUid = actualUid
                    connectionReady.countDown()
                }

                Thread({
                    try {
                        if (!terminationRequested.await(31, TimeUnit.MINUTES)) {
                            complete(null, TranscriptionErrors.ERROR_FAILED)
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }, "speechdog-session-deadline").start()

                prepareDone.await()
                val localAudio: SharedMemory
                val localModel: ModelDescriptor
                val localVad: ModelDescriptor
                synchronized(lock) {
                    if (fenced || ended.get() || !bound || !inputsReady) return
                    localAudio = memory ?: return
                    localModel = modelDesc ?: return
                    localVad = vadDesc ?: return
                    handoffAttempted = true
                }

                current.transcribe(
                    localAudio,
                    mimeType,
                    pcmSampleRate,
                    pcmChannelCount,
                    languageHint,
                    localModel.fd,
                    localModel.offset,
                    localModel.length,
                    localVad.fd,
                    localVad.offset,
                    localVad.length,
                    lease,
                    Cpu.threads,
                    workerCallback,
                    streaming,
                )
            } catch (_: Exception) {
                complete(null, TranscriptionErrors.ERROR_FAILED)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            connectionReady.countDown()
            complete(null, TranscriptionErrors.ERROR_FAILED)
        }

        override fun onBindingDied(name: ComponentName) = bindingEnded()
        override fun onNullBinding(name: ComponentName) = bindingEnded()

        private fun bindingEnded() {
            synchronized(lock) { fenced = true }
            connectionReady.countDown()
            complete(null, TranscriptionErrors.ERROR_FAILED)
        }
    }

    private val workerCallback = object : ICollieWorkerCallback.Stub() {
        override fun onStarted() {}

        override fun onSegment(startMs: Long, endMs: Long, text: String?) {
            if (Binder.getCallingUid() != workerUid) return
            synchronized(terminalLock) {
                if (!streaming || ended.get() || previewsFull || outstandingSequence != 0L) return
                val bytes = text?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0
                if (startMs < lastSegmentStart || endMs < startMs || endMs > 20L * 60L * 1000L || bytes == 0 || bytes > 4096) {
                    previewsFull = true
                    return
                }
                if (segmentBytes + bytes > 256 * 1024 || segmentCount >= 4096) {
                    previewsFull = true
                    return
                }
                lastSegmentStart = startMs
                segmentBytes += bytes
                segmentCount++
                outstandingSequence = ++nextSequence
                try {
                    client.onSegment(id, outstandingSequence, startMs, endMs, text)
                } catch (_: RemoteException) {
                    previewsFull = true
                }
            }
        }

        override fun onResult(text: String?) {
            if (Binder.getCallingUid() != workerUid) return
            if (text == null || text.toByteArray(StandardCharsets.UTF_8).size > 256 * 1024) {
                complete(null, TranscriptionErrors.ERROR_FAILED)
                return
            }
            complete(text, 0)
        }

        override fun onError(errorCode: Int) {
            if (Binder.getCallingUid() != workerUid) return
            val safeCode = if (errorCode in 1..7) errorCode else TranscriptionErrors.ERROR_FAILED
            complete(null, safeCode)
        }
    }

    fun acknowledge(sequence: Long) {
        synchronized(terminalLock) {
            if (!ended.get() && streaming && sequence > 0L && outstandingSequence == sequence) {
                outstandingSequence = 0L
            }
        }
    }

    private fun complete(text: String?, error: Int) {
        synchronized(terminalLock) {
            if (!ended.compareAndSet(false, true)) return
            terminationRequested.countDown()
            pendingText.set(text)
            Thread({ cleanupAndPublish(error) }, "speechdog-cleanup").start()
        }
    }

    fun cancel() {
        requestCancel()
        try {
            if (!cleanupDone.await(20, TimeUnit.SECONDS) || !teardownConfirmed) {
                throw IllegalStateException("Worker teardown was not confirmed")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while stopping worker", e)
        }
    }

    fun requestCancel() {
        synchronized(terminalLock) {
            cancelled = true
            pendingText.set(null)
            if (ended.compareAndSet(false, true)) {
                terminationRequested.countDown()
                Thread({ cleanupAndPublish(TranscriptionErrors.ERROR_CANCELLED) }, "speechdog-cleanup").start()
            }
        }
    }

    private fun publishUnconfirmed() {
        synchronized(lock) { fenced = true }
        pendingText.set(null)
        try {
            client.onError(id, TranscriptionErrors.ERROR_TEARDOWN_UNCONFIRMED)
        } catch (_: RemoteException) {
        } finally {
            cleanupDone.countDown()
        }
    }

    private fun closeInputs() {
        val localMem: SharedMemory?
        val localModel: ModelDescriptor?
        val localVad: ModelDescriptor?
        synchronized(lock) {
            localMem = memory
            memory = null
            localModel = modelDesc
            modelDesc = null
            localVad = vadDesc
            vadDesc = null
        }
        runCatching { localMem?.close() }
        runCatching { localModel?.close() }
        runCatching { localVad?.close() }
    }

    private fun takeBinding(): Boolean = synchronized(lock) {
        val wasBound = bound
        bound = false
        wasBound
    }

    private fun unbind() {
        runCatching { context.unbindService(connection) }
    }

    private fun retireBeforeHandoff(wasBound: Boolean): Boolean {
        if (!wasBound) return true
        workerObserved.await(2, TimeUnit.SECONDS)
        val current = synchronized(lock) {
            observeAfterFence = false
            worker
        }
        if (takeBinding()) unbind()
        return current == null || current.died.await(5, TimeUnit.SECONDS)
    }

    private fun finish(error: Int, published: Boolean, confirmed: Boolean) {
        if (!finishedCalled.compareAndSet(false, true)) return
        synchronized(terminalLock) {
            teardownConfirmed = confirmed
            val text = pendingText.getAndSet(null)
            onSlotReleased(confirmed)
            try {
                if (!published) {
                    when {
                        !confirmed -> client.onError(id, TranscriptionErrors.ERROR_TEARDOWN_UNCONFIRMED)
                        cancelled -> client.onError(id, TranscriptionErrors.ERROR_CANCELLED)
                        text == null -> client.onError(id, error)
                        else -> client.onResult(id, text)
                    }
                }
            } catch (_: RemoteException) {
            } finally {
                onFinished()
                cleanupDone.countDown()
            }
        }
    }

    private fun cleanupAndPublish(error: Int) {
        audio.close()
        var published = false
        var confirmed = false
        try {
            // Fence before waiting so prepare() cannot bind or hand off new work.
            synchronized(lock) { fenced = true }
            if (!prepareDone.await(5, TimeUnit.SECONDS)) {
                publishUnconfirmed()
                published = true
                prepareDone.await()
            }

            var wasBound = false
            var handedOff = false
            var current: WorkerRef? = null
            synchronized(lock) {
                fenced = true
                wasBound = bound
                handedOff = handoffAttempted
                current = worker
                observeAfterFence = wasBound && !handedOff
            }

            confirmed = if (!handedOff) {
                retireBeforeHandoff(wasBound)
            } else {
                val ref = current
                if (ref == null) {
                    false
                } else {
                    // Request cooperative cancel briefly, then unbind (onDestroy kills process synchronously).
                    val cancelDone = CountDownLatch(1)
                    Thread({
                        runCatching { ref.worker.cancel() }
                        cancelDone.countDown()
                    }, "speechdog-worker-cancel").start()
                    cancelDone.await(500, TimeUnit.MILLISECONDS)
                    if (takeBinding()) unbind()
                    if (!ref.died.await(5, TimeUnit.SECONDS)) {
                        if (!published) {
                            publishUnconfirmed()
                            published = true
                        }
                        ref.died.await()
                    }
                    true
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            confirmed = false
        } catch (_: Throwable) {
            confirmed = false
        } finally {
            if (takeBinding()) unbind()
            closeInputs()
            synchronized(lock) {
                worker = null
                bound = false
            }
            runCatching { lease.close() }
            finish(error, published, confirmed)
        }
    }
}
