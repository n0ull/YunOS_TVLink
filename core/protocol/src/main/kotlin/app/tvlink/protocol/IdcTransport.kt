package app.tvlink.protocol

import java.net.InetSocketAddress
import java.net.Socket

data class IdcDeviceInfo(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val uuid: String = "",
    val os: String = "",
    val osVer: String = "",
    val udpPort: Int = 0,
    val ddhParams: Map<String, ByteArray> = emptyMap(),
    val rcsVersion: Int? = null,
    val connKey: Int = 0,
)

/**
 * Blocking IDC socket owned by whoever holds this transport.
 *
 * The handshake runs with a socket timeout so it cannot block forever; once logged in the
 * timeout is cleared because an idle steady-state link is normal, not a failure.
 */
class IdcTransport(
    private val host: String,
    private val port: Int,
) : AutoCloseable {
    private var socket: Socket? = null

    @Volatile
    var isOpen: Boolean = false
        private set

    fun connectAndLogin(
        timeoutMs: Int,
        loginType: IdcLoginType,
    ): IdcDeviceInfo? {
        try {
            val established = Socket()
            // Publish the socket before connecting so close() from another thread can abort the attempt.
            socket = established
            established.connect(InetSocketAddress(host, port), timeoutMs)
            established.tcpNoDelay = true
            established.soTimeout = timeoutMs
            val output = established.getOutputStream()
            output.write(IdcCodec.encodeLogin(loginType))
            output.flush()
            val info = awaitLoginResponse(timeoutMs) ?: return fail()
            established.soTimeout = 0
            isOpen = true
            return info
        } catch (_: Exception) {
            return fail()
        }
    }

    /** One DETECT login, then immediate close: discovery needs the device info, not a session. */
    fun detect(timeoutMs: Int): IdcDeviceInfo? {
        val info = connectAndLogin(timeoutMs, IdcLoginType.DETECT)
        close()
        return info
    }

    private fun awaitLoginResponse(timeoutMs: Int): IdcDeviceInfo? {
        val established = socket ?: return null
        val reader = IdcCodec.FrameReader(established.getInputStream())
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        var response: LoginResponse? = null
        while (response == null && System.nanoTime() < deadlineNanos) {
            // Frame boundary already proven by the reader; a body that fails to decode leaves
            // response null and the loop reads the next frame, so one garbled packet from the
            // TV does not tear down a healthy handshake. A null frame ends the loop below.
            val frame = reader.readFrame() ?: break
            val isLoginResponse = frame.packetId == IdcConst.ID_LOGIN_RESP
            if (isLoginResponse) {
                response =
                    try {
                        IdcCodec.decodeLoginResponse(frame.body)
                    } catch (_: Exception) {
                        null
                    }
            }
        }
        val loginResponse = response ?: return null
        return IdcDeviceInfo(
            ip = host,
            name = loginResponse.devName,
            model = loginResponse.devModel,
            uuid = loginResponse.devUuid,
            os = loginResponse.devOs,
            osVer = loginResponse.devOsVer,
            udpPort = loginResponse.udpPort,
            ddhParams = loginResponse.ddhParams,
            rcsVersion = loginResponse.ver,
            connKey = loginResponse.connKey,
        )
    }

    private fun fail(): IdcDeviceInfo? {
        close()
        return null
    }

    override fun close() {
        isOpen = false
        val current = socket
        socket = null
        runCatching { current?.close() }
    }
}
