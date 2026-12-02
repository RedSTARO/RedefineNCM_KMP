package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.data.db.AppDatabase
import com.leejlredstar.redefinencm.kmp.data.db.openJvmDatabase
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs

/** No UI, audio device, network, Preferences or user data: only the packaged native libraries. */
fun runDesktopPackageProbe() {
    val tmp = Files.createTempDirectory("redefine-package-probe-").toFile()
    try {
        // Native load + a real C ABI call, not just reflection over packaged class names.
        val pidFunction = if (Platform.isWindows()) "_getpid" else "getpid"
        check(NativeLibrary.getInstance(Platform.C_LIBRARY_NAME).use { library ->
            library.getFunction(pidFunction).invokeInt(emptyArray()).toLong()
        } == ProcessHandle.current().pid())
        val database = tmp.resolve("probe.db")
        openJvmDatabase(database).use { AppDatabase(it).localLibraryQueries.upsert("probe") }
        openJvmDatabase(database).use { check(AppDatabase(it).localLibraryQueries.select().executeAsOne() == "probe") }
        val rate = 22_050
        val samples = rate * 2
        val pcmBytes = samples * Short.SIZE_BYTES
        val wav = ByteBuffer.allocate(44 + pcmBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + pcmBytes); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(pcmBytes)
            repeat(samples) { putShort(8192) }
        }
        val file = tmp.resolve("tone.wav").apply { writeBytes(wav.array()) }
        val pcm = FloatArray(512)
        FfmpegAudioSource.open(file.toURI().toString(), startMs = 500L).use { source ->
            check(source.format.sampleRate == rate.toFloat() && source.format.channels == 1)
            check(source.read(pcm, 0, pcm.size) == pcm.size)
            check(pcm.all { abs(it - 0.25f) < 0.001f })
        }
    } finally {
        tmp.deleteRecursively()
    }
    println("RedefineNCM packaged native probe: SQLite reopen and FFmpeg PCM OK")
}
