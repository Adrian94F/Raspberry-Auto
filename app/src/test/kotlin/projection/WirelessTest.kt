package projection

import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import net.prototux.aare.aap.wireless.JoinResult
import net.prototux.aare.aap.wireless.WifiCredentials
import net.prototux.aare.aap.wireless.WifiSecurity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class WirelessTest {
    private fun credentials(security: WifiSecurity, bssid: String? = "AA:BB:CC:DD:EE:FF") =
        WifiCredentials("Kia AA", "s3cret pass", bssid, security, 8, 0)

    @get:Rule val temp = TemporaryFolder()

    private fun tempDir(): Path = temp.newFolder().toPath()

    @Test fun parsesConfig() {
        val config = WirelessConfig.parse(
            """
            # car to connect to
            CAR_BT_NAME="Kia Rio = 2021"
            CAR_BT_ADDRESS=
            PHONE_NAME='Pi phone'
            VIDEO_RESOLUTION=800x480
            BT_DISCOVERABLE=auto
            """.trimIndent().replace("\n", "\r\n"),
        )
        assertEquals("Kia Rio = 2021", config.carName)
        assertNull(config.carAddress)
        assertEquals("Pi phone", config.phoneName)
        assertEquals(VideoCodecResolutionType.VIDEO_800x480, config.resolution)
        assertEquals("wlan0", config.wifiInterface)
        assertEquals(Path.of("/var/lib/aascreen"), config.stateDir)
    }

    @Test fun acceptsTheShippedConfigTemplate() {
        val template = Files.readString(Path.of("../deploy/aascreen.conf"))
        assertThrows(IllegalArgumentException::class.java) { WirelessConfig.parse(template) }
        val config = WirelessConfig.parse(template.replace("CAR_BT_NAME=\"\"", "CAR_BT_NAME=\"Kia Rio\""))
        assertEquals("Kia Rio", config.carName)
        assertEquals(Path.of("/opt/aascreen/bin/aascreen-bt"), config.btHelper)
    }

    @Test fun rejectsInvalidConfig() {
        for (text in listOf("", "CAR_BT_NAME=\"\"", "CAR_BT_NAME=x\nCAR_NAME=y", "CAR_BT_NAME=x\nCAR_BT_NAME=y",
                "CAR_BT_ADDRESS=AA:BB", "CAR_BT_NAME=x\nVIDEO_RESOLUTION=640x480", "CAR_BT_NAME=x\nWIFI_INTERFACE=wlan0;reboot",
                "CAR_BT_NAME", "CAR_BT_NAME=x\nLOG_FILE=aascreen.log")) {
            assertThrows(text, IllegalArgumentException::class.java) { WirelessConfig.parse(text) }
        }
    }

    @Test fun picksVideoConfigurationByResolution() {
        val offered = listOf(VideoCodecResolutionType.VIDEO_800x480, VideoCodecResolutionType.VIDEO_1280x720)
        assertEquals(1, chooseVideoConfiguration(offered, listOf(0), VideoCodecResolutionType.VIDEO_1280x720))
        assertEquals(0, chooseVideoConfiguration(offered, listOf(0), VideoCodecResolutionType.VIDEO_1920x1080))
        assertEquals(1, chooseVideoConfiguration(offered, listOf(1), null))
    }

    @Test fun keepsPinsAcrossInstances() {
        val file = tempDir().resolve("pins")
        FilePinStore(file).add("AA:BB:CC:DD:EE:FF", "abc")
        FilePinStore(file).add("AA:BB:CC:DD:EE:FF", "def")
        assertEquals(setOf("abc", "def"), FilePinStore(file).get("AA:BB:CC:DD:EE:FF"))
        assertEquals(emptySet<String>(), FilePinStore(file).get("other"))
    }

    @Test fun createsWifiProfilesWithoutThePassword() {
        val wpa3 = CarWifi.addCommand("wlan1", credentials(WifiSecurity.WPA3_PERSONAL))!!
        assertFalse(wpa3.any { "s3cret" in it })
        assertEquals("sae", wpa3[wpa3.indexOf("802-11-wireless-security.key-mgmt") + 1])
        assertEquals("AA:BB:CC:DD:EE:FF", wpa3[wpa3.indexOf("802-11-wireless.bssid") + 1])
        assertEquals("wlan1", wpa3[wpa3.indexOf("ifname") + 1])
        val open = CarWifi.addCommand("wlan0", credentials(WifiSecurity.OPEN, bssid = null))!!
        assertFalse(open.any { it.startsWith("802-11-wireless-security") || it == "802-11-wireless.bssid" })
        assertNull(CarWifi.addCommand("wlan0", credentials(WifiSecurity.UNSUPPORTED)))
    }

    @Test fun joinsWifiWithTemporaryPasswordFile() {
        val dir = tempDir()
        val commands = mutableListOf<List<String>>()
        var secret: String? = null
        val wifi = CarWifi("wlan0", dir) { command ->
            commands += command
            val file = command.indexOf("passwd-file").takeIf { it >= 0 }?.let { Path.of(command[it + 1]) }
            if (file != null) secret = Files.readString(file)
            CarWifi.CommandResult(0, if ("show" in command) "192.168.50.7/24 | 10.0.0.2/8\n192.168.50.1" else "")
        }
        val joined = wifi.join(credentials(WifiSecurity.WPA2_PERSONAL)) as JoinResult.Joined
        assertEquals("192.168.50.7", joined.localAddress)
        assertEquals("192.168.50.1", joined.gateway)
        assertEquals("802-11-wireless-security.psk:s3cret pass\n", secret)
        assertFalse(commands.flatten().any { "s3cret" in it })
        Files.list(dir).use { assertEquals(0L, it.count()) }
    }

    @Test fun reportsWifiFailure() {
        val wifi = CarWifi("wlan0", tempDir()) { command -> CarWifi.CommandResult(if ("up" in command) 4 else 0, "no network") }
        assertTrue(wifi.join(credentials(WifiSecurity.WPA2_PERSONAL)) is JoinResult.Failed)
    }

    @Test fun findsTheCarInScanResults() {
        val output = """
            HomeWifi:11\:22\:33\:44\:55\:66:2437 MHz:80
            :AA\:BB\:CC\:DD\:EE\:FF:5180 MHz:65
            Kia AA:01\:02\:03\:04\:05\:06:5745 MHz:40
        """.trimIndent()
        assertEquals(
            listOf("ssid=\"\" bssid=AA:BB:CC:DD:EE:FF 5180 MHz signal 65", "ssid=\"Kia AA\" bssid=01:02:03:04:05:06 5745 MHz signal 40"),
            CarWifi.scanMatches(output, credentials(WifiSecurity.WPA2_PERSONAL, bssid = "aa:bb:cc:dd:ee:ff")),
        )
        assertEquals(emptyList<String>(), CarWifi.scanMatches(output, WifiCredentials("Other", "", null, WifiSecurity.OPEN, 1, null)))
    }

    @Test fun parsesHelperStatusLine() {
        assertEquals("AA:BB:CC:DD:EE:FF" to "B8:27:EB:00:11:22", BluetoothLink.connectedLine("CONNECTED aa:bb:cc:dd:ee:ff B8:27:EB:00:11:22"))
        assertNull(BluetoothLink.connectedLine("Scanning for Kia"))
        assertNull(BluetoothLink.connectedLine("CONNECTED AA:BB B8:27:EB:00:11:22"))
    }

    @Test fun wirelessOptionStandsAlone() {
        assertEquals(Path.of("/etc/aascreen/aascreen.conf"), parseOptions(arrayOf("--wireless", "/etc/aascreen/aascreen.conf")).wireless)
        assertThrows(IllegalArgumentException::class.java) { parseOptions(arrayOf("--wireless", "a.conf", "--port", "5277")) }
    }

    @Test fun generatesPhoneIdentityOnce() {
        val dir = tempDir()
        val first = Credentials.phoneIdentity(dir)
        assertEquals(first.certificate, Credentials.phoneIdentity(dir).certificate)
    }

    @Test fun logsWholeTimestampedLines() {
        val file = java.io.ByteArrayOutputStream()
        val log = LogFile(file) { java.time.ZonedDateTime.parse("2026-12-30T00:31:02.123456+01:00") }
        val console = java.io.ByteArrayOutputStream()
        val out = java.io.PrintStream(TeeStream(console, log, ""), true, Charsets.UTF_8)
        out.print("Session ")
        out.print("RUNNING\r\nłódź\npartial")
        out.flush()
        TeeStream(console, log, "stderr: ").write("Error: x\n".toByteArray())
        assertEquals(
            "2026-12-30T00:31:02.123+01:00 Session RUNNING\n2026-12-30T00:31:02.123+01:00 łódź\n" +
                "2026-12-30T00:31:02.123+01:00 stderr: Error: x\n",
            file.toString(Charsets.UTF_8),
        )
        assertEquals("Session RUNNING\r\nłódź\npartialError: x\n", console.toString(Charsets.UTF_8))
    }

    @Test fun readsLogFileSetting() {
        assertNull(WirelessConfig.parse("CAR_BT_NAME=x\nLOG_FILE=\"\"").logFile)
        assertEquals(Path.of("/var/log/aascreen/aascreen.log"), WirelessConfig.parse("CAR_BT_NAME=x\nLOG_FILE=/var/log/aascreen/aascreen.log").logFile)
    }

    @Test fun readsOledSettings() {
        WirelessConfig.parse("CAR_BT_NAME=x").let { assertEquals(1, it.oledBus); assertEquals(0x3C, it.oledAddress) }
        assertNull(WirelessConfig.parse("CAR_BT_NAME=x\nOLED_I2C_BUS=off").oledBus)
        assertEquals(0x3D, WirelessConfig.parse("CAR_BT_NAME=x\nOLED_I2C_ADDRESS=0x3d").oledAddress)
        for (bad in listOf("OLED_I2C_BUS=one", "OLED_I2C_ADDRESS=0x80", "OLED_I2C_ADDRESS=3C")) {
            assertThrows(bad, IllegalArgumentException::class.java) { WirelessConfig.parse("CAR_BT_NAME=x\n$bad") }
        }
    }

    @Test fun mapsBluetoothHelperLinesToDisplayStatus() {
        assertEquals("Car not found", BluetoothLink.displayStatus("Car \"Kia\" not found"))
        assertEquals("Pairing: confirm the code on the car", BluetoothLink.displayStatus("Pairing with Kia (AA:BB:CC:DD:EE:FF); confirm the code on the car"))
        assertNull(BluetoothLink.displayStatus("Adapter: Powered yes"))
    }

    @Test fun rendersOledText() {
        assertEquals("Lodz Zolc?", Oled.ascii("Łódź Żółć→"))
        assertEquals(listOf("Waiting", "for the", "car", "ABCDEFGHIJ", "KL"), Oled.wrap("Waiting  for the car ABCDEFGHIJKL", 10))
        val frame = Oled.render("A", "!")
        assertEquals(0xFF xor 0x7E, frame[1].toInt() and 0xFF)
        assertEquals(0xFF, frame[127].toInt() and 0xFF)
        assertEquals(0x5F, frame[2 * Oled.WIDTH + 3].toInt())
        assertEquals(0, frame[Oled.WIDTH + 3].toInt())
        val command = Oled.command(1, 0x3C, frame)
        assertEquals(listOf("i2ctransfer", "-y", "1"), command.take(3))
        assertEquals(listOf("w1025@0x3c", "0x40"), command.subList(command.indexOf("w1025@0x3c"), command.indexOf("w1025@0x3c") + 2))
        assertEquals(listOf("w2@0x3c", "0x00", "0xaf"), command.takeLast(3))
    }

    @Test fun oledIsOptional() {
        fun waitFor(condition: () -> Boolean) {
            val end = System.currentTimeMillis() + 5_000
            while (!condition() && System.currentTimeMillis() < end) Thread.sleep(10)
            assertTrue(condition())
        }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val connected = java.util.concurrent.atomic.AtomicBoolean(false)
        val oled = Oled(1, 0x3C, run = {
            calls.incrementAndGet()
            if (connected.get()) CarWifi.CommandResult(0, "") else CarWifi.CommandResult(1, "Error: Remote I/O error")
        }, busExists = { true }, refreshMs = 20)
        oled.start()
        oled.show("Bluetooth", "Connecting")
        waitFor { calls.get() >= 2 }
        connected.set(true)
        val before = calls.get()
        waitFor { calls.get() > before + 1 }
        oled.finish("AAscreen", "Stopped")

        val missingTool = java.util.concurrent.atomic.AtomicInteger()
        val noTool = Oled(1, 0x3C, run = { missingTool.incrementAndGet(); throw java.io.IOException("No such file") }, busExists = { true }, refreshMs = 20)
        noTool.start()
        noTool.show("Bluetooth", "Connecting")
        waitFor { missingTool.get() == 1 }
        Thread.sleep(100)
        assertEquals(1, missingTool.get())

        val noBus = Oled(1, 0x3C, run = { fail("no bus, no i2ctransfer"); CarWifi.CommandResult(0, "") }, busExists = { false }, refreshMs = 20)
        noBus.start()
        noBus.show("Bluetooth", "Connecting")
        Thread.sleep(100)
        noBus.finish("AAscreen", "Stopped")
    }
}
