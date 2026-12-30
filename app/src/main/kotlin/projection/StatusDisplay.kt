package projection

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer
import kotlin.concurrent.thread

/** The connection status for an optional display; does nothing until a display is installed. */
object StatusDisplay {
    @Volatile private var display: Oled? = null

    fun install(display: Oled) { this.display = display }

    fun show(title: String, detail: String = "") { display?.show(title, detail) }
}

/**
 * A 128x64 SSD1306 OLED on I2C (for example the 0.96" GM009605 board), written with `i2ctransfer`
 * from i2c-tools on its own thread. It is optional: a missing bus, display or tool is logged once
 * and never blocks or fails the caller. The screen is redrawn every [refreshMs], so a display that
 * is plugged in (again) later shows the current status.
 */
class Oled(
    private val bus: Int,
    private val address: Int,
    private val run: (List<String>) -> CarWifi.CommandResult = { CarWifi.runCommand(it, timeoutSeconds = 5) },
    private val busExists: () -> Boolean = { Files.exists(Path.of("/dev/i2c-$bus")) },
    private val refreshMs: Long = 5_000,
) {
    private data class Screen(val title: String, val detail: String)

    private val lock = Object()
    private val io = Any()
    private var latest: Screen? = null
    private var stopped = false
    private var present: Boolean? = null

    fun start() {
        thread(name = "oled", isDaemon = true) { loop() }
    }

    fun show(title: String, detail: String) = synchronized(lock) {
        latest = Screen(title, detail)
        lock.notifyAll()
    }

    /** Draws a last screen and stops updating, for shutdown. */
    fun finish(title: String, detail: String) {
        synchronized(lock) {
            stopped = true
            lock.notifyAll()
        }
        synchronized(io) { draw(Screen(title, detail)) }
    }

    private fun loop() {
        var drawn: Screen? = null
        while (true) {
            val screen = synchronized(lock) {
                if (!stopped && latest == drawn) lock.wait(refreshMs)
                if (stopped) return
                latest
            } ?: continue
            synchronized(io) {
                if (synchronized(lock) { stopped }) return
                if (!draw(screen)) return
            }
            drawn = screen
        }
    }

    /** False when the display can never work (no i2ctransfer). */
    private fun draw(screen: Screen): Boolean {
        if (!busExists()) {
            report(false, "/dev/i2c-$bus does not exist (I2C is not enabled)")
            return true
        }
        val result = try {
            run(command(bus, address, render(screen.title, screen.detail)))
        } catch (e: IOException) {
            println("Status display off: cannot run i2ctransfer (install i2c-tools): ${e.message}")
            return false
        }
        report(result.status == 0, result.output)
        return true
    }

    private fun report(ok: Boolean, reason: String) {
        if (ok == present) return
        present = ok
        val where = "I2C bus %d at 0x%02X".format(bus, address)
        println(if (ok) "Status display found on $where" else "Status display not available on $where (optional): $reason")
    }

    companion object {
        const val WIDTH = 128
        const val PAGES = 8
        /** Characters per text line: 5-pixel glyphs and a 1-pixel gap. */
        const val COLUMNS = 21
        private const val DETAIL_FIRST_PAGE = 2

        /**
         * SSD1306 setup for a 128x64 panel with the internal charge pump at full contrast; the display is
         * switched on after the frame. Charge pump 0x95 is the higher voltage of SSD1315 boards (such as
         * GM009605 v4), which are faint at 0x14; SSD1306 treats it as plain "on".
         */
        private val INIT = listOf(
            0xD5, 0x80, 0xA8, 0x3F, 0xD3, 0x00, 0x40, 0x8D, 0x95, 0x20, 0x00, 0xA1, 0xC8, 0xDA, 0x12,
            0x81, 0xFF, 0xD9, 0xF1, 0xDB, 0x40, 0xA4, 0xA6, 0x2E, 0x21, 0x00, 0x7F, 0x22, 0x00, 0x07,
        )

        /** One i2ctransfer call that sets up the display, writes the whole [frame] and switches the display on. */
        fun command(bus: Int, address: Int, frame: ByteArray): List<String> {
            require(frame.size == WIDTH * PAGES) { "frame must be ${WIDTH * PAGES} bytes" }
            val target = "@0x%02x".format(address)
            fun message(bytes: List<Int>) = listOf("w${bytes.size}$target") + bytes.map { "0x%02x".format(it) }
            return listOf("i2ctransfer", "-y", bus.toString()) +
                message(listOf(0x00) + INIT) +
                message(listOf(0x40) + frame.map { it.toInt() and 0xFF }) +
                message(listOf(0x00, 0xAF))
        }

        /** The frame (SSD1306 page layout): [title] in an inverted top bar, [detail] word-wrapped below it. */
        fun render(title: String, detail: String): ByteArray {
            val frame = ByteArray(WIDTH * PAGES)
            frame.fill(0xFF.toByte(), 0, WIDTH)
            text(frame, 0, ascii(title).take(COLUMNS), invert = true)
            wrap(ascii(detail), COLUMNS).take(PAGES - DETAIL_FIRST_PAGE).forEachIndexed { index, line ->
                text(frame, DETAIL_FIRST_PAGE + index, line, invert = false)
            }
            return frame
        }

        /** Printable ASCII only: accents are dropped and other characters become '?'. */
        fun ascii(text: String): String =
            Normalizer.normalize(text.replace('ł', 'l').replace('Ł', 'L'), Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")
                .map { if (it in ' '..'~') it else '?' }.joinToString("")

        /** Lines of at most [width] characters, broken at spaces; longer words are split. */
        fun wrap(text: String, width: Int): List<String> {
            val lines = mutableListOf<String>()
            var line = ""
            for (word in text.split(Regex("\\s+")).filter { it.isNotEmpty() }.flatMap { it.chunked(width) }) {
                line = when {
                    line.isEmpty() -> word
                    line.length + 1 + word.length <= width -> "$line $word"
                    else -> { lines += line; word }
                }
            }
            if (line.isNotEmpty()) lines += line
            return lines
        }

        private fun text(frame: ByteArray, page: Int, text: String, invert: Boolean) {
            text.forEachIndexed { index, char ->
                val x = 1 + index * 6
                for (column in 0 until 5) {
                    val bits = FONT[(char - ' ') * 5 + column].toInt()
                    val offset = page * WIDTH + x + column
                    frame[offset] = (if (invert) frame[offset].toInt() xor bits else bits).toByte()
                }
            }
        }

        /** 5x7 glyphs for ' '..'~', five columns each, least significant bit at the top. */
        private val FONT: ByteArray = listOf(
            "0000000000", "00005f0000", "0007000700", "147f147f14", "242a7f2a12", "2313086462", "3649552250", "0005030000",
            "001c224100", "0041221c00", "082a1c2a08", "08083e0808", "0050300000", "0808080808", "0060600000", "2010080402",
            "3e5149453e", "00427f4000", "4261514946", "2141454b31", "1814127f10", "2745454539", "3c4a494930", "0171090503",
            "3649494936", "064949291e", "0036360000", "0056360000", "0814224100", "1414141414", "0041221408", "0201510906",
            "324979413e", "7e1111117e", "7f49494936", "3e41414122", "7f4141221c", "7f49494941", "7f09090101", "3e41415132",
            "7f0808087f", "00417f4100", "2040413f01", "7f08142241", "7f40404040", "7f0204027f", "7f0408107f", "3e4141413e",
            "7f09090906", "3e4151215e", "7f09192946", "4649494931", "01017f0101", "3f4040403f", "1f2040201f", "7f2018207f",
            "6314081463", "0304780403", "6151494543", "007f414100", "0204081020", "0041417f00", "0402010204", "4040404040",
            "0001020400", "2054545478", "7f48444438", "3844444420", "384444487f", "3854545418", "087e090102", "0c5252523e",
            "7f08040478", "00447d4000", "2040443d00", "007f102844", "00417f4000", "7c04180478", "7c08040478", "3844444438",
            "7c14141408", "081414187c", "7c08040408", "4854545420", "043f444020", "3c4040207c", "1c2040201c", "3c4030403c",
            "4428102844", "0c5050503c", "4464544c44", "0008364100", "00007f0000", "0041360800", "0201020402",
        ).joinToString("").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
