package io.github.alejandro12120.vela.servers

/** Called once per resume, and rechecked after the asynchronous transport probe. */
fun shouldAutoReconnect(
    sessionOpen: Boolean,
    connecting: Boolean,
    transfersActive: Boolean,
    hostKeyChanged: Boolean,
    disconnected: Boolean,
    transportConnected: Boolean,
): Boolean = sessionOpen && !connecting && !transfersActive && !hostKeyChanged &&
    (disconnected || !transportConnected)

/**
 * Checked before each queued transfer starts. Android 15 and later close an app's sockets seconds after
 * a system picker covers it, so the connection is often gone by the time a file is chosen.
 */
fun shouldReconnectForTransfer(
    sessionOpen: Boolean,
    uiAttached: Boolean,
    hostKeyChanged: Boolean,
    transportConnected: Boolean,
): Boolean = sessionOpen && uiAttached && !hostKeyChanged && !transportConnected
