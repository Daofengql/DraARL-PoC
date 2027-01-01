package cn.silverdragon.draarl.poc.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeGeneratorTest {
    @Test
    fun encodesBindUrlIntoVersion2LevelMWithValidPatterns() {
        val m = QrCodeGenerator.encode("draarl://bind?code=076334")
        assertEquals(2, m.version)
        assertEquals(25, m.size)
        assertTrue(m.modules[0][0])
        assertTrue(m.modules[0][6])
        assertTrue(m.modules[6][0])
        assertTrue(m.modules[3][3])
        assertFalse(m.modules[1][1])
        assertTrue(m.modules[4 * m.version + 9][8])
        for (i in 8 until m.size - 8) {
            assertEquals(i % 2 == 0, m.modules[6][i])
            assertEquals(i % 2 == 0, m.modules[i][6])
        }
    }

    @Test
    fun encodesLoginUrlIntoVersion6LevelM() {
        val token = "a".repeat(64)
        val m = QrCodeGenerator.encode("draarl://qr-login?token=$token")
        assertEquals(6, m.version)
        assertEquals(41, m.size)
        assertTrue(m.modules[4 * m.version + 9][8])
    }
}
