package com.legitimateapps.dulcet.core

import java.security.SecureRandom

private val secureRandom = SecureRandom()

internal actual fun secureRandomBytes(count: Int): ByteArray =
    ByteArray(count).also(secureRandom::nextBytes)

internal actual fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
    javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
