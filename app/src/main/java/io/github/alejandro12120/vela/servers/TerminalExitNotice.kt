package io.github.alejandro12120.vela.servers

/** A server may close a shell without reporting status. Only a reported failure needs a notice. */
internal fun terminalExitNotice(status: UInt?): UInt? = status?.takeIf { it != 0u }
