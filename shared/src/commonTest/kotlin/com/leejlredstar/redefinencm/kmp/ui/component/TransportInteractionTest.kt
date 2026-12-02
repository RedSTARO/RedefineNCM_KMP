package com.leejlredstar.redefinencm.kmp.ui.component

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransportInteractionTest {
    @Test
    fun queueGestureUsesOccurrenceKeysAndSkipsTheLazyHeader() {
        val order = listOf("queue:a:0", "queue:a:1", "queue:b:0")
        assertNull(queueRowAtLazyIndex(order, 1, 0, "queue-header"))
        assertEquals(0, queueRowAtLazyIndex(order, 1, 1, "queue:a:0"))
        assertEquals(1, queueRowAtLazyIndex(order, 1, 2, "queue:a:1"))
        assertEquals(1, queueRowAtLazyIndex(order, 0, 1, "queue:a:1"))
        val optimisticOrder = listOf(order[1], order[0], order[2])
        assertNull(queueRowAtLazyIndex(optimisticOrder, 1, 1, "queue:a:0"))
        assertEquals(1, queueRowAtLazyIndex(optimisticOrder, 1, 2, "queue:a:0"))
    }

    @Test
    fun droppingTheSheetHostClearsRatherThanSuspendsItsModal() {
        val sheets = TransportSheetsState()
        sheets.openComments()
        sheets.commentsRequestedFor = "track"
        sheets.dismissIfUnavailable(available = true)
        assertTrue(sheets.showComments)
        sheets.dismissIfUnavailable(available = false)
        sheets.dismissIfUnavailable(available = true)
        assertFalse(sheets.anyOpen)
        assertNull(sheets.commentsRequestedFor)
    }
}
