package com.liris.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class ItimoStream(
    private val cameraIp: String = "192.168.10.123",
    private val cameraPort: Int = 8031,
    private val onFrame: (Bitmap) -> Unit
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null

    private val heartbeat: ByteArray = run {
        val hex = "999901000000000000000000000000000000000000000000"
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
        }
    }

    fun start() {
        if (running) return
        running = true
        thread = Thread({
            try {
                val addr = InetAddress.getByName(cameraIp)
                socket = DatagramSocket(0).apply { receiveBufferSize = 1 shl 20 }
                val s = socket!!
                var lastBeat = 0L

                var currentFrame = -1
                var expectedSize = 0
                var fragments = HashMap<Int, ByteArray>()

                val buf = ByteArray(65536)
                val packet = DatagramPacket(buf, buf.size)

                while (running) {
                    val now = System.currentTimeMillis()
                    if (now - lastBeat > 500) {
                        s.send(DatagramPacket(heartbeat, heartbeat.size, addr, cameraPort))
                        lastBeat = now
                    }
                    s.receive(packet)

                    if (packet.length < 24) continue
                    val d = packet.data
                    val type = ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF)
                    val frame = ((d[2].toInt() and 0xFF) shl 8) or (d[3].toInt() and 0xFF)
                    var total = 0L
                    for (i in 7 downTo 4) total = (total shl 8) or (d[i].toLong() and 0xFF)
                    val seq = ((d[12].toInt() and 0xFF) shl 8) or (d[13].toInt() and 0xFF)
                    val len = ((d[14].toInt() and 0xFF) shl 8) or (d[15].toInt() and 0xFF)
                    if (len <= 0 || packet.length < 24 + len) continue

                    if (frame != currentFrame) {
                        currentFrame = frame
                        expectedSize = total.toInt()
                        fragments = HashMap()
                    }
                    fragments[seq] = d.copyOfRange(24, 24 + len)

                    if (type == 0x0266 && fragments.isNotEmpty()) {
                        val ordered = fragments.toSortedMap().values
                        val size = ordered.sumOf { it.size }
                        if (size >= 100 && (expectedSize <= 0 || size == expectedSize)) {
                            val jpeg = ByteArray(size)
                            var p = 0
                            for (f in ordered) { f.copyInto(jpeg, p); p += f.size }
                            if (jpeg.size > 4 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) {
                                val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                                if (bmp != null) onFrame(bmp)
                            }
                        }
                        fragments = HashMap()
                    }
                    if (fragments.size > 64) fragments = HashMap()
                }
            } catch (_: Exception) {
            }
        }, "ItimoStream").apply { start() }
    }

    fun stop() {
        running = false
        socket?.close()
        socket = null
        thread = null
    }
}
