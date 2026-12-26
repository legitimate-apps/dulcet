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
    class Question(val device: AndroidOwnDevice, val username: String)

    private val app = context.applicationContext
    private val me = thisDevice(app)
    private val kept = app.getSharedPreferences("known_devices", Context.MODE_PRIVATE)
    private val asked = MutableStateFlow<Question?>(null)

    /** The one the person is asked about now. */
    val asking: StateFlow<Question?> = asked.asStateFlow()
    private var place = ""
    private var waiting = emptyList<Question>()

    /** Let in from this device, with a yes given here. Kept: the app may be closed before the next look. */
    private var letInHere: Set<String>
        get() = kept.getStringSet(LET_IN_HERE, null).orEmpty()
        set(names) = kept.edit().putStringSet(LET_IN_HERE, names).apply()
    private val lookNow = Channel<Unit>(Channel.CONFLATED)
    private var looked: Long? = null

    fun letIn(name: String) {
        letInHere += name
        looked = null
        lookNow.trySend(Unit)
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
        val before = letInHere
        val (server, devices) = try {
            (account.offeredBy() ?: return) to account.devices()
        } catch (_: AndroidDeviceProblemException) {
            return
        } finally {
            account.close()
        }
        looked = SystemClock.elapsedRealtime()
        // Whose list it is says nothing to whoever reads these settings.
        place = MessageDigest.getInstance("SHA-256").digest("$server\n${account.username}".encodeToByteArray()).take(8).joinToString("") { "%02x".format(it) }
        val mine = letInHere.toMutableSet()
        val new = unknown(devices, kept.getStringSet(place, null)).filterNot { mine.remove(it.name) }
        // Whoever was let in before this look and isn't on the list has gone again.
        letInHere = mine - before
        kept.edit().putStringSet(place, devices.map { it.id }.toSet() - new.map { it.id }.toSet()).apply()
        waiting = new.map { Question(it, account.username) }
        next()
    }

    /** The person has seen it. False when it was to be removed and couldn't be. */
    suspend fun answered(remove: Boolean): Boolean {
        val device = asked.value?.device ?: return true
        asked.value = null
        kept.edit().putStringSet(place, kept.getStringSet(place, null).orEmpty() + device.id).apply()
        val worked = !remove || removed(device)
        next()
        return worked
    }

    private suspend fun removed(device: AndroidOwnDevice): Boolean {
        val account = signedInHere(app, me) ?: return false
        return try {
            account.remove(device.id)
            true
        } catch (e: AndroidDeviceProblemException) {
            e.problem == AndroidDeviceProblem.Gone
        } finally {
            account.close()
        }
    }

    private fun next() {
        asked.value = waiting.firstOrNull() ?: return
        waiting = waiting.drop(1)
    }

    private companion object {
        const val LET_IN_HERE = "let_in_here"
        const val HOUR = 3_600_000L
        const val BETWEEN = 600_000L
    }
}

/** The oldest first. On the first look, without [known], everything is known already. */
internal fun unknown(devices: List<AndroidOwnDevice>, known: Set<String>?): List<AndroidOwnDevice> =
    if (known == null) emptyList() else devices.filter { !it.isThisOne && it.id !in known }.sortedBy { it.addedAt.orEmpty() }
