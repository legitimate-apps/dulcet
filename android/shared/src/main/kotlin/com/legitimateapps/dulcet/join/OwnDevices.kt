package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.core.AndroidDeviceProblem
import com.legitimateapps.dulcet.afterwards
import android.content.Context
import android.text.format.DateUtils
import com.legitimateapps.dulcet.core.AndroidDeviceProblemException
import com.legitimateapps.dulcet.core.AndroidOwnDevice
import com.legitimateapps.dulcet.shared.R
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Account → Devices: everything that was let in, each to be taken out by itself. */
class OwnDevices(context: Context, private val scope: CoroutineScope) {
    sealed interface State {
        data object Loading : State
        data object Failed : State
        class Loaded(val devices: List<AndroidOwnDevice>) : State
    }

    private val app = context.applicationContext
    private val me = thisDevice(app)
    private val states = MutableStateFlow<State>(State.Loading)
    val state: StateFlow<State> = states.asStateFlow()

    fun load() {
        scope.launch { read() }
    }

    private suspend fun read() {
        val account = signedInHere(app, me)
        if (account == null) {
            states.value = State.Failed
            return
        }
        states.value = try {
            State.Loaded(account.devices())
        } catch (_: AndroidDeviceProblemException) {
            states.value as? State.Loaded ?: State.Failed
        } finally {
            account.close()
        }
    }

    /** Goes on when the page is left: who chose Remove counts on it. [failed] is told when the device is still on the list. */
    fun remove(device: AndroidOwnDevice, failed: () -> Unit) {
        afterwards.launch {
            val account = signedInHere(app, me) ?: return@launch failed()
            try {
                account.remove(device.id)
            } catch (e: AndroidDeviceProblemException) {
                if (e.problem != AndroidDeviceProblem.Gone) failed()
            } finally {
                account.close()
            }
            load()
        }
    }
}

/** Whether the signed-in server keeps a list of devices. Null while it can't be asked. */
suspend fun listsDevices(context: Context): Boolean? {
    val account = signedInHere(context.applicationContext, thisDevice(context)) ?: return null
    return try {
        account.offeredBy() != null
    } catch (_: AndroidDeviceProblemException) {
        null
    } finally {
        account.close()
    }
}

val AndroidOwnDevice.joinKind: JoinKind get() = JoinKind.of(kind)

fun AndroidOwnDevice.title(context: Context): String = name.ifBlank { joinKind.title(context) }

/** Under its name: when it was last here, then who let it in. */
fun AndroidOwnDevice.lines(context: Context): List<String> {
    val used = if (isThisOne) context.getString(R.string.devices_this) else moment(lastUsedAt)?.let {
        val then = it.toInstant().toEpochMilli()
        val now = System.currentTimeMillis()
        // The server writes it down once an hour, so minutes would be made up.
        if (now - then < DateUtils.HOUR_IN_MILLIS) context.getString(R.string.devices_used_lately)
        else context.getString(R.string.devices_last_used, DateUtils.getRelativeTimeSpanString(then, now, DateUtils.HOUR_IN_MILLIS).toString())
    }
    val added = added()
    val by = letInBy?.takeIf { it.isNotBlank() }
    val letIn = added?.let { if (by != null) context.getString(R.string.devices_let_in_by, by, it) else context.getString(R.string.devices_let_in, it) }
    return listOfNotNull(used, letIn)
}

/** When it was let in, for a sentence. */
fun AndroidOwnDevice.added(): String? = moment(addedAt)?.atZoneSameInstant(ZoneId.systemDefault())?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))

private fun moment(iso: String?): OffsetDateTime? = iso?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }
