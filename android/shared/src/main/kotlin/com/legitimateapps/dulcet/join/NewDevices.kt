package com.legitimateapps.dulcet.join

import android.content.Context
import android.os.SystemClock
import com.legitimateapps.dulcet.core.AndroidDeviceProblem
import com.legitimateapps.dulcet.core.AndroidDeviceProblemException
import com.legitimateapps.dulcet.core.AndroidOwnDevice
import java.security.MessageDigest
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Each of a person's devices says once that another one was let in as them. Not a television: whoever sits in front of it may be a guest. */
class NewDevices(context: Context) {
    /** [account]: whose device it is, and only there it can be removed. */
    class Question(val device: AndroidOwnDevice, val username: String, internal val account: String)

    private val app = context.applicationContext
    private val me = thisDevice(app)
    private val kept = app.getSharedPreferences("known_devices", Context.MODE_PRIVATE)
    private val asked = MutableStateFlow<Question?>(null)

    /** The one the person is asked about now. */
    val asking: StateFlow<Question?> = asked.asStateFlow()
    private var waiting = emptyList<Question>()

    /** The ids that this device let others in as: that of its own key, or of the session a password opened. */
    private val own: Set<String> get() = kept.getStringSet(LET_IN_AS, null).orEmpty()
    private val lookNow = Channel<Unit>(Channel.CONFLATED)
    private var looked: Long? = null

    /** A yes was given here, as [id]. Kept: the app may be closed before the next look. */
    fun letInAs(id: String) {
        kept.edit().putStringSet(LET_IN_AS, own + id).apply()
        looked = null
        lookNow.trySend(Unit)
    }

    /** Nobody is signed in any more. */
    fun forget() {
        asked.value = null
        waiting = emptyList()
        looked = null
    }

    /** For as long as the app is on screen and signed in. */
    suspend fun watch(): Nothing {
        while (true) {
            look()
            withTimeoutOrNull(BETWEEN) { lookNow.receive() }
        }
    }

    /** Once an hour is enough, and never while somebody is being asked. */
    private suspend fun look() {
        if (me.kind == JoinKind.TV || asked.value != null || looked?.let { SystemClock.elapsedRealtime() - it < HOUR } == true) return
        val account = signedInHere(app, me) ?: return
        val (place, devices) = try {
            (place(account) ?: return) to account.devices()
        } catch (_: AndroidDeviceProblemException) {
            return
        } finally {
            account.close()
        }
        looked = SystemClock.elapsedRealtime()
        val new = unknown(devices, kept.getStringSet(place, null), own)
        kept.edit().putStringSet(place, devices.map { it.id }.toSet() - new.map { it.id }.toSet()).apply()
        waiting = new.map { Question(it, account.username, place) }
        next()
    }

    /** The person has seen it. False when it was to be removed and couldn't be. */
    suspend fun answered(remove: Boolean): Boolean {
        val question = asked.value ?: return true
        asked.value = null
        kept.edit().putStringSet(question.account, kept.getStringSet(question.account, null).orEmpty() + question.device.id).apply()
        val worked = !remove || removed(question)
        next()
        return worked
    }

    private suspend fun removed(question: Question): Boolean {
        val account = signedInHere(app, me) ?: return false
        return try {
            // Another server would say that it has no such device, and it would seem to be gone.
            if (place(account) != question.account) return false
            account.remove(question.device.id)
            true
        } catch (e: AndroidDeviceProblemException) {
            e.problem == AndroidDeviceProblem.Gone
        } finally {
            account.close()
        }
    }

    /** Where the known ones of this account are kept. Whose list it is says nothing to whoever reads these settings. */
    private suspend fun place(account: DulcetJoinAccount): String? = account.offeredBy()?.let { server ->
        MessageDigest.getInstance("SHA-256").digest("$server\n${account.username}".encodeToByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }

    private fun next() {
        asked.value = waiting.firstOrNull() ?: return
        waiting = waiting.drop(1)
    }

    private companion object {
        const val LET_IN_AS = "let_in_as"
        const val HOUR = 3_600_000L
        const val BETWEEN = 600_000L
    }
}

/**
 * The oldest first. On the first look, without [known], everything is known already. So is what this device let in, whether as itself or as
 * one of [own]; by that and never by a name, which two can share.
 */
internal fun unknown(devices: List<AndroidOwnDevice>, known: Set<String>?, own: Set<String> = emptySet()): List<AndroidOwnDevice> {
    val here = own + devices.filter { it.isThisOne }.map { it.id }
    return if (known == null) emptyList() else devices.filter { !it.isThisOne && it.id !in known && it.letInById !in here }.sortedBy { it.addedAt.orEmpty() }
}
