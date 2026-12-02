package com.leejlredstar.redefinencm.kmp.data.local

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val localLibraryWriteLock = Mutex()

internal actual suspend fun <T> withLocalLibraryWriteLock(block: suspend () -> T): T =
    localLibraryWriteLock.withLock { block() }
