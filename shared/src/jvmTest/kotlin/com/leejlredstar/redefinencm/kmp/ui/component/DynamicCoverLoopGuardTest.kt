package com.leejlredstar.redefinencm.kmp.ui.component

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DynamicCoverLoopGuardTest {
    @Test
    fun rewindingRequiresVisibleProgressInEveryPass() {
        val guard = DynamicCoverLoopGuard()
        assertFalse(guard.mayRewind())
        guard.framePresented()
        assertTrue(guard.mayRewind())
        assertFalse(guard.mayRewind())
        guard.framePresented()
        assertTrue(guard.mayRewind())
    }

    @Test
    fun unconvertibleFramesHaveABoundedBudget() {
        val guard = DynamicCoverLoopGuard()
        repeat(7) { assertTrue(guard.maySkip()) }
        assertFalse(guard.maySkip())
        guard.framePresented()
        assertTrue(guard.maySkip())
    }
}
