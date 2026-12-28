/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package im.collie.speechdog.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import dev.notune.transcribe.ui.topAppBarScrolledContainerColor
import dev.notune.transcribe.ui.withPureBlack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ThemePureBlackTest {
    @Test
    fun withPureBlackSetsBaseSurfacesToBlackWhilePreservingElevatedContainers() {
        val base = darkColorScheme(
            primary = Color(0xFFF2982B),
            background = Color(0xFF160D09),
            surface = Color(0xFF160D09),
            surfaceDim = Color(0xFF160D09),
            surfaceContainerLowest = Color(0xFF0F0906),
            surfaceContainerLow = Color(0xFF1E130E),
            surfaceContainer = Color(0xFF241712),
            surfaceContainerHigh = Color(0xFF2E1E18),
            surfaceContainerHighest = Color(0xFF39261F),
            outlineVariant = Color(0xFF4E3B31),
        )

        val pureBlack = base.withPureBlack()

        assertEquals(Color.Black, pureBlack.background)
        assertEquals(Color.Black, pureBlack.surface)
        assertEquals(Color.Black, pureBlack.surfaceDim)
        assertEquals(Color.Black, pureBlack.surfaceContainerLowest)

        assertEquals(base.primary, pureBlack.primary)
        assertEquals(base.surfaceContainer, pureBlack.surfaceContainer)
        assertEquals(base.surfaceContainerHigh, pureBlack.surfaceContainerHigh)
        assertEquals(base.surfaceContainerHighest, pureBlack.surfaceContainerHighest)
        assertEquals(base.outlineVariant, pureBlack.outlineVariant)
        assertNotEquals(Color.Black, pureBlack.surfaceContainer)

        assertEquals(Color.Black, pureBlack.topAppBarScrolledContainerColor())
        assertEquals(base.surfaceContainer, base.topAppBarScrolledContainerColor())
        val light = lightColorScheme(surfaceContainer = Color(0xFFF4E9DC))
        assertEquals(light.surfaceContainer, light.topAppBarScrolledContainerColor())
    }
}
