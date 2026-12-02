package com.leejlredstar.redefinencm.kmp.smtc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class SmtcRegistrationCleanupTest {
    @Test
    fun unregistersOpaqueZeroTokenBeforeReleasingCallbackAndCom() {
        val events = mutableListOf<String>()
        closeSmtcRegistration(0L, { events += "remove:$it" }, { events += "disable" },
            { events += "callback" }, { events += "controls" }, { events += "COM" })
        assertEquals(listOf("remove:0", "disable", "callback", "controls", "COM"), events)
    }

    @Test
    fun stillReleasesLaterResourcesIfNativeCleanupThrows() {
        val events = mutableListOf<String>()
        val removeFailure = IllegalStateException("remove")
        val disableFailure = IllegalStateException("disable")
        val first = assertFailsWith<IllegalStateException> {
            closeSmtcRegistration(1L, { throw removeFailure }, { throw disableFailure },
                { events += "callback" }, { events += "controls" }, { events += "COM" })
        }
        assertSame(removeFailure, first)
        assertEquals(listOf(disableFailure), first.suppressed.toList())
        assertEquals(listOf("callback", "controls", "COM"), events)
    }
}
