package com.meshcentral.agent

import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

// MARK: - Picture Timing
// Android allows one picture a second on Android 11, and about three a second after that.
internal fun screenshotIntervalMs(sdk: Int): Long = if (sdk <= 30) 1_010L else 345L

// How long to wait before the next picture.
internal fun nextPictureDelay(lastStartedAt: Long, now: Long, interval: Long): Long =
    (lastStartedAt + interval - now).coerceIn(0L, interval)

// MARK: - Picture Quality
// Lower quality for when the connection can't keep up.
internal fun draftQuality(quality: Int): Int = (quality * 6 / 10).coerceAtLeast(10).coerceAtMost(quality)

// MARK: - Send Buffer
// Keep little data waiting to be sent, or the operator would see old pictures.
internal object ScreenSocketFactory : SocketFactory() {
    private const val SEND_BUFFER_BYTES = 128 * 1024
    private fun Socket.tuned() = apply { sendBufferSize = SEND_BUFFER_BYTES }

    override fun createSocket(): Socket = Socket().tuned()
    override fun createSocket(host: String, port: Int): Socket = Socket(host, port).tuned()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        Socket(host, port, localHost, localPort).tuned()
    override fun createSocket(host: InetAddress, port: Int): Socket = Socket(host, port).tuned()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        Socket(address, port, localAddress, localPort).tuned()
}
