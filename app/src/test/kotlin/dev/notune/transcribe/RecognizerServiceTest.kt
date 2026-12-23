package dev.notune.transcribe

import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import dev.notune.transcribe.recognizer.RecognizerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecognizerServiceTest {
    @Test
    fun externalAudioDisablesSilenceAndGiveUpTimers() {
        val options = RecognizerService.optionsFor(Intent(), external = true)
        assertNull(options.stopAfterSilence)
        assertNull(options.giveUpAfter)
    }

    @Test
    fun microphoneAudioKeepsSilenceAndGiveUpTimers() {
        val options = RecognizerService.optionsFor(Intent(), external = false)
        assertEquals(1.5f, options.stopAfterSilence)
        assertEquals(8f, options.giveUpAfter)
    }
}
