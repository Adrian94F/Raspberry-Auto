package projection

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PrototypeTest {
    private fun nal(vararg b: Int) = byteArrayOf(0, 0, 0, 1) + b.map { it.toByte() }.toByteArray()
    private val sps = nal(0x67, 1)
    private val pps = nal(0x68, 1)
    private val idr = nal(0x65, 0x80)
    private val p = nal(0x41, 0x80)

    @Test fun splitsAndPreservesAnnexB() {
        val result = AnnexB.accessUnits(sps + pps + idr + p)
        assertArrayEquals(sps + pps, result.config)
        assertEquals(2, result.frames.size)
        assertTrue(result.frames[0].key)
        assertFalse(result.frames[1].key)
        assertArrayEquals(idr, result.frames[0].data)
    }

    @Test fun rejectsUnsupportedAndIncompleteVideo() {
        for (video in listOf(byteArrayOf(), sps + pps, sps + pps + p, sps + pps + nal(0x65, 0x40), idr)) {
            assertThrows(IllegalArgumentException::class.java) { AnnexB.accessUnits(video) }
        }
    }

    @Test fun validatesCommandLine() {
        val opts = parseOptions(arrayOf("--video", "clip.h264", "--port", "5278"))
        assertEquals(5278, opts.port)
        assertFalse(opts.simulator)
        for (args in listOf(emptyArray(), arrayOf("--video", "x", "--port", "0"),
                arrayOf("--simulator", "--video", "x"), arrayOf("--simulator", "--touch", "1280,0"),
                arrayOf("--video", "x", "--output", "y"), arrayOf("--video", "x", "--port"))) {
            assertThrows(IllegalArgumentException::class.java) { parseOptions(args) }
        }
    }

    @Test fun refusesToOverwriteCredentialsDirectory() {
        val dir = Files.createTempDirectory("aascreen-credentials")
        try {
            val error = assertThrows(IllegalArgumentException::class.java) { Credentials.create(dir) }
            assertTrue(error.message!!.contains("already exists"))
            assertTrue(Files.isDirectory(dir))
        } finally {
            Files.delete(dir)
        }
    }
}
