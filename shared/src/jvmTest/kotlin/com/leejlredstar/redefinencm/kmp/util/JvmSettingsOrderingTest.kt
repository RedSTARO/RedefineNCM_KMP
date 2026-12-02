package com.leejlredstar.redefinencm.kmp.util

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.prefs.AbstractPreferences
import java.util.prefs.BackingStoreException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmSettingsOrderingTest {
    @Test
    fun failedFlushCannotRollBackAConcurrentSuccessfulWrite() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondPut = CountDownLatch(1)
        val preferences = MemoryPreferences { value ->
            if (value == "first") {
                entered.countDown()
                check(release.await(5, SECONDS))
                throw BackingStoreException("disk failure")
            }
        }.also { it.onPut = { if (it == "second") secondPut.countDown() } }
        val settings = PlatformSettings(preferences)
        settings.setString("key", "original")
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit { assertFailsWith<BackingStoreException> { settings.setString("key", "first") } }
            assertTrue(entered.await(5, SECONDS))
            val second = executor.submit {
                secondStarted.countDown()
                settings.setString("key", "second")
            }
            assertTrue(secondStarted.await(5, SECONDS))
            assertFalse(secondPut.await(100, java.util.concurrent.TimeUnit.MILLISECONDS))
            assertEquals("original", settings.getString("key", "missing"))
            release.countDown()
            first.get(5, SECONDS)
            second.get(5, SECONDS)
            assertEquals("second", preferences.durable)
            assertEquals("second", settings.getString("key", "missing"))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private class MemoryPreferences(private val beforeFlush: (String?) -> Unit) : AbstractPreferences(null, "") {
        private val current = mutableMapOf<String, String>()
        var durable: String? = null
        var onPut: (String) -> Unit = {}
        override fun putSpi(key: String, value: String) { current[key] = value; onPut(value) }
        override fun getSpi(key: String): String? = current[key]
        override fun removeSpi(key: String) { current.remove(key) }
        override fun removeNodeSpi() = Unit
        override fun keysSpi(): Array<String> = current.keys.toTypedArray()
        override fun childrenNamesSpi(): Array<String> = emptyArray()
        override fun childSpi(name: String): AbstractPreferences = error("No children expected")
        override fun syncSpi() = Unit
        // Block outside AbstractPreferences' internal lock so this fake actually permits a
        // competing put unless PlatformSettings serializes the entire write and rollback.
        override fun flush() {
            val value = get("key", null)
            beforeFlush(value)
            durable = value
        }
        override fun flushSpi() = Unit
    }
}
