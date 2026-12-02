package com.leejlredstar.redefinencm.kmp.data.auth

/** One request's exact gateway, account material, and user-intent generation. */
class QQGatewaySession internal constructor(
    val root: String,
    internal val credential: String,
    internal val generation: Long = 0,
) {
    internal fun sameContext(other: QQGatewaySession): Boolean = root == other.root && generation == other.generation
    internal fun matches(other: QQGatewaySession): Boolean = sameContext(other) && credential == other.credential
}

internal fun normalizeGatewayRoot(raw: String): String? = runCatching { normalizeServerAddress(raw) }.getOrNull()
