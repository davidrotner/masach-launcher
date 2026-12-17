package io.github.davidrotner.masach.remote.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class PairingQrTest {
    @Test
    fun urlCarriesCodeInFragmentOnly() {
        assertEquals("https://h.example/pair#c=12345678", pairingQrUrl("https://h.example/pair", "12345678"))
        assertNull(pairingQrUrl("https://h.example/pair", "1234"))
        assertNull(pairingQrUrl("http://h.example/pair", "12345678"))
        assertNull(pairingQrUrl("https://h.example/pair?x=1", "12345678"))
    }

    @Test
    fun sizesFollowVersion() {
        assertEquals(21, QrEncoder.encode("A").size)
        val m = QrEncoder.encode("https://masach.example.org/pair#c=12345678")
        assertEquals(m.size, m[0].size)
        assertEquals(0, (m.size - 17) % 4)
        // Optional decode check: QR_DUMP_DIR set → write PBM files for an external decoder.
        val dir = System.getenv("QR_DUMP_DIR") ?: return
        listOf("A", "https://masach.example.org/pair#c=12345678", "https://" + "x".repeat(150) + "/pair#c=87654321")
            .forEachIndexed { i, text ->
                val q = QrEncoder.encode(text); val n = q.size + 8
                val sb = StringBuilder("P1\n$n $n\n")
                for (y in 0 until n) { for (x in 0 until n) { val d = x in 4 until n - 4 && y in 4 until n - 4 && q[y - 4][x - 4]; sb.append(if (d) "1 " else "0 ") }; sb.append('\n') }
                File(dir, "qr$i.pbm").writeText(sb.toString()); File(dir, "qr$i.txt").writeText(text)
            }
    }
}
