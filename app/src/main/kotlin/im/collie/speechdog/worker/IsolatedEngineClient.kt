/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.worker

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.os.SharedMemory
import android.system.OsConstants
import android.util.Log
import dev.notune.transcribe.engine.Cpu
import dev.notune.transcribe.engine.Native
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Opaque handle scoped to a specific `:engine_worker` process epoch. */
internal data class WorkerHandle(val epoch: Int, val token: Long)

/**
 * Main-process client for the isolated `:engine_worker` service.
 * Ensures the main SpeechDog process never loads transcribe.cpp or Silero VAD native code,
 * and never performs blocking IPC or lock acquisition on Android's UI thread.
 */
internal class IsolatedEngineClient(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val epoch = AtomicInteger(0)

    private data class ActiveWorker(val epoch: Int, val proxy: IEngineWorker, val connection: ServiceConnection)

    @Volatile private var active: ActiveWorker? = null

    fun currentEpoch(): Int = epoch.get()

    private fun requireWorker(): ActiveWorker {
        active?.let { existing ->
            if (existing.proxy.asBinder().isBinderAlive) return existing
        }
        synchronized(lock) {
            active?.let { existing ->
                if (existing.proxy.asBinder().isBinderAlive) return existing
            }
            unbindLocked()
            val connected = CountDownLatch(1)
            val binderRef = AtomicReference<IBinder?>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    // Never run Binder IPC or acquire `lock` on Android's UI thread.
                    binderRef.set(binder)
                    connected.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    val b = binderRef.get()
                    if (b != null) markDeadAsync(b)
                    connected.countDown()
                }

                override fun onBindingDied(name: ComponentName) {
                    val b = binderRef.get()
                    if (b != null) markDeadAsync(b)
                    connected.countDown()
                }

                override fun onNullBinding(name: ComponentName) {
                    connected.countDown()
                }
            }
            val intent = Intent(appContext, EngineWorkerService::class.java)
            val bound = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            if (!bound) {
                runCatching { appContext.unbindService(connection) }
                throw IOException("Cannot bind isolated EngineWorkerService")
            }
            if (!connected.await(15, TimeUnit.SECONDS)) {
                runCatching { appContext.unbindService(connection) }
                throw IOException("Timed out waiting for isolated EngineWorkerService")
            }
            val binder = binderRef.get() ?: run {
                runCatching { appContext.unbindService(connection) }
                throw IOException("Isolated EngineWorkerService returned null binder")
            }
            try {
                val proxy = IEngineWorker.Stub.asInterface(binder)
                val uid = proxy.workerUid()
                val appId = uid % 100_000
                if (appId !in 99_000..99_999) {
                    throw SecurityException("EngineWorkerService is not running in an isolated process (uid=$uid)")
                }
                proxy.initialize(Cpu.threads)
                binder.linkToDeath({ markDeadAsync(binder) }, 0)
                val workerEpoch = epoch.incrementAndGet()
                val created = ActiveWorker(workerEpoch, proxy, connection)
                active = created
                return created
            } catch (t: Throwable) {
                runCatching { appContext.unbindService(connection) }
                throw IOException("Isolated EngineWorkerService failed to initialize", t)
            }
        }
    }

    private fun markDeadAsync(deadBinder: IBinder) {
        Thread({
            synchronized(lock) {
                if (active?.proxy?.asBinder() === deadBinder) {
                    unbindLocked()
                    epoch.incrementAndGet()
                }
            }
        }, "speechdog-engine-death").start()
    }

    private fun onRemoteFailure(worker: ActiveWorker) {
        synchronized(lock) {
            if (active === worker) {
                unbindLocked()
                epoch.incrementAndGet()
            }
        }
    }

    private fun unbindLocked() {
        val old = active
        active = null
        if (old != null) {
            runCatching { appContext.unbindService(old.connection) }
        }
    }

    fun releaseWorker() {
        synchronized(lock) {
            unbindLocked()
            epoch.incrementAndGet()
        }
    }

    private fun activeFor(handle: WorkerHandle): ActiveWorker? {
        val current = active ?: return null
        if (current.epoch != handle.epoch || !current.proxy.asBinder().isBinderAlive) return null
        return current
    }

    fun inspect(descriptor: ModelDescriptor): Array<String>? {
        val worker = try {
            requireWorker()
        } catch (e: Exception) {
            Log.w(TAG, "isolated inspect bind failed: ${e.message}")
            return null
        }
        return try {
            worker.proxy.inspect(descriptor.fd, descriptor.offset, descriptor.length)
        } catch (e: RemoteException) {
            onRemoteFailure(worker)
            Log.w(TAG, "isolated inspect failed: ${e.message}")
            null
        } catch (e: Exception) {
            Log.w(TAG, "isolated inspect failed: ${e.message}")
            null
        }
    }

    fun openModel(descriptor: ModelDescriptor, statusOut: IntArray): WorkerHandle? {
        val worker = requireWorker()
        return try {
            val bundle = worker.proxy.openModel(descriptor.fd, descriptor.offset, descriptor.length)
            statusOut[0] = bundle.getInt(EngineWorkerService.KEY_STATUS, -1)
            val token = bundle.getLong(EngineWorkerService.KEY_HANDLE, 0L)
            if (token == 0L) null else WorkerHandle(worker.epoch, token)
        } catch (e: RemoteException) {
            onRemoteFailure(worker)
            throw IOException("Engine worker died opening model", e)
        }
    }

    fun describeModel(handle: WorkerHandle): Array<String>? {
        val worker = activeFor(handle) ?: return null
        return try {
            worker.proxy.describeModel(handle.token)
        } catch (e: RemoteException) {
            onRemoteFailure(worker)
            null
        }
    }

    fun closeModel(handle: WorkerHandle) {
        val worker = activeFor(handle) ?: return
        runCatching { worker.proxy.closeModel(handle.token) }
    }

    fun runModel(
        handle: WorkerHandle,
        number: Long,
        pcm: FloatArray,
        language: String?,
        translateTo: String?,
        statusOut: IntArray,
    ): String {
        val worker = activeFor(handle) ?: throw IOException("Model handle epoch expired")
        val byteSize = maxOf(4, pcm.size * 4)
        val mem = SharedMemory.create("speechdog-pcm", byteSize)
        try {
            val buf = mem.mapReadWrite()
            try {
                buf.order(ByteOrder.nativeOrder()).asFloatBuffer().put(pcm)
            } finally {
                SharedMemory.unmap(buf)
            }
            check(mem.setProtect(OsConstants.PROT_READ)) { "Cannot seal PCM shared memory" }
            val result = worker.proxy.runModel(handle.token, number, mem, pcm.size, language, translateTo)
            statusOut[0] = result.getInt(EngineWorkerService.KEY_STATUS, -1)
            return result.getString(EngineWorkerService.KEY_TEXT).orEmpty()
        } catch (e: RemoteException) {
            onRemoteFailure(worker)
            throw IOException("Engine worker died during inference", e)
        } finally {
            mem.close()
        }
    }

    fun cancelRun(handle: WorkerHandle, number: Long) {
        val worker = activeFor(handle) ?: return
        runCatching { worker.proxy.cancelRun(handle.token, number) }
    }

    fun streamBegin(handle: WorkerHandle, number: Long, language: String?): Int {
        val worker = activeFor(handle) ?: return -1
        return try {
            worker.proxy.streamBegin(handle.token, number, language)
        } catch (_: RemoteException) {
            onRemoteFailure(worker)
            -1
        }
    }

    fun streamFeed(handle: WorkerHandle, number: Long, pcm: FloatArray): Int {
        val worker = activeFor(handle) ?: return -1
        return try {
            worker.proxy.streamFeed(handle.token, number, pcm, pcm.size)
        } catch (_: RemoteException) {
            onRemoteFailure(worker)
            -1
        }
    }

    fun streamFinish(handle: WorkerHandle, number: Long): Int {
        val worker = activeFor(handle) ?: return -1
        return try {
            worker.proxy.streamFinish(handle.token, number)
        } catch (_: RemoteException) {
            onRemoteFailure(worker)
            -1
        }
    }

    fun streamText(handle: WorkerHandle): String {
        val worker = activeFor(handle) ?: return ""
        return try {
            worker.proxy.streamText(handle.token)
        } catch (_: RemoteException) {
            onRemoteFailure(worker)
            ""
        }
    }

    fun streamClose(handle: WorkerHandle) {
        val worker = activeFor(handle) ?: return
        runCatching { worker.proxy.streamClose(handle.token) }
    }

    fun vadOpen(descriptor: ModelDescriptor): WorkerHandle? {
        val worker = requireWorker()
        return try {
            val token = worker.proxy.vadOpen(descriptor.fd, descriptor.offset, descriptor.length)
            if (token == 0L) null else WorkerHandle(worker.epoch, token)
        } catch (e: RemoteException) {
            onRemoteFailure(worker)
            throw IOException("Engine worker died opening VAD", e)
        }
    }

    fun vadFeed(handle: WorkerHandle, pcm: FloatArray): FloatArray? {
        val worker = activeFor(handle) ?: return null
        return try {
            worker.proxy.vadFeed(handle.token, pcm, pcm.size)
        } catch (_: RemoteException) {
            onRemoteFailure(worker)
            null
        }
    }

    fun vadReset(handle: WorkerHandle) {
        val worker = activeFor(handle) ?: return
        runCatching { worker.proxy.vadReset(handle.token) }
    }

    fun vadClose(handle: WorkerHandle) {
        val worker = activeFor(handle) ?: return
        runCatching { worker.proxy.vadClose(handle.token) }
    }

    companion object {
        private const val TAG = "SpeechDogEngineClient"

        fun statusText(status: Int): String = when (status) {
            Native.OK -> "ok"
            Native.TRUNCATED -> "output truncated"
            Native.REPETITION -> "repetition detected"
            else -> "engine error $status"
        }
    }
}
