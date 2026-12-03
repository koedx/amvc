package app.softfog.amvc.engine.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnnexBTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun splitsSpsAndPps() {
        val sps = b(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x28)
        val pps = b(0, 0, 0, 1, 0x68, 0xee, 0x3c, 0x80)
        val sei = b(0, 0, 1, 0x06, 0x05, 0x01)
        val (s, p) = AnnexB.splitH264(sps + sei + pps)!!
        assertArrayEquals(sps, s)
        assertArrayEquals(pps, p)
        assertEquals(3, AnnexB.units(sps + sei + pps).size)
        assertNull(AnnexB.splitH264(sps))
    }
}
