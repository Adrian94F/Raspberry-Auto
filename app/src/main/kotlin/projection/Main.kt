package projection

import aap_protobuf.service.inputsource.message.PointerActionOuterClass.PointerAction
import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import net.prototux.aare.aap.*
import net.prototux.aare.aap.cert.SelfSignedCertificate
import net.prototux.aare.headunit.HeadUnit
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

private const val USAGE = "Usage: --init-credentials <directory> | --wireless <config file> | [--simulator | --video <file>] [--port <1-65535>] [--credentials <directory>] [--output <file>] [--touch <x>,<y>]"

data class Options(
    val init: Path?, val video: Path?, val simulator: Boolean, val port: Int,
    val credentials: Path, val output: Path?, val touch: Pair<Int, Int>?,
    val wireless: Path? = null,
)

fun parseOptions(args: Array<String>): Options {
    var init: Path? = null
    var video: Path? = null
    var simulator = false
    var port = 5277
    var credentials = Path.of("simulator-credentials")
    var output: Path? = null
    var touch: Pair<Int, Int>? = null
    var wireless: Path? = null
    val seen = mutableSetOf<String>()
    var i = 0
    while (i < args.size) {
        val flag = args[i++]
        require(seen.add(flag)) { "duplicate option $flag" }
        fun value(): String {
            require(i < args.size && !args[i].startsWith("--")) { "missing value for $flag" }
            return args[i++]
        }
        when (flag) {
            "--init-credentials" -> init = Path.of(value())
            "--wireless" -> wireless = Path.of(value())
            "--video" -> video = Path.of(value())
            "--simulator" -> simulator = true
            "--port" -> port = value().toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw IllegalArgumentException("port must be 1..65535")
            "--credentials" -> credentials = Path.of(value())
            "--output" -> output = Path.of(value())
            "--touch" -> {
                val parts = value().split(',')
                require(parts.size == 2) { "touch must be x,y" }
                val x = parts[0].toIntOrNull()
                val y = parts[1].toIntOrNull()
                require(x != null && y != null && x in 0..1279 && y in 0..719) { "touch must be within 1280x720" }
                touch = x to y
            }
            else -> throw IllegalArgumentException("unknown option $flag")
        }
    }
    when {
        init != null -> require(seen.size == 1) { "--init-credentials cannot be combined with other options" }
        wireless != null -> require(seen.size == 1) { "--wireless cannot be combined with other options" }
        else -> {
            require(simulator.xor(video != null)) { "specify exactly one of --simulator and --video" }
            require(simulator || (output == null && touch == null)) { "--output and --touch require --simulator" }
        }
    }
    return Options(init, video, simulator, port, credentials, output, touch, wireless)
}

fun main(args: Array<String>) {
    try {
        val opts = parseOptions(args)
        if (opts.init != null) {
            Credentials.create(opts.init)
            println("Created simulator identities in ${opts.init}; protect the private keys.")
        } else if (opts.wireless != null) Wireless.run(opts.wireless)
        else if (opts.simulator) runSimulator(opts) else runPhone(opts)
    } catch (e: Exception) {
        System.err.println("Error: ${e.message ?: e.javaClass.simpleName}")
        System.err.println(USAGE)
        exitProcess(1)
    }
}

object Credentials {
    fun create(dir: Path) {
        require(!Files.exists(dir)) {
            "credentials directory already exists: $dir (use a new directory; existing keys are never overwritten)"
        }
        val posix = Files.getFileStore(dir.toAbsolutePath().parent).supportsFileAttributeView("posix")
        if (posix) Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        else Files.createDirectory(dir)
        for (role in listOf("phone", "headunit")) writeRole(dir, role, "AAscreen simulator $role", posix)
    }

    /** The wireless phone identity in [dir], generated on first use; existing keys are kept. */
    fun phoneIdentity(dir: Path): PhoneIdentity {
        if (!Files.exists(dir.resolve("phone.crt"))) {
            writeRole(dir, "phone", "AAscreen phone", Files.getFileStore(dir).supportsFileAttributeView("posix"))
        }
        return identity(dir, "phone")
    }

    private fun writeRole(dir: Path, role: String, commonName: String, posix: Boolean) {
        val generated = SelfSignedCertificate.generate(commonName)
        val key = dir.resolve("$role.key")
        if (posix) Files.createFile(key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        else Files.createFile(key)
        Files.write(key, generated.keyPair.private.encoded)
        Files.write(dir.resolve("$role.crt"), generated.certificate.encoded, StandardOpenOption.CREATE_NEW)
    }

    fun certificate(dir: Path, role: String): X509Certificate =
        Files.newInputStream(dir.resolve("$role.crt")).use {
            (CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate).also { cert -> cert.checkValidity() }
        }

    fun identity(dir: Path, role: String): PhoneIdentity {
        val cert = certificate(dir, role)
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Files.readAllBytes(dir.resolve("$role.key"))))
        val signed = Signature.getInstance("SHA256withRSA").run { initSign(key); update(byteArrayOf(1)); sign() }
        require(Signature.getInstance("SHA256withRSA").run { initVerify(cert); update(byteArrayOf(1)); verify(signed) }) {
            "$role certificate and private key do not match"
        }
        return PhoneIdentity(cert, key)
    }
    fun pins(cert: X509Certificate, name: String) = MemoryPinStore().apply { add(name, fingerprint(cert)) }
}

/** Loads a looped Annex-B H.264 stream (see the README for its restrictions). */
fun loadVideo(file: Path): AnnexB.Units {
    val size = Files.size(file)
    require(size in 1..(64L * 1024 * 1024)) { "video must be 1 byte to 64 MiB" }
    return AnnexB.accessUnits(Files.readAllBytes(file))
}

private fun runPhone(opts: Options) {
    val units = loadVideo(requireNotNull(opts.video))
    val identity = Credentials.identity(opts.credentials, "phone")
    val pins = Credentials.pins(Credentials.certificate(opts.credentials, "headunit"), "headunit")
    println("Loaded ${units.frames.size} frames; looping at 30 fps")
    ServerSocket(opts.port, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        println("Listening on 127.0.0.1:${server.localPort}")
        while (true) {
            val socket = server.accept()
            println("Head unit connected")
            val projection = Projection(SocketTransport(socket), identity, PhoneDescription("AAscreen", "AAscreen"),
                SessionOptions(pins = pins, peerKey = "headunit"), units)
            projection.start()
            projection.await()
        }
    }
}

private fun runSimulator(opts: Options) {
    val identity = Credentials.identity(opts.credentials, "headunit")
    val pins = Credentials.pins(Credentials.certificate(opts.credentials, "phone"), "phone")
    val output = opts.output?.let { Files.newOutputStream(it, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE) }
    output.use { sink ->
        val done = CountDownLatch(1)
        val sentTouch = AtomicBoolean(false)
        lateinit var hu: HeadUnit
        val listener = object : HeadUnit.Listener {
            override fun status(text: String) { println("Simulator: $text") }
            override fun videoStarted(width: Int, height: Int) { println("Simulator video: ${width}x$height") }
            override fun videoCodecConfig(data: ByteArray, offset: Int, length: Int) { sink?.write(data, offset, length); sink?.flush() }
            override fun video(data: ByteArray, offset: Int, length: Int) {
                sink?.write(data, offset, length); sink?.flush()
                if (sentTouch.compareAndSet(false, true)) {
                    println("Simulator received video")
                    opts.touch?.let { (x, y) ->
                        hu.touch(PointerAction.ACTION_DOWN, x, y)
                        hu.touch(PointerAction.ACTION_UP, x, y)
                        println("Simulator sent touch $x,$y")
                    }
                }
            }
            override fun audioStart(stream: AudioStreamType, config: AudioConfiguration) {}
            override fun audio(stream: AudioStreamType, data: ByteArray, offset: Int, length: Int) {}
            override fun audioStop(stream: AudioStreamType) {}
            override fun micOpened() {}
            override fun micClosed() {}
            override fun navigation(text: String) {}
            override fun nowPlaying(text: String) {}
            override fun closed(reason: String) { println("Simulator closed: $reason"); done.countDown() }
        }
        Socket(InetAddress.getByName("127.0.0.1"), opts.port).use { socket ->
            hu = HeadUnit(SocketTransport(socket), identity, HeadUnit.Options(), listener, pins)
            hu.start()
            done.await()
        }
    }
}
