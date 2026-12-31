package com.voltless.companion.bluetooth

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.util.Log
import com.voltless.companion.protocol.ControlMsg
import com.voltless.companion.protocol.ProtocolException
import com.voltless.companion.protocol.Wire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import com.voltless.companion.clipboard.WifiClip
import java.util.concurrent.ConcurrentHashMap

/** The other end of a [ControlChannel], independent of transport. [id] is the Bluetooth address or the persistent device ID. */
interface RemoteDevice {
    val name: String
    val id: String?
    /** "bluetooth" or "wifi" (same labels as the Hello `transports` list). */
    val transport: String
}

class BluetoothRemote(val device: BluetoothDevice) : RemoteDevice {
    @get:android.annotation.SuppressLint("MissingPermission")
    override val name: String get() = runCatching { device.name }.getOrNull() ?: "laptop"
    override val id: String get() = device.address
    override val transport: String get() = "bluetooth"
}

class WifiRemote(override val name: String, override val id: String?) : RemoteDevice {
    override val transport: String get() = "wifi"
}

/**
 * Newline-delimited JSON over one RFCOMM or TCP socket. Long-lived and shared:
 * a reader coroutine routes incoming messages by `session_id` to [session] inboxes
 * or [idle].
 *
 * For Bluetooth, runs an adaptive low-battery heartbeat:
 *  - Base interval 25 s (widens to 40 s / 60 s after misses), jittered +/-25%.
 *  - Requires 2 consecutive missed replies (10 s timeout each) before dropping,
 *    preventing false disconnects from brief A2DP/HFP or combo-chip hiccups.
 *  - Automatically paused while [transferActive] is true so bulk transfers or
 *    inline Bluetooth file chunks never trigger a false timeout.
 *
 * The heartbeat runs over Wi-Fi as well. A write that stays blocked longer than [WRITE_TIMEOUT_MS] closes the link.
 */
class ControlChannel(
    private val input: InputStream,
    private val out: OutputStream,
    @Volatile var remote: RemoteDevice,
    private val closer: () -> Unit,
    private val scope: CoroutineScope,
) : Closeable {
    companion object {
        /** Set by Core so heartbeats pause during active transfers (low battery + zero false drops). */
        @Volatile var transferActive: () -> Boolean = { false }

        fun forBluetooth(socket: BluetoothSocket, device: BluetoothDevice, scope: CoroutineScope) =
            ControlChannel(socket.inputStream, socket.outputStream, BluetoothRemote(device), { socket.close() }, scope)

        /** Blocks for the encryption handshake, so call it on an IO thread. */
        fun forWifi(socket: Socket, remote: RemoteDevice, scope: CoroutineScope, key: ByteArray?, dialer: Boolean): ControlChannel {
            // Never send file keys or hotspot passwords in the clear: without a key, the caller uses Bluetooth.
            if (key == null) throw IOException("no pairing key yet: connect once over Bluetooth")
            runCatching { socket.keepAlive = true }
            runCatching { socket.tcpNoDelay = true }
            val streams = WifiClip.control(socket, key, dialer)
            return ControlChannel(streams.input, streams.output, remote, { socket.close() }, scope)
        }

        private const val WRITE_TIMEOUT_MS = 15_000L

        private const val HEARTBEAT_BASE_MS = 25_000L
        private const val HEARTBEAT_TIMEOUT_MS = 10_000L
        private const val MAX_CONSECUTIVE_MISSES = 2

        private fun heartbeatIntervalMs(misses: Int): Long = when (misses) {
            0 -> HEARTBEAT_BASE_MS
            1 -> 40_000L
            else -> 60_000L
        }

        /** +/-25% random jitter, same spread as Rust's `bluetooth::jittered`. */
        private fun jitteredMs(baseMs: Long): Long {
            val spread = baseMs / 4
            return baseMs + kotlin.random.Random.nextLong(-spread, spread + 1)
        }
    }

    private val general = Channel<ControlMsg>(Channel.UNLIMITED)
    private val routes = ConcurrentHashMap<String, Channel<ControlMsg>>()
    @Volatile var isClosed = false
        private set

    /** A stream of messages with a receive timeout. Closing a session inbox unregisters its route. */
    inner class Inbox internal constructor(private val queue: Channel<ControlMsg>, private val routeKey: String?) : Closeable {
        /** Next message, or throws IOException if the channel closed / [timeoutMs] elapsed. */
        suspend fun recv(timeoutMs: Long = Long.MAX_VALUE): ControlMsg {
            val r = withTimeoutOrNull(timeoutMs) { queue.receiveCatching() }
                ?: throw IOException("Timed out waiting for the laptop")
            return r.getOrNull() ?: throw IOException("Control channel closed")
        }

        /** Next message, or null if [timeoutMs] elapsed; throws IOException only if the channel closed. */
        suspend fun recvOrNull(timeoutMs: Long): ControlMsg? {
            var timedOut = true
            val r = withTimeoutOrNull(timeoutMs) { queue.receiveCatching().also { timedOut = false } }
            if (timedOut) return null
            return r?.getOrNull() ?: throw IOException("Control channel closed")
        }

        override fun close() {
            if (routeKey != null) routes.remove(routeKey)
        }
    }

    /** Messages that belong to no registered session. */
    val idle = Inbox(general, null)

    /** Registers [id]; from now on messages with this session id are delivered only to the returned inbox. */
    fun session(id: String): Inbox {
        val q = Channel<ControlMsg>(Channel.UNLIMITED)
        routes[id] = q
        return Inbox(q, id)
    }

    init {
        scope.launch(Dispatchers.IO) { readLoop() }
        // Both transports: a Wi-Fi peer that slept or roamed leaves a socket that looks open. The laptop answers
        // Ping on either.
        scope.launch(Dispatchers.IO) { heartbeatLoop() }
    }

    /** Last time we saw proof of life: any received message (Pong, Ping, chunks, offers). */
    @Volatile private var lastActivity: Long = System.currentTimeMillis()
    @Volatile private var misses: Int = 0

    private suspend fun heartbeatLoop() {
        while (!isClosed) {
            kotlinx.coroutines.delay(jitteredMs(heartbeatIntervalMs(misses)))
            if (isClosed) return

            // Do not probe while a file transfer is active; the transfer itself watches the link.
            if (transferActive()) {
                misses = 0
                continue
            }

            // If we received anything recently, skip sending a redundant Ping (saves battery).
            val quietFor = System.currentTimeMillis() - lastActivity
            if (quietFor < heartbeatIntervalMs(misses) / 2) {
                misses = 0
                continue
            }

            val sentAt = System.currentTimeMillis()
            val sent = runCatching { send(ControlMsg.Ping(Wire.HEARTBEAT_SESSION)) }.isSuccess
            if (!sent) {
                Log.w("Voltless", "Link heartbeat: write failed, closing dead link")
                close()
                return
            }

            kotlinx.coroutines.delay(HEARTBEAT_TIMEOUT_MS)
            if (isClosed) return
            if (transferActive()) {
                misses = 0
                continue
            }

            if (lastActivity >= sentAt) {
                misses = 0
            } else {
                misses++
                Log.w("Voltless", "Link heartbeat miss $misses/$MAX_CONSECUTIVE_MISSES")
                if (misses >= MAX_CONSECUTIVE_MISSES) {
                    Log.w("Voltless", "Link heartbeat: no reply after $misses misses, closing dead link")
                    close()
                    return
                }
            }
        }
    }

    private fun dispatch(msg: ControlMsg) {
        lastActivity = System.currentTimeMillis()
        misses = 0
        when (msg) {
            is ControlMsg.Ping -> {
                scope.launch(Dispatchers.IO) { runCatching { send(ControlMsg.Pong(msg.sessionId)) } }
                return
            }
            is ControlMsg.Pong -> return
            else -> {}
        }
        val q = routes[msg.sessionId]
        if (q != null) q.trySend(msg) else general.trySend(msg)
    }

    private fun readLoop() {
        var garbage = 0
        try {
            val line = ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            while (true) {
                val n = input.read(tmp)
                if (n < 0) break
                for (i in 0 until n) {
                    val b = tmp[i]
                    if (b == '\n'.code.toByte()) {
                        if (line.size() > 0) {
                            val text = line.toString(Charsets.UTF_8.name())
                            line.reset()
                            try { dispatch(ControlMsg.parse(text)); garbage = 0 }
                            catch (e: ProtocolException) {
                                Log.w("Voltless", "ignored control line: ${e.message}")
                                if (!text.trimStart().startsWith("{") && ++garbage >= 2) throw IOException("not a Voltless channel")
                            }
                        }
                    } else {
                        line.write(b.toInt())
                        if (line.size() > Wire.MAX_LINE) throw IOException("control line too long")
                    }
                }
            }
        } catch (_: IOException) {
        } finally {
            general.close()
            routes.values.forEach { it.close() }
            close()
        }
    }

    suspend fun send(msg: ControlMsg) = withContext(Dispatchers.IO) {
        if (isClosed) throw IOException("Control channel closed")
        val bytes = (msg.toLine() + "\n").toByteArray(Charsets.UTF_8)
        // A blocking socket write cannot be interrupted; closing the socket is what frees it.
        val watchdog = scope.launch {
            kotlinx.coroutines.delay(WRITE_TIMEOUT_MS)
            Log.w("Voltless", "control write stalled, closing the link")
            close()
        }
        try {
            synchronized(out) { out.write(bytes); out.flush() }
        } catch (e: IOException) {
            close()
            throw e
        } finally {
            watchdog.cancel()
        }
    }

    override fun close() {
        isClosed = true
        runCatching { closer() }
    }
}
