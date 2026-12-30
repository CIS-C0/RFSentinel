package com.rfsentinel.app.sdr

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class P25SystemNameTest {
    @Test
    fun aSystemKeepsItsNameUntilItIsRemoved() {
        val c: Context = RuntimeEnvironment.getApplication()
        P25Services.clear(c)
        assertNull(P25Services.systemName(c, "3A1"))
        P25Services.nameSystem(c, "3A1", "  Sample\tCounty \n")
        P25Services.nameSystem(c, "3A2", "Other")
        assertEquals("Sample County", P25Services.systemName(c, "3A1"))
        assertEquals("3A1\tSample County\n3A2\tOther", java.io.File(c.filesDir, "p25/system_names.tsv").readText())
        P25Services.nameSystem(c, "3A1", " ")
        assertNull(P25Services.systemName(c, "3A1"))
        P25Services.clear(c)
        assertNull(P25Services.systemName(c, "3A2"))
    }
}
