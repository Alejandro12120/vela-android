package io.github.alejandro12120.vela.servers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumeReconnectTest {
    @Test
    fun reconnectsKnownDisconnectOrUnobservedTransportClosure() {
        assertTrue(shouldAutoReconnect(true, false, false, false, true, true))
        assertTrue(shouldAutoReconnect(true, false, false, false, false, false))
        assertFalse(shouldAutoReconnect(true, false, false, false, false, true))
    }

    @Test
    fun neverReplacesTransferConnectionOrRetriesAnInProgressConnectionOrChangedHost() {
        for (disconnected in listOf(false, true)) {
            for (alive in listOf(false, true)) {
                assertFalse(shouldAutoReconnect(false, false, false, false, disconnected, alive))
                assertFalse(shouldAutoReconnect(true, true, false, false, disconnected, alive))
                assertFalse(shouldAutoReconnect(true, false, true, false, disconnected, alive))
                assertFalse(shouldAutoReconnect(true, false, false, true, disconnected, alive))
            }
        }
    }
}
