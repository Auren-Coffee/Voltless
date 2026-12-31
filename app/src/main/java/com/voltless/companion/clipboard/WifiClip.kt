package com.voltless.companion.clipboard

import com.voltless.companion.protocol.Wire
import com.voltless.companion.transfer.DIR_DOWNLOADER
import com.voltless.companion.transfer.DIR_UPLOADER
import com.voltless.companion.transfer.FrameCipher
import com.voltless.companion.transfer.FrameReader
import com.voltless.companion.transfer.FrameWriter
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted clipboard link over Wi-Fi (see docs/WIFI_CLIPBOARD.md). The laptop dials the phone. Inside the encrypted
 * frames travels exactly the same newline JSON as over Bluetooth, so ClipManager treats both links alike.
 */
object WifiClip {
    const val PORT = 51119
    /** The laptop sends an empty line every 20 s; silence for this long means the link is dead. */
    const val SILENCE_TIMEOUT_MS = 65_000
    private val MAGIC = "VCW1".toByteArray()

    class Streams(val input: InputStream, val output: OutputStream)

    /** Phone side of the opening exchange. A fresh session key per connection, so frame nonces never repeat. */
    fun accept(sock: Socket, pairKey: ByteArray): Streams {
        sock.soTimeout = 10_000
        sock.tcpNoDelay = true
        sock.keepAlive = true
        val din = DataInputStream(sock.getInputStream())
        val magic = ByteArray(4).also { din.readFully(it) }
        if (!magic.contentEquals(MAGIC)) throw IOException("not a Voltless clipboard client")
        val clientNonce = ByteArray(16).also { din.readFully(it) }
        val serverNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val out = sock.getOutputStream()
        out.write(serverNonce)
        out.flush()
        val session = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(pairKey, "HmacSHA256"))
            update(clientNonce)
            doFinal(serverNonce)
        }
        val reader = FrameReader(sock.getInputStream(), FrameCipher(session), DIR_UPLOADER)
        val writer = FrameWriter(out, FrameCipher(session), DIR_DOWNLOADER)
        return Streams(PlainInput(reader), PlainOutput(writer))
    }

    private val CONTROL_MAGIC = "VCT1".toByteArray()

    /**
     * Encrypts a Wi-Fi control connection with the pairing key; either side may be the dialer.
     * Mirrors `secure_control` in src/wifi_clip.rs.
     */
    fun control(sock: Socket, pairKey: ByteArray, dialer: Boolean): Streams {
        val oldTimeout = sock.soTimeout
        sock.soTimeout = 4_000
        val din = DataInputStream(sock.getInputStream())
        val out = sock.getOutputStream()
        val mine = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val theirs = ByteArray(16)
        if (dialer) {
            out.write(CONTROL_MAGIC + mine)
            out.flush()
            din.readFully(theirs)
        } else {
            val magic = ByteArray(4).also { din.readFully(it) }
            if (!magic.contentEquals(CONTROL_MAGIC)) throw IOException("laptop is not using encryption; update it")
            din.readFully(theirs)
            out.write(mine)
            out.flush()
        }
        sock.soTimeout = oldTimeout
        val session = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(pairKey, "HmacSHA256"))
            update(CONTROL_MAGIC)
            update(if (dialer) mine else theirs)
            doFinal(if (dialer) theirs else mine)
        }
        val reader = FrameReader(sock.getInputStream(), FrameCipher(session), if (dialer) DIR_DOWNLOADER else DIR_UPLOADER)
        val writer = FrameWriter(out, FrameCipher(session), if (dialer) DIR_UPLOADER else DIR_DOWNLOADER)
        return Streams(PlainInput(reader), PlainOutput(writer))
    }

    private class PlainInput(private val reader: FrameReader) : InputStream() {
        private var buf = ByteArray(0)
        private var pos = 0

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (pos >= buf.size) { buf = reader.read(); pos = 0 }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun read(): Int {
            val one = ByteArray(1)
            read(one, 0, 1)
            return one[0].toInt() and 0xff
        }
    }

    private class PlainOutput(private val writer: FrameWriter) : OutputStream() {
        override fun write(b: ByteArray, off: Int, len: Int) {
            var p = off
            while (p < off + len) {
                val n = minOf(Wire.CHUNK, off + len - p)
                writer.write(b.copyOfRange(p, p + n), n)
                p += n
            }
        }

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    }
}
