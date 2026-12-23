package dev.notune.transcribe.engine

import android.os.Build
import java.io.File

/** Prepares the native engine for this processor. */
internal object Cpu {
    val threads: Int by lazy { fastCores(maxFrequencies()) }

    internal fun candidates(): Array<String> {
        val names = if (Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "x86_64") {
            listOf("haswell", "sse42")
        } else {
            listOf("android_armv8.6_1", "android_armv8.2_2", "android_armv8.2_1", "android_armv8.0_1")
        }
        return names.map { "libggml-cpu-$it.so" }.toTypedArray()
    }

    private fun maxFrequencies(): List<Int> =
        (0 until Runtime.getRuntime().availableProcessors()).map { core ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toInt()
            }.getOrDefault(0)
        }

    /**
     * Every step of a computation waits for its slowest thread, so the small
     * cores of a phone make the whole engine slower. Counts the others.
     */
    fun fastCores(frequencies: List<Int>): Int {
        val slowest = frequencies.minOrNull() ?: return 2
        val fast = frequencies.count { it > slowest }
        return if (fast in 2..6) fast else frequencies.size.coerceIn(1, 4)
    }
}
