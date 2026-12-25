package com.legitimateapps.dulcet

/** DEV may carry an address, and carries none: whoever installs it signs in at a server of their own. */
internal object ActiveChannelDefaults : ChannelDefaults {
    override val preconfiguredServerUrl: String? = null
}
