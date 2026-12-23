/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ipc

import java.nio.ByteBuffer

/**
 * Pure-Rust Symphonia AAC ADTS and M4A decoder.
 * Must only be loaded inside an android:isolatedProcess worker.
 */
internal object AudioDecoderNative {
    init {
        check(android.os.Process.isIsolated()) { "libspeechdog_decoder.so may only load in an isolatedProcess worker" }
        System.loadLibrary("speechdog_decoder")
    }

    external fun decodePcm16k(audio: ByteBuffer): FloatArray?
    external fun cancel()
}
