package com.leejlredstar.redefinencm.kmp.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch

/** Serializes a settings edit and its storage barrier with other Settings screen edits/imports. */
internal class SettingsCommits(private val scope: CoroutineScope) {
    private val lock = Mutex()

    suspend fun <T> ordered(block: suspend () -> T): T = lock.withLock { block() }

    // A click enqueues the edit in order, even when the destination immediately leaves composition.
    fun submit(block: suspend () -> Unit): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        ordered(block)
    }
}

internal val settingsCommits = SettingsCommits(CoroutineScope(SupervisorJob() + Dispatchers.Main))
