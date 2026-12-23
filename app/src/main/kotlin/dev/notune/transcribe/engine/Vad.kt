package dev.notune.transcribe.engine

import android.content.Context
import dev.notune.transcribe.app
import im.collie.speechdog.worker.ModelDescriptor
import im.collie.speechdog.worker.WorkerHandle
import java.io.Closeable
import java.io.IOException
import kotlin.math.sqrt

/**
 * Tells speech from silence and noise, one [FRAME] at a time. Not thread-safe.
 *
 * After a loud word the model is deaf to quiet ones for a while, even to normal speech at arm's length.
 * So it hears everything at about the same loudness.
 */
class Vad(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val isolated = context.app.isolatedEngine
    private var handle: WorkerHandle? = openHandle()
    private val leveler = Leveler()

    private fun openHandle(): WorkerHandle =
        ModelDescriptor.forAsset(appContext, "vad.gguf").use { isolated.vadOpen(it) }
            ?: throw IOException("The voice detection model does not load")

    /** Speech probability from 0 to 1 of a frame. */
    fun probability(frame: FloatArray): Float {
        require(frame.size == FRAME)
        val current = handle ?: return 0f
        val activeHandle = if (current.epoch == isolated.currentEpoch()) {
            current
        } else {
            runCatching { openHandle() }.getOrNull()?.also { handle = it } ?: return 0f
        }
        return isolated.vadFeed(activeHandle, leveler.level(frame))?.lastOrNull() ?: 0f
    }

    fun reset() {
        leveler.reset()
        handle?.let { isolated.vadReset(it) }
    }

    override fun close() {
        handle?.let { isolated.vadClose(it) }
        handle = null
    }

    companion object {
        const val FRAME = 512
    }
}

/**
 * Raises quiet sound to the loudness of normal speech, by 30 dB at most, and leaves loud sound as it is.
 * The numbers are measured: slower misses the first words of a quiet voice, and noise is still not taken for speech.
 */
internal class Leveler {
    private var level = 0f

    /** Follows a louder sound at once and a quieter one within a second. */
    fun level(frame: FloatArray): FloatArray {
        var energy = 0f
        for (x in frame) energy += x * x
        level = maxOf(sqrt(energy / frame.size), level * 0.9f)
        val gain = (SPEECH / maxOf(level, 1e-6f)).coerceIn(1f, 32f)
        return if (gain == 1f) frame else FloatArray(frame.size) { (frame[it] * gain).coerceIn(-1f, 1f) }
    }

    fun reset() {
        level = 0f
    }

    private companion object {
        const val SPEECH = 0.05f
    }
}
