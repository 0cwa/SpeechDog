package dev.notune.transcribe.models

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.core.os.BundleCompat
import dev.notune.transcribe.engine.Cpu
import dev.notune.transcribe.engine.ModelInfo
import dev.notune.transcribe.engine.Native
import im.collie.speechdog.worker.ModelDescriptor
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tries an imported model in an android:isolatedProcess worker of its own.
 * Whatever a broken or adversarial file does there, the app and its permissions are safe.
 */
class ModelCheckService : Service() {
    enum class Verdict { GOOD, NO_SPEECH_MODEL, DOES_NOT_LOAD, DOES_NOT_RUN }

    private val thread = HandlerThread("model-check").apply { start() }

    override fun onBind(intent: Intent): IBinder = Messenger(
        Handler(thread.looper) { message ->
            if (message.sendingUid != applicationInfo.uid) {
                Log.w(TAG, "rejected model check from uid ${message.sendingUid}")
                return@Handler true
            }
            val pfd = BundleCompat.getParcelable(message.data, FD, ParcelFileDescriptor::class.java)
            val offset = message.data.getLong(OFFSET, 0L)
            val length = message.data.getLong(LENGTH, 0L)
            val threads = message.data.getInt(THREADS, 2).coerceIn(1, 8)
            val verdict = try {
                if (pfd == null || offset < 0L || length <= 0L || offset > Long.MAX_VALUE - length) {
                    runCatching { pfd?.close() }
                    Verdict.DOES_NOT_LOAD
                } else {
                    pfd.use { check("fd:${it.fd}@$offset+$length", threads) }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "model check", e)
                Verdict.DOES_NOT_RUN
            }
            runCatching {
                message.replyTo.send(Message.obtain().apply { data = Bundle().apply { putString(VERDICT, verdict.name) } })
            }
            true
        },
    ).binder

    private fun check(path: String, threads: Int): Verdict {
        Native.initialize(Cpu.candidates(), applicationInfo.nativeLibraryDir)
        val status = IntArray(1)
        val fields = Native.inspect(path, status) ?: return Verdict.DOES_NOT_LOAD
        if (!ModelInfo.parse(fields).recognizesSpeech) return Verdict.NO_SPEECH_MODEL
        val handle = Native.open(path, threads, status)
        if (handle == 0L) return Verdict.DOES_NOT_LOAD
        try {
            val language = ModelInfo.parse(Native.describe(handle)).run { if (detectsLanguage) null else languages.firstOrNull() }
            Native.run(handle, 1, FloatArray(2 * 16_000), 2 * 16_000, language, null, status)
            return if (status[0] == Native.OK) Verdict.GOOD else Verdict.DOES_NOT_RUN
        } finally {
            Native.close(handle)
        }
    }

    /** Nobody needs this process any more. Its memory is worth more elsewhere. */
    override fun onDestroy() = Process.killProcess(Process.myPid())

    companion object {
        private const val TAG = "OfflineVoice"
        private const val FD = "fd"
        private const val OFFSET = "offset"
        private const val LENGTH = "length"
        private const val THREADS = "threads"
        private const val VERDICT = "verdict"
        private const val TIMEOUT_MILLIS = 180_000L

        suspend fun check(context: Context, path: String): Verdict {
            val descriptor = runCatching { ModelDescriptor.forFile(File(path)) }.getOrNull()
                ?: return Verdict.DOES_NOT_LOAD
            return descriptor.use { desc ->
                val answer = CompletableDeferred<Verdict>()
                val inbox = Messenger(
                    Handler(Looper.getMainLooper()) { message ->
                        val senderAppId = message.sendingUid % 100_000
                        if (senderAppId !in 99_000..99_999) {
                            answer.complete(Verdict.DOES_NOT_RUN)
                            return@Handler true
                        }
                        val parsed = runCatching {
                            Verdict.valueOf(message.data.getString(VERDICT) ?: "")
                        }.getOrDefault(Verdict.DOES_NOT_RUN)
                        answer.complete(parsed)
                        true
                    },
                )
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        val question = Message.obtain().apply {
                            replyTo = inbox
                            data = Bundle().apply {
                                putParcelable(FD, desc.fd)
                                putLong(OFFSET, desc.offset)
                                putLong(LENGTH, desc.length)
                                putInt(THREADS, Cpu.threads)
                            }
                        }
                        runCatching { Messenger(binder).send(question) }.onFailure { answer.complete(Verdict.DOES_NOT_RUN) }
                    }

                    /** The process died: the model crashed it or needs more memory than there is. */
                    override fun onServiceDisconnected(name: ComponentName) {
                        answer.complete(Verdict.DOES_NOT_RUN)
                    }

                    override fun onBindingDied(name: ComponentName) {
                        answer.complete(Verdict.DOES_NOT_RUN)
                    }

                    override fun onNullBinding(name: ComponentName) {
                        answer.complete(Verdict.DOES_NOT_RUN)
                    }
                }
                val bound = context.bindService(
                    Intent(context, ModelCheckService::class.java), connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                )
                try {
                    if (!bound) return Verdict.DOES_NOT_RUN
                    withTimeoutOrNull(TIMEOUT_MILLIS) { answer.await() } ?: Verdict.DOES_NOT_RUN
                } finally {
                    runCatching { context.unbindService(connection) }
                }
            }
        }
    }
}
