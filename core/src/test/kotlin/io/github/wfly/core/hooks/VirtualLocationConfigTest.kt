package io.github.wfly.core.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualLocationConfigTest {

    @Test
    fun fallbackCoords_inRange() {
        assertTrue(VirtualLocationConfig.FALLBACK_LATITUDE in -90.0..90.0)
        assertTrue(VirtualLocationConfig.FALLBACK_LONGITUDE in -180.0..180.0)
    }

    @Test
    fun validate_acceptsGlobalCoordinatesAndRejectsOutOfRange() {
        assertNotNull(VirtualLocationConfig.validate(16.61953, 98.56146))
        assertNull(VirtualLocationConfig.validate(91.0, 0.0))
        assertNull(VirtualLocationConfig.validate(0.0, 181.0))
    }

    @Test
    fun fmt_usesUsLocale() {
        val s = VirtualLocationConfig.fmt(39.9042)
        assertTrue(s.contains('.'))
        assertEquals(6, s.substringAfter('.').length)
    }
}
