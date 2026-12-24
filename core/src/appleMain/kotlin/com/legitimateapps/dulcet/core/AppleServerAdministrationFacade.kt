package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Credential-bearing input copied from Swift and never rendered or logged. */
public class AppleServerAdminAccount(
    public val normalizedBaseUrl: String,
    public val username: String,
    public val password: String,
    public val allowLocalHttp: Boolean,
    /** What the session is called in the account's list of tokens: "Dulcet on iPhone". */
    public val deviceName: String,
    /** What [AppleServerAdminClient] last handed over to keep, or null. */
    public val savedSession: String?,
) {
    override fun toString(): String = "AppleServerAdminAccount(<redacted>)"
}

public class AppleServerPersonDto internal constructor(
    public val id: String,
    public val name: String,
    public val isAdmin: Boolean,
    /** Null from a server that doesn't have the permission yet. */
    public val publishesPlaylists: Boolean?,
)

public class AppleServerLidarrDto internal constructor(
    public val url: String?,
    public val hasKey: Boolean,
    public val rootFolder: String?,
    public val qualityProfile: Int?,
    public val metadataProfile: Int?,
    public val setAtStart: Boolean,
)

/** A requested album somebody has to say which one it is. */
public class AppleServerUnmatchedAlbumDto internal constructor(public val wishId: String, public val title: String, public val artist: String?)

/** [deliversTo] is null where the server takes no wishes; otherwise `off`, `worker`, `lidarr`, or one a later server adds. */
public class AppleServerAdminStateDto internal constructor(
    public val deliversTo: String?,
    public val approval: Boolean,
    public val deliverySetAtStart: Boolean,
    public val lidarr: AppleServerLidarrDto?,
    public val people: List<AppleServerPersonDto>,
    public val unmatched: List<AppleServerUnmatchedAlbumDto>,
)

public class AppleServerProfileDto internal constructor(public val id: Int, public val name: String)

/** [problem] is null when the connection works. */
public class AppleServerLidarrTestDto internal constructor(
    public val problem: String?,
    public val rootFolders: List<String>,
    public val qualityProfiles: List<AppleServerProfileDto>,
    public val metadataProfiles: List<AppleServerProfileDto>,
)

/** What is null keeps its stored value on the server. */
public class AppleServerLidarrChange(
    public val url: String?,
    public val apiKey: String?,
    public val rootFolder: String?,
    public val qualityProfile: Int?,
    public val metadataProfile: Int?,
) {
    override fun toString(): String = "AppleServerLidarrChange(<redacted>)"
    internal fun toCore() = ServerLidarrChange(url, apiKey, rootFolder, qualityProfile, metadataProfile)
}

/** [value] is null exactly when [errorKind] is set: `passwordNeeded`, `unencrypted`, `notAllowed`, `setAtStart`, `busy`, `unreachable` or `refused`. */
public class AppleServerAdminOutcome<T : Any> internal constructor(public val value: T?, public val errorKind: String?)

/**
 * The server's own settings for one account. Every completion arrives on the main thread, exactly once, also
 * for what [close] cut short. [keepSession] gets what to store for the next launch, or null to remove it.
 */
public class AppleServerAdminClient internal constructor(private val administration: ServerAdministration) {
    public constructor(account: AppleServerAdminAccount, keepSession: (String?) -> Unit) : this(ServerAdministration(
        HttpServerAdminExchange(AuthenticatedEndpointCredentials(
            account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)),
        account.username, account.password, account.deviceName, account.savedSession, keepSession,
    ))

    private val scope: CoroutineScope = MainScope()

    public fun available(completion: (Boolean) -> Unit) {
        scope.launch { completion(try { administration.available() } catch (_: Throwable) { false }) }
    }

    public fun signIn(password: String, completion: (String?) -> Unit): Unit =
        run({ outcome: AppleServerAdminOutcome<AppleServerDone> -> completion(outcome.errorKind) }) { administration.signIn(password); AppleServerDone }

    public fun load(completion: (AppleServerAdminOutcome<AppleServerAdminStateDto>) -> Unit): Unit =
        run(completion) { administration.load().toApple() }

    /** Answers with everything as it is afterwards. */
    public fun setDelivery(to: String, approval: Boolean, completion: (AppleServerAdminOutcome<AppleServerAdminStateDto>) -> Unit): Unit =
        run(completion) { administration.setDelivery(to, approval); administration.load().toApple() }

    public fun testLidarr(change: AppleServerLidarrChange, completion: (AppleServerAdminOutcome<AppleServerLidarrTestDto>) -> Unit): Unit =
        run(completion) {
            val test = administration.testLidarr(change.toCore())
            fun List<ServerLidarrProfile>.toApple() = map { AppleServerProfileDto(it.id, it.name) }
            AppleServerLidarrTestDto(test.problem, test.rootFolders, test.qualityProfiles.toApple(), test.metadataProfiles.toApple())
        }

    /** Stores the connection and hands requests to it, in that order. */
    public fun connectLidarr(change: AppleServerLidarrChange, approval: Boolean, completion: (AppleServerAdminOutcome<AppleServerAdminStateDto>) -> Unit): Unit =
        run(completion) {
            administration.connectLidarr(change.toCore())
            administration.setDelivery("lidarr", approval)
            administration.load().toApple()
        }

    public fun setPublishesPlaylists(userId: String, on: Boolean, completion: (AppleServerAdminOutcome<AppleServerPersonDto>) -> Unit): Unit =
        run(completion) { administration.setPublishesPlaylists(userId, on).toApple() }

    public fun setAlbum(wishId: String, releaseGroupId: String, completion: (AppleServerAdminOutcome<AppleServerAdminStateDto>) -> Unit): Unit =
        run(completion) { administration.setAlbum(wishId, releaseGroupId); administration.load().toApple() }

    public fun close(): Unit = administration.close()

    /** Instead of [close], for an account being removed: ends the session on the server too, if that answers soon. */
    public fun end() {
        scope.launch {
            try { withTimeoutOrNull(END_MILLIS) { administration.end() } } catch (_: Throwable) {} finally { administration.close() }
        }
    }

    private fun <T : Any> run(completion: (AppleServerAdminOutcome<T>) -> Unit, work: suspend () -> T) {
        scope.launch {
            completion(try { AppleServerAdminOutcome(work(), null) }
                catch (_: CancellationException) { AppleServerAdminOutcome<T>(null, "unreachable") }
                catch (failure: ServerAdminFailure) { AppleServerAdminOutcome<T>(null, failure.kind.apple()) }
                catch (_: Throwable) { AppleServerAdminOutcome<T>(null, "refused") })
        }
    }

    private fun ServerAdminFailureKind.apple() = when (this) {
        ServerAdminFailureKind.PasswordNeeded -> "passwordNeeded"
        ServerAdminFailureKind.Unencrypted -> "unencrypted"
        ServerAdminFailureKind.NotAllowed -> "notAllowed"
        ServerAdminFailureKind.SetAtStart -> "setAtStart"
        ServerAdminFailureKind.Busy -> "busy"
        ServerAdminFailureKind.Unreachable -> "unreachable"
        ServerAdminFailureKind.Refused -> "refused"
    }

    private fun ServerPerson.toApple() = AppleServerPersonDto(id, name, isAdmin, publishesPlaylists)

    private fun ServerAdminState.toApple() = AppleServerAdminStateDto(
        delivery?.to, delivery?.approval == true, delivery?.setAtStart == true,
        lidarr?.let { AppleServerLidarrDto(it.url, it.hasKey, it.rootFolder, it.qualityProfile, it.metadataProfile, it.setAtStart) },
        people.map { it.toApple() },
        unmatched.map { AppleServerUnmatchedAlbumDto(it.wishId, it.title, it.artist) },
    )
}

private const val END_MILLIS = 5_000L

private object AppleServerDone
