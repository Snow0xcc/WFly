package io.github.lovkem1.okk.core.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatVersionTest {

    @Test
    fun parseName_common() {
        assertEquals(Triple(8, 0, 69), WeChatVersion.parseName("8.0.69"))
        assertEquals(Triple(8, 0, 76), WeChatVersion.parseName("8.0.76"))
        assertEquals(Triple(8, 0, 72), WeChatVersion.parseName("8.0.72"))
    }

    @Test
    fun primaryRange_only_79() {
        val v = WeChatVersion("8.0.79", 3200L, WeChatVersion.Channel.CN)
        assertTrue(v.inPrimaryRange)
        assertEquals("8.0.79（适配）", v.supportLabel)
        for (p in 69..78) {
            val other = WeChatVersion("8.0.$p", 3000L + p, WeChatVersion.Channel.CN)
            assertFalse("8.0.$p should not be primary", other.inPrimaryRange)
            assertEquals("暂未适配", other.supportLabel)
        }
    }

    @Test
    fun primaryRange_excludes_outside() {
        assertFalse(WeChatVersion("8.0.60", 1, WeChatVersion.Channel.CN).inPrimaryRange)
        assertFalse(WeChatVersion("8.0.81", 1, WeChatVersion.Channel.CN).inPrimaryRange)
        assertFalse(WeChatVersion("7.0.22", 1, WeChatVersion.Channel.CN).inPrimaryRange)
    }

    @Test
    fun primaryRange_excludes_80() {
        val v = WeChatVersion("8.0.80", 3220L, WeChatVersion.Channel.CN)
        assertFalse(v.inPrimaryRange)
        assertEquals("暂未适配", v.supportLabel)
    }

    @Test
    fun summary_contains_channel() {
        val s = WeChatVersion("8.0.79", 3200, WeChatVersion.Channel.CN).summary()
        assertTrue(s.contains("8.0.79"))
        assertTrue(s.contains("CN"))
        assertTrue(s.contains("（适配）"))
    }

    @Test
    fun classNames_stable_constants() {
        assertTrue(WeChatClassNames.MAIN_SETTINGS_UI.contains("MainSettingsUI"))
        assertTrue(WeChatClassNames.DO_REVOKE_LOG.contains("doRevokeMsg"))
        assertEquals("MicroMsg.SettingDataSource", WeChatClassNames.SETTING_DATA_SOURCE_TAG)
    }
}
