package com.leejlredstar.redefinencm.kmp.data

import com.leejlredstar.redefinencm.kmp.data.api.HttpClientFactory
import okio.ByteString.Companion.encodeUtf8

/** A marker for cache isolation, never a source of remote authorization. */
internal fun ncmCredentialKey(cookie: String): String = HttpClientFactory.cleanCookie(cookie)
    .takeIf(String::isNotBlank)?.encodeUtf8()?.sha256()?.hex().orEmpty()

/** One captured account, including the exact credential to use on the wire. */
internal class NcmAccountBinding(val uid: Long, val cookie: String, val credentialVersion: Long = 0) {
    val credentialKey = ncmCredentialKey(cookie)
    init { require(uid > 0 && credentialKey.isNotEmpty()) }
}

internal class NcmAccountRequest(
    val binding: NcmAccountBinding,
    val networkAllowed: suspend () -> Boolean = { true },
    val isCurrent: () -> Boolean,
) {
    val uid get() = binding.uid
    val cookie get() = binding.cookie
    val credentialKey get() = binding.credentialKey
}

/** Scope of one catalog fetch. The empty cookie explicitly selects the anonymous transport. */
internal class NcmCatalogRequest(
    val uid: Long = 0,
    val cookie: String = "",
    val isCurrent: () -> Boolean = { true },
) {
    val credentialKey = ncmCredentialKey(cookie)
}
