/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import dev.notune.transcribe.app
import dev.notune.transcribe.engine.Engine
import dev.notune.transcribe.models.ModelCheckService
import im.collie.speechdog.ipc.TranscriptionErrors
import im.collie.speechdog.ipc.TranscriptionService
import im.collie.speechdog.ipc.v1.ITranscriptionCallback
import im.collie.speechdog.ipc.v1.ITranscriptionService
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * On-device verification for SpeechDog's isolated-process engine, model check, and
 * certificate-authenticated Collie transcription service.
 */
class SpeechDogIsolatedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun mainProcessMaps(): String = File("/proc/self/maps").readText()

    private fun assertMainProcessNeverLoadedNativeWorkers() {
        val maps = mainProcessMaps()
        assertFalse("libofflinevoice.so must never load in main process", maps.contains("libofflinevoice.so"))
        assertFalse("libspeechdog_decoder.so must never load in main process", maps.contains("libspeechdog_decoder.so"))
    }

    private fun bindService(): Pair<ITranscriptionService, ServiceConnection> {
        val intent = Intent(TranscriptionService.ACTION_TRANSCRIBE).setPackage(context.packageName)
        val latch = CountDownLatch(1)
        val ref = AtomicReference<ITranscriptionService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ref.set(ITranscriptionService.Stub.asInterface(binder))
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        assertTrue("bindService failed", context.bindService(intent, conn, Context.BIND_AUTO_CREATE))
        assertTrue("timed out binding TranscriptionService", latch.await(10, TimeUnit.SECONDS))
        return requireNotNull(ref.get()) to conn
    }

    @Test
    fun isolatedEngineAndModelCheckKeepMainProcessClean() {
        val model = context.app.models.selected()
        assumeTrue("A speech model must be installed for engine test", model != null)
        assertMainProcessNeverLoadedNativeWorkers()

        runBlocking {
            val info = context.app.engine.info()
            assertTrue("Model should report languages", info.languages.isNotEmpty())
            if (model!!.file != null) {
                val verdict = ModelCheckService.check(context, model.file!!.path)
                assertEquals(ModelCheckService.Verdict.GOOD, verdict)
            }
        }
        assertMainProcessNeverLoadedNativeWorkers()
    }

    @Test
    fun collieServiceTranscribesAacAndM4aWithTimedSegmentsAndRejectsEdits() {
        assumeTrue("A speech model must be installed", context.app.models.selected() != null)
        val fixturesDir = context.getExternalFilesDir(null)!!
        val aacFile = File(fixturesDir, "speech.aac")
        val m4aFile = File(fixturesDir, "speech.m4a")
        val editsFile = File(fixturesDir, "speech-edits.m4a")
        assumeTrue("Audio fixtures must be staged in ${fixturesDir.path}", aacFile.isFile && m4aFile.isFile && editsFile.isFile)

        val (service, conn) = bindService()
        try {
            val info = service.serviceInfo
            assertEquals(TranscriptionService.API_VERSION, info.getInt(TranscriptionService.KEY_API_VERSION))
            assertTrue("model_ready should be true", info.getBoolean(TranscriptionService.KEY_MODEL_READY))
            val features = info.getStringArrayList(TranscriptionService.KEY_FEATURES).orEmpty()
            assertTrue(features.containsAll(listOf("segments", "audio/aac", "audio/mp4", "audio/pcm")))

            // 1. Transcribe AAC ADTS with streaming segments.
            val aacResult = runTranscription(service, aacFile, "audio/aac", streaming = true)
            assertEquals(0, aacResult.error)
            assertTrue("AAC transcript unexpected: ${aacResult.text}", aacResult.text!!.lowercase().contains("fellow americans"))
            assertTrue("Expected at least one timed segment", aacResult.segments.isNotEmpty())
            var prevStart = 0L
            for (seg in aacResult.segments) {
                assertTrue("segment start monotonic", seg.startMs >= prevStart)
                assertTrue("segment end >= start", seg.endMs >= seg.startMs)
                assertTrue("segment text non-empty", seg.text.isNotBlank())
                prevStart = seg.startMs
            }

            // 2. Transcribe M4A cleanly.
            val m4aResult = runTranscription(service, m4aFile, "audio/mp4", streaming = true)
            assertEquals(0, m4aResult.error)
            assertTrue("M4A transcript unexpected: ${m4aResult.text}", m4aResult.text!!.lowercase().contains("fellow americans"))

            // 3. Reject M4A with edit lists (elst).
            val editsResult = runTranscription(service, editsFile, "audio/mp4", streaming = false)
            assertEquals(TranscriptionErrors.ERROR_INVALID_AUDIO, editsResult.error)

            // 4. Reject unknown session cancellation.
            try {
                service.cancel(999_999L, DummyCallback())
                fail("Expected IllegalStateException for unknown session")
            } catch (_: IllegalStateException) {
                // expected
            }

            assertMainProcessNeverLoadedNativeWorkers()
        } finally {
            context.unbindService(conn)
        }
    }

    @Test
    fun collieServiceBlockingCancelConfirmsWorkerTeardownAndAllowsNextSession() {
        assumeTrue("A speech model must be installed", context.app.models.selected() != null)
        val fixturesDir = context.getExternalFilesDir(null)!!
        val longFile = File(fixturesDir, "min5.pcm")
        val aacFile = File(fixturesDir, "speech.aac")
        assumeTrue("Fixtures min5.pcm and speech.aac must be staged", longFile.isFile && aacFile.isFile)

        val (service, conn) = bindService()
        try {
            val done = CountDownLatch(1)
            val errCode = AtomicInteger(0)
            val cb = object : ITranscriptionCallback.Stub() {
                override fun onSegment(sessionId: Long, sequence: Long, startMs: Long, endMs: Long, text: String?) {}
                override fun onResult(sessionId: Long, transcript: String?) { done.countDown() }
                override fun onError(sessionId: Long, errorCode: Int) {
                    errCode.set(errorCode)
                    done.countDown()
                }
            }
            val pfd = ParcelFileDescriptor.open(longFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val opts = Bundle().apply {
                putBoolean(TranscriptionService.OPT_STREAMING, true)
                putInt(TranscriptionService.OPT_PCM_SAMPLE_RATE, 16_000)
                putInt(TranscriptionService.OPT_PCM_CHANNEL_COUNT, 1)
            }
            val sessionId = pfd.use { service.transcribe(1L, it, "audio/pcm", opts, cb) }
            assertTrue("Expected positive sessionId", sessionId > 0L)
            Thread.sleep(250)
            // Blocking cancel must return only after the isolated worker process has exited.
            service.cancel(sessionId, cb)
            assertTrue("Expected terminal callback after cancel", done.await(10, TimeUnit.SECONDS))
            assertEquals(TranscriptionErrors.ERROR_CANCELLED, errCode.get())

            // Immediately starting another session proves WorkerLease was released by the OS.
            val next = runTranscription(service, aacFile, "audio/aac", streaming = false)
            assertEquals(0, next.error)
            assertTrue("Follow-up transcript failed: ${next.text}", next.text!!.lowercase().contains("fellow americans"))
            assertMainProcessNeverLoadedNativeWorkers()
        } finally {
            context.unbindService(conn)
        }
    }

    private data class Segment(val startMs: Long, val endMs: Long, val text: String)
    private data class RunResult(val text: String?, val error: Int, val segments: List<Segment>)

    private class DummyCallback : ITranscriptionCallback.Stub() {
        override fun onSegment(sessionId: Long, sequence: Long, startMs: Long, endMs: Long, text: String?) {}
        override fun onResult(sessionId: Long, transcript: String?) {}
        override fun onError(sessionId: Long, errorCode: Int) {}
    }

    private fun runTranscription(service: ITranscriptionService, file: File, mime: String, streaming: Boolean): RunResult {
        val done = CountDownLatch(1)
        val textRef = AtomicReference<String?>()
        val errorRef = AtomicInteger(0)
        val segments = CopyOnWriteArrayList<Segment>()
        lateinit var cb: ITranscriptionCallback
        cb = object : ITranscriptionCallback.Stub() {
            override fun onSegment(sessionId: Long, sequence: Long, startMs: Long, endMs: Long, text: String?) {
                if (text != null) segments += Segment(startMs, endMs, text)
                Thread { runCatching { service.ackSegment(sessionId, sequence, cb) } }.start()
            }
            override fun onResult(sessionId: Long, transcript: String?) {
                textRef.set(transcript)
                done.countDown()
            }
            override fun onError(sessionId: Long, errorCode: Int) {
                errorRef.set(errorCode)
                done.countDown()
            }
        }
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val opts = Bundle().apply { putBoolean(TranscriptionService.OPT_STREAMING, streaming) }
        val sessionId = pfd.use { service.transcribe(System.nanoTime(), it, mime, opts, cb) }
        assertTrue("Expected positive sessionId for ${file.name}", sessionId > 0L)
        assertTrue("Timed out transcribing ${file.name}", done.await(60, TimeUnit.SECONDS))
        // Confirm cancel() after confirmed completion returns cleanly.
        service.cancel(sessionId, cb)
        return RunResult(textRef.get(), errorRef.get(), segments.toList())
    }
}
