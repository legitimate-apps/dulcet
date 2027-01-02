package com.legitimateapps.dulcet.server.streaming

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What the apps show of a streaming service, so that one the server learns needs no new app: its [name], its own
 * [color] behind the symbol, and what a person needs to play from it. [tried] is false until somebody has heard a song of it here.
 */
class ServiceKind(val id: String, val name: String, val color: String, val needs: String? = null, val tried: Boolean = false) {
    /** For `getCoverArt`: a white symbol on nothing. */
    val symbol get() = (PREFIX + id).takeIf { isSymbol(it) }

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

        // Personal libraries and servers declare the same track and account capabilities as catalogues.
        private val LIBRARIES = setOf("webdav", "ibroadcast", "feiniu_music", "jellyfin", "emby", "plex", "audiobookshelf", "subsonic", "opensubsonic")

        internal fun fromManifest(manifest: JsonObject): ServiceKind? {
            val id = manifest.text("domain")?.takeIf { it.isNotBlank() } ?: return null
            if (id in ALL || id in LIBRARIES || id.startsWith("filesystem") || id.startsWith('_') || id == "test") return null
            if (manifest.text("type") != "music" || manifest.text("builtin") == "true" || manifest.text("multi_instance") != "true" ||
                manifest.text("self_service") == "false" || manifest.text("stage") in setOf("test", "demo", "deprecated", "unmaintained")) return null
            if (JsonPrimitive("track") !in (manifest["provides"] as? JsonArray).orEmpty()) return null
            // Some versions only publish features after the person signs in.
            val features = (manifest["supported_features"] ?: manifest["features"]) as? JsonArray
            if (features != null && features.none { (it as? JsonPrimitive)?.content.equals("search", true) }) return null
            return ServiceKind(id, manifest.text("name")?.takeIf { it.isNotBlank() } ?: return null, "#303036")
        }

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

    fun title(service: String, step: String?, said: String?, isSignIn: Boolean, name: String = ServiceKind.name(service)) = when {
        service == "qobuz" && step == "user" -> "Sign In to Qobuz"
        service == "deezer" && step == "profile" -> "Choose a Deezer Family Profile"
        service == "spotify" && (step == "playback_auth" || step == "playback_browser_open") -> "Approve Spotify Playback"
        service == "spotify" && step == "playback_browser" -> "Finish Spotify Approval"
        service == "spotify" && (step == "playback_backend" || step == "soloist_terms") -> "Spotify's Player"
        service == "spotify" && step == "soloist_api_key" -> "Your Spotify Key"
        service == "spotify" && step == "soloist_repair" -> "Spotify Pairing"
        isSignIn || service == "apple_music" && step != "app_token" || service == "tidal" && step == "device_login" || service == "spotify" && step == "authenticate" -> "Sign In to $name"
        else -> plain(said) ?: "Sign In to $name"
    }

    /** Nothing where the page or the form itself says what to do. */
    fun text(service: String, step: String?, said: String?, isSignIn: Boolean) = when {
        isSignIn || service == "apple_music" && step != "app_token" || service == "spotify" && step == "authenticate" -> null
        service == "deezer" && step == "profile" || service == "qobuz" && step == "user" -> null
        service == "spotify" && (step == "playback_auth" || step == "playback_browser_open") -> "In a browser, choose Agree. If the next page won't load, copy its full address."
        service == "spotify" && step == "playback_browser" -> "Paste the full address of the page that wouldn't load."
        service == "spotify" && (step == "playback_backend" || step == "soloist_terms") -> "Your server downloads this player from Spotify and keeps it up to date. Spotify's terms apply."
        service == "spotify" && step == "soloist_api_key" -> "Choose Generate API Key on Spotify's page and paste the key here."
        service == "spotify" && step == "soloist_repair" -> "If playback stopped working, pair again with the same Spotify account."
        service == "tidal" && step == "device_login" -> "Enter this code at link.tidal.com. Dulcet continues automatically once you approve."
        else -> plain(said)
    }

    fun label(service: String, key: String?, said: String?) = if (service == "qobuz" && key == "username") "Email or username" else when (key.takeIf { service == "spotify" }) {
        "playback_auth_method" -> "How do you want to approve playback?"
        "playback_callback_url" -> "Page address"
        "soloist_repair" -> "Pair again with Spotify"
        "soloist_api_key" -> "API key"
        "soloist_api_key_hint" -> "Leave this blank to keep your current key."
        else -> plain(said)
    }

    fun progress(service: String, step: String?, said: String?) = when (step.takeIf { service == "spotify" }) {
        "soloist_pairing", "playback_pairing" -> "In the Spotify app, play a song with the account you just used. Tap the device icon and choose the pairing device."
        else -> plain(said)
    }

    /** Nothing where it only says what a field for a name or a password is for. */
    fun help(said: String?) = plain(said)?.takeUnless(OBVIOUS::matches)

    class Problem(val reason: String, val message: String)

    val interrupted = Problem("sign-in-interrupted", "Sign-in was interrupted, so start again.")
    val missing = Problem("connection-missing", "No new connection appeared, so start sign-in again.")
    val approve = Problem("download-consent-required", "To play Spotify, allow the player download.")
    fun reconnect(name: String) = Problem("connection-unavailable", "Reconnect $name to restore playback.")
    val unavailable = Problem("upstream-unavailable", "Your server's player is unavailable, so try again in a minute.")
    private val update = Problem("player-update-required", "Ask your server administrator to update the player so Spotify can play.")

    fun failure(error: MusicAssistantFailure) = when {
        error.status == 401 || error.status == 403 -> Problem("upstream-access-denied", "Ask your server administrator to check the player’s access.")
        // LoginFailed, AuthenticationRequired, AuthenticationFailed and InvalidToken from the service.
        error.code in setOf(6, 20, 21, 23) -> Problem("sign-in-refused", "The service refused sign-in, so check your account and try again.")
        error.status == 429 -> Problem("rate-limited", "The service is busy, so try again in a minute.")
        error.code == 1 || error.status == 404 -> Problem("connection-unavailable", "The connection is unavailable, so reconnect the service.")
        error.status == 0 || error.status >= 500 || error.status == 408 -> unavailable
        else -> Problem("connection-failed", "The service couldn't connect, so start sign-in again.")
    }

    fun problem(service: String, said: String?, name: String): Problem? = when {
        said.isNullOrBlank() -> null
        said == "replaced" -> Problem(said, REPLACED)
        said == "aborted" -> Problem("cancelled", "Sign-in was cancelled.")
        said == "internal_error" -> interrupted
        service == "deezer" && (said == "gw_no_session" || "could not establish a playback session" in said) -> Problem("connection-unavailable", "Deezer couldn't start playback, so reconnect it.")
        said == "premium_required" || "Premium account is required" in said -> Problem("premium-required", "Sign in with a $name Premium account to play music.")
        said == "no_subscription" || "no subscription" in said -> Problem("subscription-required", "Sign in with a $name subscription to play music.")
        said == "account_already_configured" || said == "already_configured" || "already set up in" in said || "already used by another" in said -> Problem("already-connected", "This account is already connected.")
        said == "timed_out" || "timed out" in said -> Problem("sign-in-expired", "Sign-in timed out, so start again.")
        said == "provider_account_changed" || "different account than the one" in said -> Problem("account-changed", "Sign in with the account you connected before.")
        service == "spotify" -> spotifyProblem(said) ?: signInProblem(name, said)
        else -> signInProblem(name, said)
    }

    private fun spotifyProblem(said: String) = when {
        said == "soloist_consent_required" || "Soloist can only be used" in said || "soloist binary requires user consent" in said -> approve
        said == "librespot_account_refused" || "no longer lets this account play through librespot" in said -> Problem("connection-unavailable", "Spotify refused this player, so reconnect Spotify.")
        said == "soloist_api_key_invalid" || "not look like a complete API key" in said -> Problem("invalid-key", "Copy the entire key from Spotify's page and paste it again.")
        said == "soloist_pairing_failed" || "Pairing with Spotify didn't work" in said -> Problem("pairing-failed", "Spotify pairing failed, so check the key and try again.")
        said in setOf("soloist_pairing_required", "playback_auth_required", "refresh_token_invalid") ||
            "Soloist is not paired" in said || "Spotify session has expired" in said || "approve audio playback again" in said -> reconnect("Spotify")
        said == "soloist_download_failed" || "Soloist app could not be downloaded" in said -> Problem("download-failed", "The player download failed, so check your server's internet connection.")
        said == "soloist_account_mismatch" || said == "playback_account_mismatch" ||
            "different Spotify account" in said || "Spotify app signed in to a different account" in said -> Problem("account-changed", "Pair with the same Spotify account you used to sign in.")
        said == "soloist_pairing_not_completed" || said == "pairing_not_completed" || PAIRING in said && "in time" in said -> Problem("pairing-expired", "Pairing timed out, so choose the pairing device in Spotify again.")
        "no Spotify playback support" in said || said.contains("soloist", true) || said.contains("librespot", true) -> update
        else -> null
    }

    private fun signInProblem(name: String, said: String) = when {
        TOKEN.containsMatchIn(said) || said in setOf("login_failed", "arl_rejected", "auth_failed", "playback_auth_failed") ||
            said.startsWith("Authorization failed") || said.startsWith("Login failed") || said.startsWith("Could not link") ||
            said.startsWith("Could not sign in") || said.startsWith("401,") || said.startsWith("403,") || "authentication failed" in said -> Problem("sign-in-refused", "$name refused sign-in, so check your account and try again.")
        MACHINE.containsMatchIn(said) -> Problem("sign-in-failed", "$name couldn't sign you in, so try again.")
        else -> plain(said)?.let { Problem("sign-in-failed", it) }
    }

    private const val PAIRING = "Music Assistant Pairing"
    private val OBVIOUS = Regex("The (user ?name|email|password)\\b.* to authenticate to the remote server\\.?", RegexOption.IGNORE_CASE)
    private val PRODUCT = Regex("Music Assistant")
    private val TOKEN = Regex("\\b(ARL|token|credentials?)\\b", RegexOption.IGNORE_CASE)
    /** A program's own error rather than a sentence for a person: a bare code, an address, a status, a value. */
    private val MACHINE = Regex("^\\d{3}\\b|^\\w+$|://|='|[{}\\[\\]]|Error\\b|Exception\\b|Errno")
    private val LOG = Regex("\\s*[^.]*\\bMusic Assistant log\\b[^.]*\\.")
    private fun plain(said: String?) = said?.replace(LOG, "")?.replace(PRODUCT, "Dulcet")?.trim()?.ifEmpty { null }
}
