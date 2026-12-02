package com.leejlredstar.redefinencm.kmp.data.auth

import com.leejlredstar.redefinencm.kmp.util.DEFAULT_SETTINGS_NODE
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import com.leejlredstar.redefinencm.kmp.util.applySettingsBackup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import java.util.UUID

/** A slot's compare-and-write only lands while the stored value is the one it was given. */
class CredentialSlotTest {
    @Test
    fun replaceWritesOnlyWhileTheStoredValueIsTheExpectedOne() = runTest {
        val nodeName = "$DEFAULT_SETTINGS_NODE.test.credential-slot"
        Preferences.userRoot().node(nodeName).removeNode()
        try {
            val slot = QQCredentialSlot(PlatformSettings(nodeName = nodeName))
            slot.write("musicid=1; musickey=a").getOrThrow()

            assertEquals(false, slot.replace(expected = "musicid=1; musickey=b", credential = "x").getOrThrow())
            assertEquals("musicid=1; musickey=a", slot.read())

            assertEquals(true, slot.replace(expected = "musicid=1; musickey=a", credential = "x").getOrThrow())
            assertEquals("x", slot.read())
        } finally {
            Preferences.userRoot().node(nodeName).removeNode()
        }
    }

    @Test
    fun originSwitchClearsOldQqButDoesNotTouchNativeNetease() = runTest {
        val node = "review-auth-${UUID.randomUUID()}"
        try {
            val settings = PlatformSettings(node)
            val qq = QQCredentialSlot(settings)
            val ncm = NeteaseCredentialSlot(settings) {}
            val store = CredentialStore(listOf(qq, ncm))
            qq.setEnabled(SettingKeys.QQ_ENABLED, false, true).getOrThrow()
            qq.write("musicid=1; musickey=fake").getOrThrow()
            ncm.write("MUSIC_U=fake-native").getOrThrow()
            val first = qq.gatewaySession(true)!!
            assertTrue(applySettingsBackup("""{"qqServer":"HTTP://LOCALHOST:8080/other"}""", settings, store))
            assertEquals(first.credential, qq.read())
            assertTrue(applySettingsBackup("""{"qqServer":"http://192.168.1.23:8080/api","server":"https://new.invalid/"}""", settings, store))
            assertEquals("", qq.credentialUpdates().first())
            assertEquals("http://192.168.1.23:8080/api/", qq.gatewaySession(true)?.root)
            assertEquals("MUSIC_U=fake-native", ncm.read())
            assertFalse(qq.replaceGatewayCredential(first, "musicid=1; musickey=late").getOrThrow())
            assertFalse(applySettingsBackup("""{"qqServer":"https://fake:secret@new.invalid/","qqEnabled":false}""", settings, store))
            assertTrue(settings.getBoolean(SettingKeys.QQ_ENABLED, false))
        } finally {
            Preferences.userRoot().node(node).removeNode()
        }
    }

    @Test
    fun webNeteaseNeverReusesAnOldOriginCookieAfterRestart() = runTest {
        val node = "review-auth-${UUID.randomUUID()}"
        try {
            val old = "https://old.invalid/api/"
            val new = "https://new.invalid/"
            val settings = PlatformSettings(node)
            settings.setString(SettingKeys.SERVER, old)
            settings.flush()
            val oldTab = NeteaseCredentialSlot(settings, old) {}
            oldTab.write("MUSIC_U=old-fake").getOrThrow()
            assertEquals("MUSIC_U=old-fake", oldTab.read())
            // Simulate an address-only update from another tab while the old account is still present.
            settings.setString(SettingKeys.SERVER, new)
            settings.flush()
            assertEquals("", oldTab.read())
            assertTrue(oldTab.write("MUSIC_U=late-fake").isFailure)
            val newTab = NeteaseCredentialSlot(settings, new) {}
            assertEquals("", newTab.read())
            newTab.write("MUSIC_U=new-fake").getOrThrow()
            assertEquals("MUSIC_U=new-fake", newTab.read())
            assertEquals("", oldTab.read())
        } finally {
            Preferences.userRoot().node(node).removeNode()
        }
    }

    @Test
    fun disablingOrDeliberatelyResavingTheSameCredentialInvalidatesAnEarlierSnapshot() = runTest {
        val node = "review-auth-${UUID.randomUUID()}"
        try {
            val qq = QQCredentialSlot(PlatformSettings(node))
            val credential = "musicid=1; musickey=fake"
            qq.setEnabled(SettingKeys.QQ_ENABLED, false, true).getOrThrow()
            qq.write(credential).getOrThrow()
            val old = qq.gatewaySession(true)!!
            assertEquals("", qq.gatewaySession(false)?.credential)
            qq.setEnabled(SettingKeys.QQ_ENABLED, false, false).getOrThrow()
            assertNull(qq.gatewaySession(true))
            qq.setEnabled(SettingKeys.QQ_ENABLED, false, true).getOrThrow()
            val current = qq.gatewaySession(true)!!
            assertFalse(qq.replaceGatewayCredential(old, "musicid=1; musickey=late").getOrThrow())
            qq.write(credential).getOrThrow()
            assertFalse(qq.replaceGatewayCredential(current, "musicid=1; musickey=late").getOrThrow())
            assertEquals(credential, qq.read())
        } finally {
            Preferences.userRoot().node(node).removeNode()
        }
    }

    @Test
    fun staleLoginIsRejectedAfterWaitingForTheDurableWriter() = runTest {
        val node = "review-auth-${UUID.randomUUID()}"
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val slot = object : SettingsCredentialSlot(PlatformSettings(node), SettingKeys.QQ_COOKIE) {
                override val provider = com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderId.QQ
                override suspend fun persist(credential: String): Result<Unit> {
                    entered.complete(Unit)
                    release.await()
                    settings.setString(SettingKeys.QQ_COOKIE, credential)
                    settings.flush()
                    return Result.success(Unit)
                }
            }
            val attempts = LoginAttempts()
            val first = launch { slot.write("first").getOrThrow() }
            entered.await()
            val older = attempts.begin()
            val waiting = launch { assertFalse(slot.writeIf("stale") { older.isCurrent }.getOrThrow()) }
            kotlinx.coroutines.yield()
            val newer = attempts.begin()
            val latest = launch { assertTrue(slot.writeIf("latest") { newer.isCurrent }.getOrThrow()) }
            release.complete(Unit)
            first.join(); waiting.join(); latest.join()
            assertEquals("latest", slot.read())
        } finally {
            Preferences.userRoot().node(node).removeNode()
        }
    }

    @Test
    fun updatesStartFromStorageAndFollowEveryWrite() = runTest {
        val nodeName = "$DEFAULT_SETTINGS_NODE.test.credential-slot-updates"
        Preferences.userRoot().node(nodeName).removeNode()
        try {
            val settings = PlatformSettings(nodeName = nodeName)
            settings.setString(SettingKeys.QQ_COOKIE, "musicid=1; musickey=stored")
            val slot = QQCredentialSlot(settings)

            assertEquals("musicid=1; musickey=stored", slot.credentialUpdates().first())
            assertTrue(slot.isSignedIn(slot.credentialUpdates().first()))

            slot.clear().getOrThrow()
            assertEquals("", slot.credentialUpdates().first())
            // A value the gateway cannot use is not an account, however it got stored.
            assertFalse(slot.isSignedIn("musicid=1"))
        } finally {
            Preferences.userRoot().node(nodeName).removeNode()
        }
    }
}
