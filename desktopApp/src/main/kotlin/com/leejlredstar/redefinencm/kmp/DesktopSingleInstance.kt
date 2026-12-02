package com.leejlredstar.redefinencm.kmp

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlin.concurrent.thread

/**
 * One running app per user.
 *
 * Closing the main window keeps the app in the tray by default, so starting it again from the
 * Start menu or the dock is how people get the window back. A second process would instead open
 * the same database and settings, add a second tray icon and media session, and play over the
 * first.
 *
 * The first process holds an exclusive lock on a file beside the database and listens on a
 * loopback port it writes next to that file. A later process that cannot take the lock asks that
 * port to show the window, and exits. The operating system drops the lock when its holder dies,
 * so a crash never leaves the app unable to start.
 *
 * A loopback port can be reached by every account on the machine, so the request carries a token
 * that only the owner of the port file can read, and what the listener reads from a connection is
 * bounded in size and in time.
 */
internal class DesktopSingleInstance private constructor(
    private val lockFile: RandomAccessFile?,
    private val lock: FileLock?,
    private val server: ServerSocket?,
    private val portFile: File,
) : AutoCloseable {
    private val closed = AtomicBoolean()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server?.close() }
        if (lock != null) runCatching { portFile.delete() }
        runCatching { lock?.release() }
        runCatching { lockFile?.close() }
    }

    /** What a launch found: this process is the app, or another one already is. */
    sealed interface Launch {
        class First(val instance: DesktopSingleInstance) : Launch

        /** [shown] is whether the running app's window took the request to show itself. */
        class AlreadyRunning(val shown: Boolean) : Launch
    }

    companion object {
        private const val LOCK_FILE = "instance.lock"
        private const val PORT_FILE = "instance.port"
        private const val SHOW_REQUEST = "show"
        private const val SHOW_ACKNOWLEDGED = "ok"

        /** The app runs but has no window to show yet: it is starting, perhaps behind a dialog. */
        private const val SHOW_REFUSED = "busy"
        private const val ANSWER_TIMEOUT_MS = 1_500

        /** Longer than any request this protocol has; a connection that sends more is dropped. */
        private const val MAX_REQUEST_BYTES = 96

        /**
         * Takes the instance lock in [directory], or asks the process holding it to show its
         * window. [onActivate] runs on a background thread each time a later launch asks, and says
         * whether a window took the request: only then is the later launch told it worked.
         *
         * A directory that cannot hold a lock at all (a read-only or network home) starts the app
         * unguarded: refusing to start would be worse than the duplicate this exists to prevent.
         */
        fun launch(directory: File, onActivate: () -> Boolean): Launch {
            val portFile = File(directory, PORT_FILE)
            val lockFile: RandomAccessFile
            val lock: FileLock?
            try {
                directory.mkdirs()
                lockFile = RandomAccessFile(File(directory, LOCK_FILE), "rw")
                lock = try {
                    lockFile.channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    // Held by this very JVM, which only a test does.
                    null
                }
            } catch (failure: IOException) {
                System.err.println("Single-instance lock unavailable, starting without it: ${failure.message}")
                return Launch.First(DesktopSingleInstance(null, null, null, portFile))
            }
            if (lock == null) {
                runCatching { lockFile.close() }
                return Launch.AlreadyRunning(shown = askRunningInstanceToShow(portFile))
            }
            val server = runCatching { listen(portFile, onActivate) }
                .onFailure { System.err.println("Single-instance port unavailable: ${it.message}") }
                .getOrNull()
            return Launch.First(DesktopSingleInstance(lockFile, lock, server, portFile))
        }

        private fun listen(portFile: File, onActivate: () -> Boolean): ServerSocket {
            val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
            val token = UUID.randomUUID().toString()
            try {
                writeOwnerOnly(portFile, "${server.localPort} $token")
            } catch (failure: Exception) {
                runCatching { server.close() }
                throw failure
            }
            thread(name = "single-instance", isDaemon = true) {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    runCatching {
                        socket.use { client ->
                            if (readRequest(client) == "$SHOW_REQUEST $token") {
                                // Acknowledged before the window had it, a launch during startup
                                // was told it worked and exited with nothing on screen.
                                val answer = if (onActivate()) SHOW_ACKNOWLEDGED else SHOW_REFUSED
                                client.getOutputStream().apply {
                                    write("$answer\n".toByteArray())
                                    flush()
                                }
                            }
                        }
                    }
                }
            }
            return server
        }

        /** Never write the token until POSIX permissions or the Windows DACL are restricted. */
        private fun writeOwnerOnly(file: File, content: String) {
            val parent = file.toPath().parent
            val views = parent.fileSystem.supportedFileAttributeViews()
            val temporary = if ("posix" in views) {
                val ownerOnly = PosixFilePermissions.fromString("rw-------")
                Files.createTempFile(parent, ".instance-", ".port", PosixFilePermissions.asFileAttribute(ownerOnly))
            } else {
                Files.createTempFile(parent, ".instance-", ".port")
            }
            try {
                if ("posix" !in views) {
                    val view = Files.getFileAttributeView(temporary, AclFileAttributeView::class.java, NOFOLLOW_LINKS)
                        ?: error("Cannot restrict the single-instance token on this filesystem")
                    val entry = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(view.owner)
                        .setPermissions(AclEntryPermission.entries.toSet())
                        .build()
                    view.acl = listOf(entry)
                    check(view.acl.all { it.principal() == view.owner || it.type() != AclEntryType.ALLOW }) {
                        "The single-instance token would inherit broader access"
                    }
                }
                Files.writeString(temporary, content)
                Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }

        /**
         * One line of at most [MAX_REQUEST_BYTES], read within [ANSWER_TIMEOUT_MS] in total. A
         * connection that never ends its line, or sends it a byte at a time, gets null and is
         * closed: the listener serves one connection at a time and must stay free for the next.
         */
        private fun readRequest(client: Socket, deadline: Long = deadlineAfter(ANSWER_TIMEOUT_MS)): String? {
            val input = client.getInputStream()
            val line = ByteArrayOutputStream()
            while (line.size() <= MAX_REQUEST_BYTES) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) return null
                client.soTimeout = remainingMs.toInt().coerceAtLeast(1)
                val next = input.read()
                if (next < 0 || next == '\n'.code) return line.toString(Charsets.UTF_8).trimEnd('\r')
                line.write(next)
            }
            return null
        }

        /**
         * The holder may still be binding its port, so an unanswered request is retried for two
         * seconds. An answer, either way, is final.
         */
        private fun askRunningInstanceToShow(portFile: File): Boolean {
            val deadline = deadlineAfter(2_000)
            while (remainingMillis(deadline) > 0) {
                val parts = runCatching {
                    val path = portFile.toPath()
                    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return@runCatching null
                    Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                        input.readNBytes(MAX_REQUEST_BYTES + 1).takeIf { it.size <= MAX_REQUEST_BYTES }
                            ?.toString(Charsets.UTF_8)?.split(' ', limit = 3)
                    }
                }.getOrNull()
                val port = parts?.getOrNull(0)?.toIntOrNull()?.takeIf { it in 1..65535 }
                val token = parts?.getOrNull(1)?.takeIf { it.length == 36 && parts.size == 2 }
                when (if (port != null && token != null) requestShow(port, token, deadline) else null) {
                    SHOW_ACKNOWLEDGED -> return true
                    SHOW_REFUSED -> return false
                    else -> remainingMillis(deadline).coerceAtMost(100).takeIf { it > 0 }?.let { Thread.sleep(it.toLong()) }
                }
            }
            return false
        }

        private fun deadlineAfter(millis: Int): Long = System.nanoTime() + millis * 1_000_000L

        private fun remainingMillis(deadline: Long): Int =
            ((deadline - System.nanoTime()) / 1_000_000L).toInt().coerceAtLeast(0)

        /** The running app's answer, or null when nothing answered. */
        private fun requestShow(port: Int, token: String, deadline: Long): String? = runCatching {
            Socket().use { socket ->
                val connectBudget = remainingMillis(deadline).coerceAtMost(500)
                if (connectBudget == 0) return@runCatching null
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), connectBudget)
                socket.getOutputStream().apply {
                    write("$SHOW_REQUEST $token\n".toByteArray())
                    flush()
                }
                // A stale port file can point at some other program; its answer is bounded too.
                val readDeadline = minOf(deadline, deadlineAfter(ANSWER_TIMEOUT_MS))
                readRequest(socket, readDeadline)?.takeIf { it == SHOW_ACKNOWLEDGED || it == SHOW_REFUSED }
            }
        }.getOrNull()
    }
}
