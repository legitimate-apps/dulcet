package com.legitimateapps.dulcet.core

import java.text.Normalizer

internal actual fun compatibilityDecomposed(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKD)

public fun foldLibraryName(value: String): String = nameSearchKey(value)

public fun sameLibraryName(a: String, b: String): Boolean = nameSearchKey(a).sameName(nameSearchKey(b))
