package com.legitimateapps.dulcet.core

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecRandomDefault

@OptIn(ExperimentalForeignApi::class)
internal actual fun secureRandomBytes(count: Int): ByteArray {
    require(count > 0)
    val bytes = ByteArray(count)
    val result = bytes.usePinned { pinned ->
        SecRandomCopyBytes(kSecRandomDefault, count.toULong(), pinned.addressOf(0))
    }
    check(result == errSecSuccess) { "The operating system secure random generator failed" }
    return bytes
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    require(key.isNotEmpty() && data.isNotEmpty())
    val result = ByteArray(platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH)
    key.usePinned { k -> data.usePinned { d -> result.usePinned { r ->
        platform.CoreCrypto.CCHmac(platform.CoreCrypto.kCCHmacAlgSHA256, k.addressOf(0), key.size.toULong(), d.addressOf(0), data.size.toULong(), r.addressOf(0))
    } } }
    return result
}
