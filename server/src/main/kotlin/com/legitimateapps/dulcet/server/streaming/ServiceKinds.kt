package com.legitimateapps.dulcet.server.streaming

/**
 * What the apps show of a streaming service, so that one the server learns needs no new app: its [name], its own
 * [color] behind the symbol, and what a person needs to play from it. [tried] is false until somebody has heard a song of it here.
 */
class ServiceKind(val id: String, val name: String, val color: String, val needs: String? = null, val tried: Boolean = false) {
    /** For `getCoverArt`: a white symbol on nothing. */
    val symbol get() = PREFIX + id

    companion object {
        private const val PREFIX = "service-"
        private const val PAID = "Subscription"
        private const val PREMIUM = "Premium"

        val ALL = listOf(
            ServiceKind("apple_music", "Apple Music", "#FA2E4A", PAID, tried = true),
            ServiceKind("spotify", "Spotify", "#1FD661", PREMIUM),
            ServiceKind("tidal", "TIDAL", "#000000", PAID),
            ServiceKind("deezer", "Deezer", "#A238FF", PREMIUM),
            ServiceKind("qobuz", "Qobuz", "#000000", PAID),
            ServiceKind("soundcloud", "SoundCloud", "#FF5500", tried = true),
            ServiceKind("ytmusic", "YouTube Music", "#FF0000", PREMIUM),
            ServiceKind("bandcamp", "Bandcamp", "#1DA0C3"),
            ServiceKind("qqmusic", "QQ Music", "#31C27C"),
            ServiceKind("neteasecloudmusic", "NetEase Cloud Music", "#E60026"),
            ServiceKind("yandex_music", "Yandex Music", "#FF5C28", PAID),
            ServiceKind("zvuk_music", "Zvuk", "#141414", PAID),
        ).associateBy { it.id }

        /** They ask for something only somebody who runs programs of their own has: connected at Music Assistant, not from an app. */
        val TECHNICAL = setOf("neteasecloudmusic", "zvuk_music")

        /** Connected without a hitch, and no song ever came: Bandcamp's search gives no lengths to know a song by, and on 2026-12-25 it answered a server with a page for browsers. */
        val SILENT = setOf("bandcamp")

        fun name(id: String) = ALL[id]?.name ?: id.replace('_', ' ').replaceFirstChar(Char::uppercase)
        fun isSymbol(id: String) = id.startsWith(PREFIX) && id.removePrefix(PREFIX) in ALL
        fun symbol(id: String): ByteArray? = if (isSymbol(id)) ServiceKind::class.java.getResourceAsStream("/streaming/${id.removePrefix(PREFIX)}.png")?.use { it.readBytes() } else null
    }
}

/**
 * The steps of connecting a service, said for somebody who knows the service and Dulcet and nothing of what is
 * between them. What isn't named here keeps the service's own words.
 */
internal object ServiceWords {
    const val REPLACED = "You continued signing in on another device."
    const val SPOTIFY_NETWORK = "You'll need your Spotify app on the same network as your server."

    fun title(service: String, step: String?, said: String?, isSignIn: Boolean) = when {
        service == "qobuz" && step == "user" -> "Sign In to Qobuz"
        service == "deezer" && step == "profile" -> "Choose a Deezer Family Profile"
        step == "playback_auth" || step == "playback_browser_open" -> "Approve Spotify Playback"
        step == "playback_browser" -> "Finish Spotify Approval"
        step == "playback_backend" || step == "soloist_terms" -> "Spotify's Player"
        step == "soloist_api_key" -> "Your Spotify Key"
        step == "soloist_repair" -> "Spotify Pairing"
        isSignIn || service == "apple_music" && step != "app_token" || step == "device_login" || step == "authenticate" || said == null -> "Sign In to ${ServiceKind.name(service)}"
        else -> plain(said)
    }

    /** Nothing where the page or the form itself says what to do. */
    fun text(service: String, step: String?, said: String?, isSignIn: Boolean) = when {
        isSignIn || service == "apple_music" && step != "app_token" || step == "authenticate" -> null
        service == "deezer" && step == "profile" || service == "qobuz" && step == "user" -> null
        step == "playback_auth" || step == "playback_browser_open" -> "In a browser, choose Agree. If the next page won't load, copy its full address."
        step == "playback_browser" -> "Paste the full address of the page that wouldn't load."
        step == "playback_backend" || step == "soloist_terms" -> "Your server downloads this player from Spotify and keeps it up to date. Spotify's terms apply."
        step == "soloist_api_key" -> "Choose Generate API Key on Spotify's page and paste the key here."
        step == "soloist_repair" -> "If playback stopped working, pair again with the same Spotify account."
        service == "tidal" && step == "device_login" -> "Enter this code at link.tidal.com. Dulcet continues automatically once you approve."
        step == "device_login" -> "Check that ${ServiceKind.name(service)} shows this code"
        else -> plain(said)
    }

    fun label(key: String?, said: String?) = when (key) {
        "playback_auth_method" -> "How do you want to approve playback?"
        "playback_callback_url" -> "Page address"
        "soloist_repair" -> "Pair again with Spotify"
        "soloist_api_key" -> "API key"
        "soloist_api_key_hint" -> "Leave this blank to keep your current key."
        else -> said
    }

    /** The name in Spotify's list is Music Assistant's own and can't be changed. */
    fun progress(step: String?, said: String?) = when (step) {
        "soloist_pairing", "playback_pairing" -> "In the Spotify app, play a song with the account you just used. Tap the device icon and choose “$PAIRING”."
        else -> plain(said)
    }

    fun help(said: String?) = plain(said)?.takeUnless { "remote server" in it }

    fun error(service: String, said: String?) = when {
        said.isNullOrBlank() -> null
        said == "connection-missing" -> "No new connection appeared, so start sign-in again."
        said == "connection-unavailable" -> "${ServiceKind.name(service)} isn't ready to play, so reconnect it."
        said == "upstream-unavailable" -> "Music Assistant didn't respond, so try again in a minute."
        said == "replaced" -> REPLACED
        said == "aborted" -> "The sign-in was cancelled."
        said == "internal_error" -> "Something went wrong during sign-in. Try again."
        said == "gw_no_session" || "could not establish a playback session" in said -> "Deezer signed you in but couldn't start playback. Try again."
        said == "premium_required" || "Premium account is required" in said -> "This ${ServiceKind.name(service)} account needs Premium to play music in Dulcet."
        said == "no_subscription" || "no subscription" in said -> "This ${ServiceKind.name(service)} account needs a subscription to play music in Dulcet."
        said == "account_already_configured" || "already set up in" in said || "already used by another" in said -> "This account is already connected."
        said == "provider_account_changed" || "different account than the one" in said -> "Sign in with the account you connected before."
        said == "timed_out" || "timed out" in said -> "The sign-in timed out. Try again."
        said == "soloist_consent_required" || "Soloist can only be used" in said || "soloist binary requires user consent" in said -> "Spotify can't play without that download."
        said == "librespot_account_refused" || "no longer lets this account play through librespot" in said -> "Spotify no longer lets this account use this player."
        said == "soloist_api_key_invalid" -> "Copy the entire key from Spotify's page and paste it again."
        said == "soloist_pairing_failed" -> "Spotify pairing failed. Check that you copied the entire key and try again."
        said == "soloist_pairing_required" || "Soloist is not paired" in said -> "Sign in to Spotify again to restore pairing."
        said == "soloist_download_failed" || "Soloist app could not be downloaded" in said -> "Spotify's player didn't download. Check your server's internet connection and try again."
        said == "soloist_invalid_archive" || "Soloist app downloaded from Spotify" in said -> "The server couldn't use the downloaded player. Try again later."
        said == "soloist_build_expired" || "Soloist app version has expired" in said -> "Spotify's player has expired. Try again later."
        said == "soloist_account_mismatch" || said == "playback_account_mismatch" ||
            "different Spotify account" in said || "Spotify app signed in to a different account" in said -> "Pair with the same Spotify account you used to sign in."
        said == "soloist_pairing_not_completed" || said == "pairing_not_completed" || PAIRING in said && "in time" in said -> "Spotify pairing timed out. Choose “$PAIRING” in the Spotify app."
        TOKEN.containsMatchIn(said) || said in setOf("login_failed", "arl_rejected", "auth_failed") ||
            said.startsWith("Authorization failed") || said.startsWith("Login failed") || said.startsWith("Could not link") ||
            said.startsWith("Could not sign in") || "authentication failed" in said -> "${ServiceKind.name(service)} didn't accept the sign-in. Try again."
        service == "spotify" && ("no Spotify playback support" in said || said.contains("soloist", ignoreCase = true) || said.contains("librespot", ignoreCase = true)) -> "This server can't play Spotify."
        else -> plain(said)
    }

    private const val PAIRING = "Music Assistant Pairing"
    private val PRODUCT = Regex("Music Assistant(?! Pairing)")
    private val TOKEN = Regex("\\b(ARL|token|credentials?)\\b", RegexOption.IGNORE_CASE)
    private val LOG = Regex("\\s*[^.]*\\bMusic Assistant log\\b[^.]*\\.")
    private fun plain(said: String?) = said?.replace(LOG, "")?.replace(PRODUCT, "Dulcet")?.trim()?.ifEmpty { null }
}
