package projection

import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Appends whole lines to a log file, each prefixed with a local timestamp (millisecond precision). */
class LogFile(private val out: OutputStream, private val now: () -> ZonedDateTime = ZonedDateTime::now) {
    @Synchronized fun line(tag: String, text: ByteArray) {
        // One write per line, so other processes appending to the same file don't split it.
        out.write("${now().format(TIME)} $tag".toByteArray() + text + '\n'.code.toByte())
        out.flush()
    }

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")

        /** Copies everything this process prints to stdout and stderr into [file] (appending) as well. */
        fun install(file: Path) {
            file.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            val log = LogFile(FileOutputStream(file.toFile(), true))
            System.setOut(PrintStream(TeeStream(System.out, log, ""), true, Charsets.UTF_8))
            System.setErr(PrintStream(TeeStream(System.err, log, "stderr: "), true, Charsets.UTF_8))
        }
    }
}

/** Passes bytes on to [original] unchanged and every completed line to [log]. */
class TeeStream(private val original: OutputStream, private val log: LogFile, private val tag: String) : OutputStream() {
    private val pending = java.io.ByteArrayOutputStream()

    @Synchronized override fun write(b: Int) {
        original.write(b)
        if (b == '\n'.code) emit() else pending.write(b)
    }

    @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
        original.write(b, off, len)
        var start = off
        for (i in off until off + len) {
            if (b[i] == '\n'.code.toByte()) {
                pending.write(b, start, i - start)
                emit()
                start = i + 1
            }
        }
        pending.write(b, start, off + len - start)
    }

    override fun flush() = original.flush()

    private fun emit() {
        val bytes = pending.toByteArray()
        pending.reset()
        val line = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.copyOf(bytes.size - 1) else bytes
        runCatching { log.line(tag, line) }
    }
}
