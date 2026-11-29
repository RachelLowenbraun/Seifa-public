package com.seifa.safety.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which Safety Circle contacts haven't confirmed yet. A newly added contact
 * is "pending" until they reply YES (or כן) to the invitation text; contacts
 * added before this feature existed count as confirmed.
 */
@Singleton
class ContactApprovalStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("seifa_circle_approval", Context.MODE_PRIVATE)
    private val _pending = MutableStateFlow(read())
    val pending: StateFlow<Set<Long>> = _pending.asStateFlow()

    fun isPending(id: Long) = id in _pending.value

    fun markPending(id: Long) = write(_pending.value + id)

    /** Returns true if the contact was pending (so the driver can be told). */
    fun approve(id: Long): Boolean {
        if (id !in _pending.value) return false
        write(_pending.value - id)
        return true
    }

    fun forget(id: Long) = write(_pending.value - id)

    private fun read(): Set<Long> =
        prefs.getStringSet("pending", emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet()

    @Synchronized
    private fun write(ids: Set<Long>) {
        prefs.edit().putStringSet("pending", ids.map { it.toString() }.toSet()).apply()
        _pending.value = ids
    }
}
