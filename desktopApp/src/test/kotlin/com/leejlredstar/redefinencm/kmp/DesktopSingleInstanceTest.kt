package com.leejlredstar.redefinencm.kmp

import java.nio.file.Files
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.net.InetAddress
import java.net.ServerSocket
import java.io.RandomAccessFile
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.time.measureTime
import kotlin.time.Duration.Companion.seconds
import kotlin.test.assertEquals
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DesktopSingleInstanceTest {

    @Test
    fun aSecondLaunchAsksTheFirstForItsWindowAndStepsAside() {
        val directory = Files.createTempDirectory("redefinencm-instance").toFile()
        val activated = CountDownLatch(1)
        val first = assertIs<DesktopSingleInstance.Launch.First>(
            DesktopSingleInstance.launch(directory) {
                activated.countDown()
                true
            },
        )

        try {
            val second = assertIs<DesktopSingleInstance.Launch.AlreadyRunning>(
                DesktopSingleInstance.launch(directory) { error("the second launch is not the app") },
            )

            assertTrue(second.shown)
            assertTrue(activated.await(5, TimeUnit.SECONDS), "the running app was not asked to show its window")
        } finally {
            first.instance.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun aRunningAppWithNoWindowYetSaysSoInsteadOfAcknowledging() {
        val directory = Files.createTempDirectory("redefinencm-instance").toFile()
        // Still starting: nothing has a window to show.
        val first = assertIs<DesktopSingleInstance.Launch.First>(DesktopSingleInstance.launch(directory) { false })

        try {
            val second = assertIs<DesktopSingleInstance.Launch.AlreadyRunning>(
                DesktopSingleInstance.launch(directory) { error("the second launch is not the app") },
            )

            assertFalse(second.shown)
        } finally {
            first.instance.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun publishedTokenHasOnlyOwnerReadAndWriteAccess() {
        val directory = Files.createTempDirectory("redefinencm-instance")
        try {
            assertIs<DesktopSingleInstance.Launch.First>(DesktopSingleInstance.launch(directory.toFile()) { true })
                .instance.use {
                    val port = directory.resolve("instance.port")
                    assertTrue(Files.size(port) in 37L..96L)
                    if ("posix" in port.fileSystem.supportedFileAttributeViews()) {
                        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(port))
                    } else {
                        val acl = Files.getFileAttributeView(port, AclFileAttributeView::class.java)
                        assertTrue(acl.acl.any {
                            it.type() == AclEntryType.ALLOW && it.principal() == acl.owner &&
                                AclEntryPermission.READ_DATA in it.permissions()
                        })
                        assertFalse(acl.acl.any { it.type() == AclEntryType.ALLOW && it.principal() != acl.owner })
                    }
                }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun stalledLocalProcessDoesNotExtendTheTwoSecondLaunchBudget() {
        val directory = Files.createTempDirectory("redefinencm-instance").toFile()
        val clients = mutableListOf<java.net.Socket>()
        try {
            RandomAccessFile(directory.resolve("instance.lock"), "rw").use { lockFile ->
                lockFile.channel.lock().use {
                    ServerSocket(0, 16, InetAddress.getLoopbackAddress()).use { server ->
                        val worker = thread(isDaemon = true) {
                            while (!server.isClosed) {
                                val client = runCatching { server.accept() }.getOrNull() ?: break
                                clients += client
                            }
                        }
                        try {
                            directory.resolve("instance.port").writeText("${server.localPort} ${UUID.randomUUID()}")
                            val elapsed = measureTime {
                                val launch = assertIs<DesktopSingleInstance.Launch.AlreadyRunning>(
                                    DesktopSingleInstance.launch(directory) { error("file lock is already held") },
                                )
                                assertFalse(launch.shown)
                            }
                            assertTrue(elapsed < 4.seconds, "second launch spent $elapsed waiting for a stalled peer")
                        } finally {
                            server.close()
                            worker.join(1_000)
                            clients.forEach { it.close() }
                        }
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun onceTheFirstIsGoneTheNextLaunchIsTheApp() {
        val directory = Files.createTempDirectory("redefinencm-instance").toFile()
        assertIs<DesktopSingleInstance.Launch.First>(DesktopSingleInstance.launch(directory) { true }).instance.close()

        val next = assertIs<DesktopSingleInstance.Launch.First>(DesktopSingleInstance.launch(directory) { true })

        next.instance.close()
        directory.deleteRecursively()
    }
}
