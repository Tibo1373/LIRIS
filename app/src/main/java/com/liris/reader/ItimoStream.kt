package com.liris.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Réception du flux vidéo d'un otoscope Wi-Fi de la famille iTiMO
 * (SSID `iTiMO-XXXXXX` / `jetion_XXXX`).
 *
 * Protocole rétro-ingénieré (voir le projet open source Endoscope-Hacking) :
 *  - l'otoscope envoie des fragments JPEG/MJPEG en UDP sur le port 8031 de son réseau,
 *    à environ 17 images/s, vers l'adresse 192.168.10.123 (depuis la tablette) ;
 *  - chaque datagramme commence par un en-tête de 24 octets :
 *      0-1   type de fragment : 0x0166 premier, 0x0366 milieu, 0x0266 dernier
 *      2-3   compteur d'image
 *      4-7   taille totale annoncée du JPEG
 *      12-13 numéro de fragment (à partir de 0)
 *      14-15 taille du fragment
 *  - un « heartbeat » de 23 octets doit être renvoyé toutes les ~0,5 s
 *    pour que la caméra continue d'émettre.
 */
class ItimoStream(
    private val cameraIp: String = "192.168.10.123",
    private val cameraPort: Int = 8031,
    private val onFrame: (Bitmap) -> Unit
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null

    /** Appelé la première fois qu'un datagramme arrive (pour afficher « signal reçu »). */
    @Volatile var onFirstData: (() -> Unit)? = null

    // Battement de cœur : 99 99 01 00 suivi de zéros (23 octets au total)
    private val heartbeat: ByteArray = run {
        val hex = "999901000000000000000000000000000000000000000000"
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte()
        }
    }

    /** Démarre la réception. Appeler après connexion au Wi-Fi de l'otoscope. */
    fun start() {
        if (running) return
        running = true
        thread = Thread({
            try {
                val addr = InetAddress.getByName(cameraIp)
                socket = DatagramSocket(0).apply { receiveBufferSize = 1 shl 20 }
                val s = socket!!
                var lastBeat = 0L
                var gotData = false

                // État de réassemblage (tolérant aux deux ordres d'octets)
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

                    if (!gotData) {
                        gotData = true
                        onFirstData?.invoke()
                    }

                    if (packet.length < 24) continue
                    val d = packet.data

                    // Champs lus indifféremment en gros- ou petit-boutiste,
                    // on retient la valeur plausible pour chaque champ.
                    fun be16(a: Int) = ((d[a].toInt() and 0xFF) shl 8) or (d[a + 1].toInt() and 0xFF)
                    fun le16(a: Int) = ((d[a + 1].toInt() and 0xFF) shl 8) or (d[a].toInt() and 0xFF)
                    fun le32(a: Int): Int {
                        var v = 0L
                        for (i in a + 3 downTo a) v = (v shl 8) or (d[i].toLong() and 0xFF)
                        return v.toInt()
                    }

                    val frame = be16(2).takeIf { it < 65536 } ?: le16(2)
                    val totalA = le32(4)          // taille annoncée (petit-boutiste)
                    val seqA = le16(12)
                    val lenA = le16(14)
                    val totalB = le32(6)          // variante si l'en-tête est décalé
                    val seqB = be16(12)
                    val lenB = be16(14)

                    // Choix du jeu de valeurs plausible : len doit correspondre à la taille du datagramme
                    val (total, seq, len) = if (lenA in 1..(packet.length - 24)) Triple(totalA, seqA, lenA)
                                            else Triple(totalB, seqB, lenB)
                    if (len <= 0 || packet.length < 24 + len) continue

                    if (frame != currentFrame) {
                        currentFrame = frame
                        expectedSize = total
                        fragments = HashMap()
                    }
                    fragments[seq] = d.copyOfRange(24, 24 + len)

                    // Dès que la taille accumulée atteint la taille annoncée, on tente l'image
                    val accumulated = fragments.values.sumOf { it.size }
                    val complete = (expectedSize in 100..2_000_000 && accumulated >= expectedSize) ||
                                   (expectedSize <= 0 && accumulated > 1000)
                    if (complete && fragments.isNotEmpty()) {
                        val ordered = fragments.toSortedMap().values
                        val size = ordered.sumOf { it.size }
                        if (size >= 100) {
                            val jpeg = ByteArray(size)
                            var p = 0
                            for (f in ordered) { f.copyInto(jpeg, p); p += f.size }
                            // JPEG valide ? commence par FFD8
                            if (jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) {
                                val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                                if (bmp != null) onFrame(bmp)
                            }
                        }
                        fragments = HashMap()
                    }
                    // Purge des images inachevées trop anciennes
                    if (fragments.size > 64) fragments = HashMap()
                }
            } catch (_: Exception) {
                // Socket fermé à l'arrêt, ou caméra hors réseau : on s'arrête simplement.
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
