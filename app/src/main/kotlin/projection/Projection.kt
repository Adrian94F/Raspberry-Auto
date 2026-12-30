package projection

import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.sensorsource.message.SensorBatchOuterClass.SensorBatch
import aap_protobuf.shared.MessageStatusOuterClass.MessageStatus
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.ServiceChannel
import net.prototux.aare.aap.SessionOptions
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.channels.BluetoothChannel
import net.prototux.aare.aap.channels.InputChannel
import net.prototux.aare.aap.channels.SensorChannel
import net.prototux.aare.aap.channels.VideoChannel
import net.prototux.aare.aap.channels.WifiProjectionChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The configuration index to stream: the one with [wanted] resolution, else the head unit's
 * preference. A stream whose resolution differs from the chosen configuration will not display.
 */
fun chooseVideoConfiguration(offered: List<VideoCodecResolutionType>, preferred: List<Int>, wanted: VideoCodecResolutionType?): Int {
    val fallback = preferred.firstOrNull() ?: 0
    if (wanted == null) return fallback
    val index = offered.indexOf(wanted)
    if (index >= 0) return index
    println("Warning: head unit offers $offered, not $wanted; the video will not match")
    return fallback
}

/** One phone-side AAP session that loops a pre-encoded H.264 stream while the projection has focus. */
class Projection(
    transport: Transport,
    identity: PhoneIdentity,
    phone: PhoneDescription,
    options: SessionOptions,
    private val units: AnnexB.Units,
    private val resolution: VideoCodecResolutionType? = null,
    /** Also open the services a real head unit expects (sensors, Bluetooth, Wi-Fi projection). */
    private val car: CarServices? = null,
    private val onClosed: () -> Unit = {},
    private val onRunning: () -> Unit = {},
) {
    class CarServices(val phoneBluetoothAddress: String?)

    private val done = CountDownLatch(1)
    private val focused = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    @Volatile private var video: VideoChannel? = null
    @Volatile private var bluetooth: BluetoothChannel? = null

    private val callbacks = object : AapSession.Callbacks {
        override fun onServiceDiscovery(session: AapSession, response: ServiceDiscoveryResponse): List<ServiceChannel> =
            response.channelsList.mapNotNull { service ->
                when {
                    service.hasMediaSinkService() && service.mediaSinkService.videoConfigsCount > 0 ->
                        VideoChannel(service, object : VideoChannel.Listener {
                            override fun chooseConfiguration(configs: List<VideoConfiguration>, preferred: List<Int>) =
                                chooseVideoConfiguration(configs.map { it.codecResolution }, preferred, resolution)
                            override fun onVideoStart(index: Int, config: VideoConfiguration) {
                                video?.sendCodecConfig(units.config, 0, units.config.size)
                            }
                            override fun onVideoFocus(projected: Boolean) {
                                focused.set(projected)
                                println("Video focus: ${if (projected) "PROJECTED" else "NATIVE"}")
                            }
                            override fun onKeyFrameNeeded() { println("Video key frame requested") }
                        }).also { video = it }
                    service.hasInputSourceService() -> InputChannel(service, object : InputChannel.Listener {
                        override fun onInput(report: InputReport) { println("Input: ${report.toString().replace('\n', ' ')}") }
                    })
                    car != null && service.hasSensorSourceService() -> SensorChannel(service, object : SensorChannel.Listener {
                        override fun onSensors(batch: SensorBatch) = Unit
                    })
                    car != null && service.hasBluetoothService() -> BluetoothChannel(service, car.phoneBluetoothAddress, object : BluetoothChannel.Listener {
                        override fun onPairingResponse(alreadyPaired: Boolean, ok: Boolean) {
                            println("Bluetooth pairing response: ok=$ok alreadyPaired=$alreadyPaired")
                        }
                        override fun onAuthenticationData(authData: String) {
                            // The BlueZ agent already confirms pairing with the configured car only.
                            println("Head unit Bluetooth passkey: $authData")
                            bluetooth?.sendAuthenticationResult(MessageStatus.STATUS_SUCCESS)
                        }
                    }).also { bluetooth = it }
                    car != null && service.hasWifiProjectionService() -> WifiProjectionChannel(service)
                    else -> null
                }
            }
        override fun onRunning(session: AapSession) {
            println("Session RUNNING")
            onRunning()
        }
        override fun onClosed(session: AapSession, reason: String, error: Throwable?) {
            println("Session closed: $reason${error?.let { ": ${it.message}" } ?: ""}")
            closed.set(true)
            done.countDown()
            onClosed()
        }
    }

    val session = AapSession(transport, identity, phone, callbacks, options = options)

    private val worker = Thread({
        var index = 0
        var active = false
        val start = System.nanoTime()
        while (!closed.get()) {
            if (focused.get() && video != null) {
                if (!active) {
                    index = 0
                    video?.sendCodecConfig(units.config, 0, units.config.size)
                    active = true
                }
                val frame = units.frames[index++ % units.frames.size]
                val buffer = ByteArray(frame.data.size + 10)
                frame.data.copyInto(buffer, 10)
                video?.sendFrame(buffer, 10, frame.data.size, (System.nanoTime() - start) / 1000, frame.key) {}
                Thread.sleep(33)
            } else { active = false; Thread.sleep(20) }
        }
    }, "video-source").apply { isDaemon = true }

    fun start() {
        session.start()
        worker.start()
    }

    fun stop() = session.stop()

    /** Waits for the session to close; false if it is still open after [timeoutMs]. */
    fun await(timeoutMs: Long = Long.MAX_VALUE): Boolean {
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) return false
        worker.join(1_000)
        return true
    }
}
