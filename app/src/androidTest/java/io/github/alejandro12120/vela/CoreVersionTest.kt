package io.github.alejandro12120.vela

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.alejandro12120.vela.core.coreVersion
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreVersionTest {
    @Test
    fun nativeCoreReportsCrateVersion() {
        assertEquals("0.1.0", coreVersion())
    }
}
