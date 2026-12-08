package io.github.alejandro12120.vela.servers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalExitNoticeTest {
    @Test
    fun onlyReportedNonzeroExitStatusesProduceANoticeAndUnsignedValuesArePreserved() {
        assertNull(terminalExitNotice(null))
        assertNull(terminalExitNotice(0u))
        assertEquals(7u, terminalExitNotice(7u))
        assertEquals(UInt.MAX_VALUE, terminalExitNotice(UInt.MAX_VALUE))
    }
}
