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
import android.os.Process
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

/**
 * Main-process client for the isolated `:engine_worker` service.
 * Ensures the main SpeechDog process never loads transcribe.cpp or Silero VAD native code.
 */
internal class IsolatedEngineClient(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val epoch = AtomicInteger(0)

    @Volatile private var worker: IEngineWorker? = null
    @Volatile private var currentConnection: ServiceConnection? = null

    fun currentEpoch(): Int = epoch.get()

    private fun requireWorker(): IEngineWorker {
        worker?.let { existing ->
            if (existing.asBinder().isBinderAlive) return existing
        }
        synchronized(lock) {
            worker?.let { existing ->
                if (existing.asBinder().isBinderAlive) return existing
            }
            unbindLocked()
            val connected = CountDownLatch(1)
            var result: IEngineWorker? = null
            var failure: Throwable? = null
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    try {
                        val proxy = IEngineWorker.Stub.asInterface(binder)
                        val uid = proxy.workerUid()
                        val appId = uid % 100_000
                        if (appId !in 99_000..99_999) {
                            throw SecurityException("EngineWorkerService is not running in an isolated process (uid=$uid)")
                        }
                        proxy.initialize(Cpu.threads)
                        binder.linkToDeath({ onWorkerDied(proxy) }, 0)
                        result = proxy
                    } catch (t: Throwable) {
                        failure = t
                    } finally {
                        connected.countDown()
                    }
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    onWorkerDied(result)
                }

                override fun onBindingDied(name: ComponentName) {
                    onWorkerDied(result)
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
            failure?.let {
                runCatching { appContext.unbindService(connection) }
                throw IOException("Isolated EngineWorkerService failed to initialize", it)
            }
            val proxy = result ?: run {
                runCatching { appContext.unbindService(connection) }
                throw IOException("Isolated EngineWorkerService returned null binder")
            }
            worker = proxy
            currentConnection = connection
            epoch.incrementAndGet()
            return proxy
        }
    }

    private fun onWorkerDied(dead: IEngineWorker?) {
        synchronized(lock) {
            if (dead == null || worker === dead) {
                unbindLocked()
                epoch.incrementAndGet()
            }
        }
    }

    private fun unbindLocked() {
        worker = null
        currentConnection?.let { conn ->
            currentConnection = null
            runCatching { appContext.unbindService(conn) }
        }
    }

    fun releaseWorker() {
        synchronized(lock) {
            unbindLocked()
            epoch.incrementAndGet()
        }
    }

    fun inspect(descriptor: ModelDescriptor): Array<String>? =
        try {
            requireWorker().inspect(descriptor.fd, descriptor.offset, descriptor.length)
        } catch (e: Exception) {
            Log.w(TAG, "isolated inspect failed: ${e.message}")
            null
        }

    fun openModel(descriptor: ModelDescriptor, statusOut: IntArray): Long {
        val bundle = requireWorker().openModel(descriptor.fd, descriptor.offset, descriptor.length)
        statusOut[0] = bundle.getInt(EngineWorkerService.KEY_STATUS, -1)
        return bundle.getLong(EngineWorkerService.KEY_HANDLE, 0L)
    }

    fun describeModel(handle: Long): Array<String>? =
        requireWorker().describeModel(handle)

    fun closeModel(handle: Long) {
        val proxy = worker ?: return
        runCatching { proxy.closeModel(handle) }
    }

    fun runModel(
        handle: Long,
        number: Long,
        pcm: FloatArray,
        language: String?,
        translateTo: String?,
        statusOut: IntArray,
    ): String {
        val proxy = requireWorker()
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
            val result = proxy.runModel(handle, number, mem, pcm.size, language, translateTo)
            statusOut[0] = result.getInt(EngineWorkerService.KEY_STATUS, -1)
            return result.getString(EngineWorkerService.KEY_TEXT).orEmpty()
        } finally {
            mem.close()
        }
    }

    fun cancelRun(handle: Long, number: Long) {
        val proxy = worker ?: return
        runCatching { proxy.cancelRun(handle, number) }
    }

    fun streamBegin(handle: Long, number: Long, language: String?): Int =
        requireWorker().streamBegin(handle, number, language)

    fun streamFeed(handle: Long, number: Long, pcm: FloatArray): Int =
        requireWorker().streamFeed(handle, number, pcm, pcm.size)

    fun streamFinish(handle: Long, number: Long): Int =
        requireWorker().streamFinish(handle, number)

    fun streamText(handle: Long): String =
        requireWorker().streamText(handle)

    fun streamClose(handle: Long) {
        val proxy = worker ?: return
        runCatching { proxy.streamClose(handle) }
    }

    fun vadOpen(descriptor: ModelDescriptor): Long =
        requireWorker().vadOpen(descriptor.fd, descriptor.offset, descriptor.length)

    fun vadFeed(handle: Long, pcm: FloatArray): FloatArray? =
        try {
            requireWorker().vadFeed(handle, pcm, pcm.size)
        } catch (e: RemoteException) {
            onWorkerDied(worker)
            null
        }

    fun vadReset(handle: Long) {
        val proxy = worker ?: return
        runCatching { proxy.vadReset(handle) }
    }

    fun vadClose(handle: Long) {
        val proxy = worker ?: return
        runCatching { proxy.vadClose(handle) }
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
