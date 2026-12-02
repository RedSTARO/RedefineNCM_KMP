package com.leejlredstar.redefinencm.kmp.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class DynamicColorBranchTest {
    @Test
    fun availablePlatformSchemeDoesNotInvokeArtworkBranch() {
        val dynamic = darkColorScheme()
        assertSame(dynamic, resolveAppColorScheme(dynamic) { error("artwork branch must remain idle") })
    }

    @Test
    fun absentPlatformSchemeStillUsesArtwork() {
        val fallback = lightColorScheme()
        var calls = 0
        assertSame(fallback, resolveAppColorScheme(null) { calls++; fallback })
        assertEquals(1, calls)
    }
}
