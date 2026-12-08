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
