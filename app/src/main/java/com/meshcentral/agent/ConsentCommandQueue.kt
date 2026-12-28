package com.meshcentral.agent

import java.util.concurrent.Executor

// Holds file requests until the user approves the session, then runs them in order.
internal class ConsentCommandQueue(
    private val executor: Executor,
    private val maxPendingCommands: Int = 32,
    private val maxQueuedCommands: Int = 256,
    private val onError: (Exception) -> Unit = { println("File request failed: ${it.javaClass.simpleName}") }
) {
    private val lock = Any()
    private val commands = ArrayDeque<() -> Unit>()
    private var approved = false
    private var closed = false
    private var draining = false

    // MARK: - Adding Requests
    fun submit(command: () -> Unit): Boolean = synchronized(lock) {
        if (closed || commands.size >= if (approved) maxQueuedCommands else maxPendingCommands) {
            return false
        }
        commands.addLast(command)
        scheduleDrain()
        true
    }

    // MARK: - Approving and Closing
    fun approve() = synchronized(lock) {
        if (closed) return
        approved = true
        scheduleDrain()
    }

    fun close(cleanup: () -> Unit) = synchronized(lock) {
        if (closed) return
        closed = true
        commands.clear()
        // Clean up after the current request finishes, so a file is never cut off while it is being saved.
        executor.execute(cleanup)
    }

    // MARK: - Running Requests
    private fun scheduleDrain() {
        if (!approved || draining || commands.isEmpty()) return
        draining = true
        executor.execute {
            while (true) {
                val command = synchronized(lock) {
                    if (closed || commands.isEmpty()) {
                        draining = false
                        null
                    } else {
                        commands.removeFirst()
                    }
                } ?: break
                try {
                    command()
                } catch (ex: Exception) {
                    onError(ex)
                }
            }
        }
    }
}
