package projection

import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import net.prototux.aare.aap.AapLog
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.PinStore
import net.prototux.aare.aap.SessionOptions
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.wireless.JoinResult
import net.prototux.aare.aap.wireless.WifiCredentials
import net.prototux.aare.aap.wireless.WifiSecurity
import net.prototux.aare.aap.wireless.WirelessBootstrap
import net.prototux.aare.aap.wireless.WirelessBootstrapException
import net.prototux.aare.aap.wireless.WppStatus
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Settings of the wireless mode: a KEY=VALUE file shared with the Bluetooth helper (deploy/aascreen-bt). */
data class WirelessConfig(
    val carName: String?,
    val carAddress: String?,
    val phoneName: String,
    val wifiInterface: String,
    val video: Path,
    val resolution: VideoCodecResolutionType,
    val stateDir: Path,
    val btHelper: Path,
    val retrySeconds: Long,
    /** Also append the output, timestamped, to this file; null keeps it on stdout only. */
    val logFile: Path? = null,
    /** I2C bus of the optional status OLED; null turns it off. */
    val oledBus: Int? = 1,
    val oledAddress: Int = 0x3C,
) {
    companion object {
        /** Every key of the file; the BT_* ones other than BT_HELPER are only read by the Bluetooth helper. */
        val KEYS = setOf(
            "CAR_BT_NAME", "CAR_BT_ADDRESS", "PHONE_NAME", "BT_DISCOVERABLE", "BT_PIN", "BT_SCAN_SECONDS",
            "WIFI_INTERFACE", "VIDEO", "VIDEO_RESOLUTION", "STATE_DIR", "BT_HELPER", "RETRY_SECONDS", "LOG_FILE",
            "OLED_I2C_BUS", "OLED_I2C_ADDRESS",
        )
        val RESOLUTIONS = mapOf(
            "800x480" to VideoCodecResolutionType.VIDEO_800x480,
            "1280x720" to VideoCodecResolutionType.VIDEO_1280x720,
            "1920x1080" to VideoCodecResolutionType.VIDEO_1920x1080,
        )
        private val MAC = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
        private val INTERFACE = Regex("^[A-Za-z0-9_.-]{1,15}$")

        fun load(file: Path) = parse(Files.readString(file))

        /**
         * `KEY=VALUE` lines; blank lines and lines starting with `#` are skipped, one pair of
         * matching surrounding quotes is removed, and an empty value means unset.
         */
        fun values(text: String): Map<String, String> {
            val values = linkedMapOf<String, String>()
            text.lines().forEachIndexed { index, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                val eq = line.indexOf('=')
                require(eq > 0) { "config line ${index + 1}: expected KEY=VALUE" }
                val key = line.substring(0, eq).trim()
                var value = line.substring(eq + 1).trim()
                require(key in KEYS) { "config line ${index + 1}: unknown key $key" }
                require(key !in values) { "config line ${index + 1}: duplicate key $key" }
                if (value.length >= 2 && value.first() == value.last() && value.first() in "\"'") value = value.substring(1, value.length - 1)
                values[key] = value
            }
            return values.filterValues { it.isNotEmpty() }
        }

        fun parse(text: String): WirelessConfig {
            val v = values(text)
            val carName = v["CAR_BT_NAME"]
            val carAddress = v["CAR_BT_ADDRESS"]
            require(carName != null || carAddress != null) { "set CAR_BT_NAME (or CAR_BT_ADDRESS) in the config" }
            require(carAddress == null || MAC.matches(carAddress)) { "CAR_BT_ADDRESS must look like AA:BB:CC:DD:EE:FF" }
            val wifi = v["WIFI_INTERFACE"] ?: "wlan0"
            require(INTERFACE.matches(wifi)) { "WIFI_INTERFACE is not a valid interface name" }
            val resolution = requireNotNull(RESOLUTIONS[v["VIDEO_RESOLUTION"] ?: "1280x720"]) {
                "VIDEO_RESOLUTION must be one of ${RESOLUTIONS.keys.joinToString()}"
            }
            val retry = (v["RETRY_SECONDS"] ?: "10").toLongOrNull()?.takeIf { it in 1..3600 }
                ?: throw IllegalArgumentException("RETRY_SECONDS must be 1..3600")
            val logFile = v["LOG_FILE"]?.let(Path::of)
            require(logFile == null || logFile.isAbsolute) { "LOG_FILE must be an absolute path" }
            val oledBus = (v["OLED_I2C_BUS"] ?: "1").let { bus ->
                if (bus.equals("off", ignoreCase = true)) null
                else bus.toIntOrNull()?.takeIf { it in 0..255 } ?: throw IllegalArgumentException("OLED_I2C_BUS must be a bus number or off")
            }
            val oledAddress = (v["OLED_I2C_ADDRESS"] ?: "0x3C").let {
                if (it.startsWith("0x", ignoreCase = true)) it.substring(2).toIntOrNull(16) else it.toIntOrNull()
            }?.takeIf { it in 0x03..0x77 } ?: throw IllegalArgumentException("OLED_I2C_ADDRESS must be 0x03..0x77, for example 0x3C")
            return WirelessConfig(
                carName, carAddress?.uppercase(), v["PHONE_NAME"] ?: "AAscreen", wifi,
                Path.of(v["VIDEO"] ?: "/opt/aascreen/share/test-pattern.h264"), resolution,
                Path.of(v["STATE_DIR"] ?: "/var/lib/aascreen"), Path.of(v["BT_HELPER"] ?: "/opt/aascreen/bin/aascreen-bt"), retry,
                logFile, oledBus, oledAddress,
            )
        }
    }
}

/** Head unit certificate pins kept across restarts, one `<peer key> <sha256>` line each. */
class FilePinStore(private val file: Path) : PinStore {
    @Synchronized override fun get(peerKey: String): Set<String> = read()[peerKey].orEmpty()

    @Synchronized override fun add(peerKey: String, sha256: String) {
        require(peerKey.isNotEmpty() && sha256.isNotEmpty() && (peerKey + sha256).none(Char::isWhitespace)) { "invalid pin" }
        val pins = read().toMutableMap()
        pins[peerKey] = pins[peerKey].orEmpty() + sha256
        val text = pins.flatMap { (key, values) -> values.map { "$key $it\n" } }.joinToString("")
        val temp = Files.createTempFile(file.toAbsolutePath().parent, ".pins", ".tmp")
        try {
            Files.writeString(temp, text)
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun read(): Map<String, Set<String>> {
        if (!Files.exists(file)) return emptyMap()
        return Files.readAllLines(file).mapNotNull { line -> line.trim().split(Regex("\\s+")).takeIf { it.size == 2 } }
            .groupBy({ it[0] }, { it[1] }).mapValues { it.value.toSet() }
    }
}

/** The car's Android Auto RFCOMM link, relayed over the Bluetooth helper's stdin and stdout. */
class BluetoothLink private constructor(private val process: Process, val carAddress: String, val localAddress: String) : Closeable {
    val input: InputStream get() = process.inputStream
    val output: OutputStream get() = process.outputStream

    override fun close() {
        runCatching { process.outputStream.close() }
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        private val CONNECTED = Regex("^CONNECTED ([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5}) ([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})$")

        /** The car and adapter addresses from the helper's "CONNECTED <car> <adapter>" status line. */
        fun connectedLine(line: String): Pair<String, String>? =
            CONNECTED.matchEntire(line.trim())?.let { it.groupValues[1].uppercase() to it.groupValues[2].uppercase() }

        /** A short status display text for a helper log line; null for lines not worth showing. */
        fun displayStatus(line: String): String? = when {
            line.startsWith("Scanning ") -> "Searching for the car (put it in pairing mode)"
            line.matches(Regex("^Car .* not found$")) -> "Car not found"
            line.startsWith("Pairing with ") -> "Pairing: confirm the code on the car"
            line.startsWith("Pairing failed") -> "Pairing failed"
            line.startsWith("Car not reachable") || line.startsWith("Still waiting for the car") -> "Waiting for the car (on and in range?)"
            line.startsWith("The car does not list the Android Auto") -> "Enable wireless Android Auto in the car"
            line.startsWith("Connecting to the car's Android Auto") -> "Connecting to the Android Auto service"
            line.startsWith("Android Auto connection failed") -> "Android Auto service connection failed"
            else -> null
        }

        /**
         * Starts the helper and waits until it is connected to the car's Android Auto service. The
         * helper waits for an unreachable car by itself, so by default there is no time limit.
         */
        fun open(helper: Path, config: Path, timeoutMs: Long? = null): BluetoothLink {
            val process = ProcessBuilder(helper.toString(), "connect", "--config", config.toString()).start()
            val connected = CompletableFuture<Pair<String, String>>()
            thread(name = "bt-helper", isDaemon = true) {
                runCatching {
                    process.errorStream.bufferedReader().forEachLine { line ->
                        val addresses = connectedLine(line)
                        if (addresses != null && !connected.isDone) connected.complete(addresses)
                        else {
                            println("bt: $line")
                            displayStatus(line)?.let { StatusDisplay.show("Bluetooth", it) }
                        }
                    }
                }
                connected.completeExceptionally(IOException("Bluetooth helper exited with status ${process.waitFor()}"))
            }
            try {
                val (car, local) = if (timeoutMs == null) connected.get() else connected.get(timeoutMs, TimeUnit.MILLISECONDS)
                return BluetoothLink(process, car, local)
            } catch (e: Exception) {
                process.destroyForcibly()
                val cause = (e as? ExecutionException)?.cause ?: e
                throw IOException(if (e is TimeoutException) "Bluetooth helper timed out" else cause.message, cause)
            }
        }
    }
}

/** Joins the car's access point with NetworkManager, without storing its password. */
class CarWifi(
    private val iface: String,
    private val secretsDir: Path,
    private val run: (List<String>) -> CommandResult = ::runCommand,
) {
    data class CommandResult(val status: Int, val output: String)

    @Volatile var localAddress: String? = null
        private set

    fun join(credentials: WifiCredentials): JoinResult {
        val add = addCommand(iface, credentials)
            ?: return failed("unsupported Wi-Fi security ${credentials.security}", null)
        if (credentials.password.any { it == '\n' || it == '\r' }) return failed("the Wi-Fi password contains a line break", null)
        println("Joining the car's Wi-Fi $credentials on $iface")
        StatusDisplay.show("Wi-Fi", "Joining ${credentials.ssid}")
        run(listOf("nmcli", "connection", "delete", "id", CONNECTION))
        run(add).let { if (it.status != 0) return failed("nmcli could not create the connection", it) }
        val up = mutableListOf("nmcli", "--wait", "45", "connection", "up", "id", CONNECTION)
        var secrets: Path? = null
        try {
            if (credentials.security != WifiSecurity.OPEN) {
                // A temporary 0600 file keeps the password out of the process list and NetworkManager's profiles.
                secrets = Files.createTempFile(secretsDir, "wifi", ".secret")
                Files.writeString(secrets, "802-11-wireless-security.psk:${credentials.password}\n")
                up += listOf("passwd-file", secrets.toString())
            }
            run(up).let {
                if (it.status != 0) {
                    logScan(credentials)
                    return failed("could not join the car's Wi-Fi", it)
                }
            }
        } finally {
            secrets?.let { Files.deleteIfExists(it) }
        }
        val (local, gateway) = parseIp4(run(listOf("nmcli", "-g", "IP4.ADDRESS,IP4.GATEWAY", "device", "show", iface)).output)
        localAddress = local
        println("On the car's Wi-Fi: address ${local ?: "?"}, gateway ${gateway ?: "?"}")
        StatusDisplay.show("Wi-Fi", "Connected, address ${local ?: "?"}")
        return JoinResult.Joined(local, gateway)
    }

    fun leave() {
        localAddress = null
        if (run(listOf("nmcli", "connection", "down", "id", CONNECTION)).status == 0) println("Left the car's Wi-Fi")
    }

    private fun failed(message: String, result: CommandResult?): JoinResult.Failed {
        val text = message + (result?.output?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: "")
        println("Wi-Fi: $text")
        StatusDisplay.show("Wi-Fi failed", message)
        return JoinResult.Failed(WppStatus.WIFI_NETWORK_UNAVAILABLE, text)
    }

    /** Logs whether, and on which frequency, [iface] sees the car's network. */
    private fun logScan(credentials: WifiCredentials) {
        val scan = run(listOf("nmcli", "-t", "-f", "SSID,BSSID,FREQ,SIGNAL", "device", "wifi", "list", "ifname", iface, "--rescan", "yes"))
        val seen = scanMatches(scan.output, credentials)
        if (seen.isEmpty()) {
            println("Wi-Fi: $iface does not see the car's network ssid=\"${credentials.ssid}\" bssid=${credentials.bssid ?: "-"};" +
                " car hotspots are usually 5 GHz, which needs a 5 GHz-capable interface")
        }
        seen.forEach { println("Wi-Fi: $iface sees $it") }
    }

    companion object {
        const val CONNECTION = "aascreen-car"

        /** The nmcli command creating the car's connection profile; null for unsupported security. The password is never part of it. */
        fun addCommand(iface: String, credentials: WifiCredentials): List<String>? {
            val keyMgmt = when (credentials.security) {
                WifiSecurity.OPEN -> null
                WifiSecurity.WPA2_PERSONAL, WifiSecurity.WPA2_WPA3_PERSONAL -> "wpa-psk"
                WifiSecurity.WPA3_PERSONAL -> "sae"
                WifiSecurity.UNSUPPORTED -> return null
            }
            return buildList {
                addAll(listOf(
                    "nmcli", "connection", "add", "type", "wifi", "con-name", CONNECTION, "ifname", iface, "ssid", credentials.ssid,
                    "connection.autoconnect", "no", "802-11-wireless.hidden", "yes", "ipv4.route-metric", "900", "ipv6.method", "ignore",
                ))
                credentials.bssid?.let { addAll(listOf("802-11-wireless.bssid", it)) }
                // psk-flags 2: not saved, supplied at activation from the passwd-file.
                keyMgmt?.let { addAll(listOf("802-11-wireless-security.key-mgmt", it, "802-11-wireless-security.psk-flags", "2")) }
            }
        }

        /** The first IPv4 address (without prefix) and the gateway from `nmcli -g IP4.ADDRESS,IP4.GATEWAY device show`. */
        fun parseIp4(output: String): Pair<String?, String?> {
            val lines = output.lines()
            val address = lines.getOrNull(0)?.split('|')?.first()?.trim()?.substringBefore('/')?.takeIf { it.isNotEmpty() }
            val gateway = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() && it != "--" }
            return address to gateway
        }

        /**
         * The networks in `nmcli -t -f SSID,BSSID,FREQ,SIGNAL device wifi list` output that are the
         * car's, by SSID or BSSID (hidden networks list an empty SSID), as "ssid=… bssid=… 5180 MHz signal 70".
         */
        fun scanMatches(output: String, credentials: WifiCredentials): List<String> =
            output.lines().mapNotNull { line ->
                val fields = line.split(Regex("(?<!\\\\):")).map { it.replace("\\:", ":").replace("\\\\", "\\") }
                if (fields.size < 4) return@mapNotNull null
                val (ssid, bssid, frequency, signal) = fields
                val ours = (ssid.isNotEmpty() && ssid == credentials.ssid) || bssid.equals(credentials.bssid ?: "", ignoreCase = true)
                if (ours) "ssid=\"$ssid\" bssid=$bssid $frequency signal $signal" else null
            }

        fun runCommand(command: List<String>, timeoutSeconds: Long = 90): CommandResult {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            process.outputStream.close()
            val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readText() }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return CommandResult(-1, "${command.take(3).joinToString(" ")} timed out")
            }
            return CommandResult(process.exitValue(), output.get(5, TimeUnit.SECONDS).trim())
        }
    }
}

/**
 * Wireless Android Auto as the phone: Bluetooth RFCOMM bootstrap with the configured car, its
 * Wi-Fi, then the AAP session over TCP. Retries forever, for a service that starts at boot.
 */
object Wireless {
    private enum class Outcome { RETRY, RESTART, WAIT_FOR_PHONE_START }

    fun run(configFile: Path) {
        val config = WirelessConfig.load(configFile)
        config.logFile?.let { file ->
            runCatching { LogFile.install(file) }
                .onSuccess { println("Logging to $file") }
                .onFailure { println("Warning: cannot write the log file $file: ${it.message}") }
        }
        config.oledBus?.let { bus ->
            val oled = Oled(bus, config.oledAddress)
            StatusDisplay.install(oled)
            oled.start()
            Runtime.getRuntime().addShutdownHook(Thread { oled.finish("AAscreen", "Stopped") })
        }
        StatusDisplay.show("AAscreen", "Starting")
        val units = loadVideo(config.video)
        Files.createDirectories(config.stateDir)
        val identity = Credentials.phoneIdentity(config.stateDir)
        val pins = FilePinStore(config.stateDir.resolve("headunit-pins"))
        val instanceId = instanceId(config.stateDir)
        println("Wireless mode: car ${config.carName ?: config.carAddress}, Wi-Fi ${config.wifiInterface}, ${units.frames.size} frames")
        var phoneStartDelayMs = 0L
        while (true) {
            var problem: String? = null
            StatusDisplay.show("Bluetooth", "Connecting to ${config.carName ?: config.carAddress}")
            val outcome = try {
                attempt(config, configFile, units, identity, pins, instanceId, phoneStartDelayMs)
            } catch (e: WirelessBootstrapException) {
                println("Wireless setup failed: ${e.message}")
                problem = e.message
                when {
                    e.setupRestarted -> Outcome.RESTART
                    e.noStartRequest -> Outcome.WAIT_FOR_PHONE_START
                    else -> Outcome.RETRY
                }
            } catch (e: Exception) {
                println("Wireless attempt failed: ${e.message ?: e.javaClass.simpleName}")
                problem = e.message ?: e.javaClass.simpleName
                Outcome.RETRY
            }
            phoneStartDelayMs = if (outcome == Outcome.WAIT_FOR_PHONE_START) WirelessBootstrap.PHONE_START_DELAY_MS else 0
            if (outcome != Outcome.RESTART) {
                StatusDisplay.show("Retry in ${config.retrySeconds} s", problem ?: "Disconnected from the car")
                Thread.sleep(config.retrySeconds * 1000)
            }
        }
    }

    private fun attempt(
        config: WirelessConfig, configFile: Path, units: AnnexB.Units, identity: PhoneIdentity,
        pins: PinStore, instanceId: String, phoneStartDelayMs: Long,
    ): Outcome = BluetoothLink.open(config.btHelper, configFile).use { link ->
        println("Bluetooth link to ${link.carAddress} up (adapter ${link.localAddress})")
        StatusDisplay.show("Bluetooth", "Connected, waiting for the car's Wi-Fi details")
        val wifi = CarWifi(config.wifiInterface, config.stateDir)
        val projection = AtomicReference<Projection?>()
        val ending = AtomicBoolean(false)
        lateinit var bootstrap: WirelessBootstrap
        val listener = object : WirelessBootstrap.Listener {
            override fun connectWifi(credentials: WifiCredentials) = wifi.join(credentials)

            override fun onReady(ip: String, port: Int) {
                StatusDisplay.show("Android Auto", "Connecting to the head unit $ip:$port")
                thread(name = "aap-connect", isDaemon = true) {
                    try {
                        val socket = connect(ip, port, wifi.localAddress)
                        if (!bootstrap.sessionConnected()) {
                            socket.close()
                            return@thread
                        }
                        val session = Projection(
                            SocketTransport(socket), identity, PhoneDescription(config.phoneName, config.phoneName, instanceId = instanceId),
                            SessionOptions(pins = pins, peerKey = link.carAddress, trustOnFirstUse = true), units, config.resolution,
                            Projection.CarServices(link.localAddress), onClosed = { bootstrap.close() },
                            onRunning = { StatusDisplay.show("Android Auto", "Connected to ${config.carName ?: link.carAddress}") },
                        )
                        synchronized(projection) {
                            if (ending.get()) {
                                socket.close()
                                return@thread
                            }
                            projection.set(session)
                            session.start()
                        }
                    } catch (e: Exception) {
                        println("Could not reach the head unit at $ip:$port: ${e.message}")
                        bootstrap.close()
                    }
                }
            }
        }
        bootstrap = WirelessBootstrap(
            link.input, link.output, listener, AapLog.Stdout,
            WirelessBootstrap.Options(deviceName = config.phoneName, instanceId = instanceId, phoneStartDelayMs = phoneStartDelayMs),
        )
        try {
            bootstrap.run()
            println("Wireless link to the car ended")
        } finally {
            synchronized(projection) { ending.set(true) }
            projection.get()?.let {
                it.stop()
                if (!it.await(10_000)) println("Session did not close in time")
            }
            bootstrap.close()
            wifi.leave()
        }
        Outcome.RETRY
    }

    private fun connect(ip: String, port: Int, localAddress: String?): Socket {
        var last: IOException? = null
        repeat(5) {
            val socket = Socket()
            try {
                localAddress?.let { socket.bind(InetSocketAddress(InetAddress.getByName(it), 0)) }
                socket.connect(InetSocketAddress(ip, port), 10_000)
                return socket
            } catch (e: IOException) {
                socket.close()
                last = e
                Thread.sleep(1_000)
            }
        }
        throw last ?: IOException("could not connect")
    }

    private fun instanceId(dir: Path): String {
        val file = dir.resolve("instance-id")
        if (Files.exists(file)) Files.readString(file).trim().takeIf { it.isNotEmpty() }?.let { return it }
        return UUID.randomUUID().toString().also { Files.writeString(file, "$it\n") }
    }
}
