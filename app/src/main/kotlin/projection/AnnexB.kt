package projection

import java.io.ByteArrayOutputStream

/** Annex-B reader for the deliberately restricted, single-slice input used by this prototype. */
object AnnexB {
    data class Frame(val data: ByteArray, val key: Boolean)
    data class Units(val config: ByteArray, val frames: List<Frame>)

    fun accessUnits(bytes: ByteArray): Units {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i + 2 < bytes.size) {
            if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte()) {
                starts += if (i > 0 && bytes[i - 1] == 0.toByte()) i - 1 else i
                i += 3
            } else i++
        }
        require(starts.isNotEmpty() && starts.first() == 0) { "video must be Annex-B H.264 with start codes" }
        val config = ByteArrayOutputStream()
        val pending = ByteArrayOutputStream()
        val frames = mutableListOf<Frame>()
        var sps = false
        var pps = false
        starts.forEachIndexed { index, start ->
            val end = starts.getOrElse(index + 1) { bytes.size }
            val header = start + if (bytes[start + 2] == 1.toByte()) 3 else 4
            require(header < end) { "empty H.264 NAL unit" }
            val nal = bytes.copyOfRange(start, end)
            when (val type = bytes[header].toInt() and 31) {
                7, 8 -> {
                    if (frames.isEmpty()) {
                        config.write(nal)
                        if (type == 7) sps = true else pps = true
                    } else pending.write(nal)
                }
                1, 5 -> {
                    require(firstMb(bytes, header + 1, end) == 0) { "multi-slice H.264 is not supported" }
                    require(sps && pps) { "video must begin with SPS and PPS" }
                    require(frames.isNotEmpty() || type == 5) { "first picture must be an IDR" }
                    pending.write(nal)
                    frames += Frame(pending.toByteArray(), type == 5)
                    pending.reset()
                }
                else -> pending.write(nal)
            }
        }
        require(frames.isNotEmpty()) { "video contains no pictures" }
        return Units(config.toByteArray(), frames)
    }

    private fun firstMb(bytes: ByteArray, from: Int, end: Int): Int {
        require(from < end) { "truncated H.264 slice" }
        // first_mb_in_slice is the first unsigned Exp-Golomb value; zero is the leading 1 bit.
        return if ((bytes[from].toInt() and 0x80) != 0) 0 else 1
    }
}
