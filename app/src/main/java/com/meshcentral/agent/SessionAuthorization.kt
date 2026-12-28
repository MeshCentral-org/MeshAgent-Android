package com.meshcentral.agent

// MARK: - Session Approval
// Whether a session is waiting, approved or closed. A closed session can't be opened again.
internal class SessionAuthorization {
    private enum class State { NEW, PENDING, APPROVED, CLOSED }
    @Volatile private var state = State.NEW

    val isApproved: Boolean get() = state == State.APPROVED
    val isPending: Boolean get() = state == State.PENDING
    val isClosed: Boolean get() = state == State.CLOSED

    @Synchronized
    fun begin(promptRequired: Boolean) {
        if (state == State.NEW) state = if (promptRequired) State.PENDING else State.APPROVED
    }

    @Synchronized
    fun approve(): Boolean {
        if (state != State.PENDING) return false
        state = State.APPROVED
        return true
    }

    @Synchronized
    fun close(): Boolean {
        if (state == State.CLOSED) return false
        state = State.CLOSED
        return true
    }
}

// MARK: - What the Operator May Do
// Operators can only control the device with full remote control rights.
internal fun desktopInputPermitted(rights: Long, viewOnly: Boolean): Boolean {
    if (viewOnly) return false
    val mask = rights and 0xffffffffL
    return mask == 0xffffffffL || ((mask and 0x8L) != 0L && (mask and (0x100L or 0x1000L or 0x10000L)) == 0L)
}

// A shared link may only open the session types the server listed.
internal fun isTunnelUsageAllowed(allowedUsages: List<Int>?, actualUsage: Int): Boolean =
    allowedUsages == null || actualUsage in allowedUsages

// An operator can ask for a prompt, but can't remove one the server requires.
internal fun combinedConsentFlags(required: Int, requested: Int?): Int = required or (requested ?: 0)

// MARK: - Waiting Requests
// Keeps requests in order. Each has its own id, so an old button can't answer a newer request.
internal class ConsentRequests<T> {
    private val pending = LinkedHashMap<String, T>()

    fun add(id: String, request: T) {
        if (!pending.containsKey(id)) pending[id] = request
    }
    fun remove(id: String): T? = pending.remove(id)
    fun first(): T? = pending.values.firstOrNull()
    fun contains(id: String): Boolean = pending.containsKey(id)
}
