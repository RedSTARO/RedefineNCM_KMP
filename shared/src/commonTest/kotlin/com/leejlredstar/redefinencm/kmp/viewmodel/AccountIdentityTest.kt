package com.leejlredstar.redefinencm.kmp.viewmodel

import com.leejlredstar.redefinencm.kmp.data.ncmCredentialKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AccountIdentityTest {
    @Test
    fun cookieFingerprintIsStableAndCredentialSpecific() {
        val cookie = "MUSIC_U=session-a; __csrf=token-a"
        assertEquals(ncmCredentialKey(cookie), ncmCredentialKey(cookie))
        assertNotEquals(
            ncmCredentialKey(cookie),
            ncmCredentialKey("MUSIC_U=session-b; __csrf=token-a"),
        )
    }

    @Test
    fun emptyCookieHasNoUsableMarker() {
        assertEquals("", ncmCredentialKey(""))
        assertFalse(isCachedAccountIdentityValid("", 42L, ncmCredentialKey("")))
    }

    @Test
    fun cachedUidIsAcceptedOnlyForTheCookieItWasBoundTo() {
        val oldCookie = "MUSIC_U=old"
        val newCookie = "MUSIC_U=new"
        val oldFingerprint = ncmCredentialKey(oldCookie)

        assertTrue(isCachedAccountIdentityValid(oldCookie, 42L, oldFingerprint))
        assertFalse(isCachedAccountIdentityValid(newCookie, 42L, oldFingerprint))
        assertFalse(isCachedAccountIdentityValid(oldCookie, 0L, oldFingerprint))
    }
}
