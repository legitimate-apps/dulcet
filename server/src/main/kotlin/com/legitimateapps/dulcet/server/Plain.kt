package com.legitimateapps.dulcet.server

private val ADDRESS = Regex("""\S*(://|\?|/v1/media/)\S*""")

/** For the log: the kind of fault, its words without any address or query, and the line of this server it came from. */
internal fun Throwable.plain(): String {
    val words = message.orEmpty().lineSequence().first().replace(ADDRESS, "(address)").take(300)
    val line = stackTrace.firstOrNull { it.className.startsWith("com.legitimateapps.dulcet") }
    return javaClass.simpleName + (if (words.isBlank()) "" else ": $words") + (line?.let { " (${it.fileName}:${it.lineNumber})" } ?: "")
}
