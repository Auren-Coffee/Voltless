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
 * Newline-delimited JSON over one RFCOMM socket. The channel is long-lived and shared: a reader coroutine routes every
 * incoming message by `session_id`. A transfer registers its session with [session] and then sees only its own
 * messages; everything else (new offers from the laptop, stray late messages) lands in [idle], which the engine's
 * idle loop consumes. This lets an outgoing transfer and the idle listener use the same socket without stealing
 * each other's messages.
 *
 * The channel is transport-agnostic: it only needs an input/output stream pair, a [RemoteDevice] description and a way
 * to close the underlying socket. Use [forBluetooth] / [forWifi] to build one.
 */
class ControlChannel(
    private val input: InputStream,
    private val out: OutputStream,
    @Volatile var remote: RemoteDevice,
    private val closer: () -> Unit,
    private val scope: CoroutineScope,
) : Closeable {
    companion object {
        fun forBluetooth(socket: BluetoothSocket, device: BluetoothDevice, scope: CoroutineScope) =
            ControlChannel(socket.inputStream, socket.outputStream, BluetoothRemote(device), { socket.close() }, scope)

        fun forWifi(socket: Socket, remote: RemoteDevice, scope: CoroutineScope) =
            ControlChannel(socket.getInputStream(), socket.getOutputStream(), remote, { socket.close() }, scope)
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
        // Bluetooth-only: see ControlMsg.Ping's doc comment (mirrors
        // protocol.rs) for why a plain socket read/write isn't enough to
        // notice a dead RFCOMM link on an MT7921-class combo chip.
        if (remote.transport == "bluetooth") scope.launch(Dispatchers.IO) { heartbeatLoop() }
    }

    /** Last time we saw proof of life: any received message (a Pong included). */
    @Volatile private var lastActivity: Long = System.currentTimeMillis()

    private suspend fun heartbeatLoop() {
        while (!isClosed) {
            kotlinx.coroutines.delay(HEARTBEAT_INTERVAL_MS)
            if (isClosed) return
            val sentAt = System.currentTimeMillis()
            val sent = runCatching { send(ControlMsg.Ping(Wire.HEARTBEAT_SESSION)) }.isSuccess
            if (!sent) {
                Log.w("Voltless", "Bluetooth heartbeat: write failed, closing the dead link")
                close()
                return
            }
            kotlinx.coroutines.delay(HEARTBEAT_TIMEOUT_MS)
            if (isClosed) return
            if (lastActivity < sentAt) {
                Log.w("Voltless", "Bluetooth heartbeat: no reply in time, closing the dead link")
                close()
                return
            }
        }
    }

    private fun dispatch(msg: ControlMsg) {
        lastActivity = System.currentTimeMillis()
        when (msg) {
            // Answer the laptop's heartbeat right away; never route it anywhere else.
            is ControlMsg.Ping -> {
                scope.launch(Dispatchers.IO) { runCatching { send(ControlMsg.Pong(msg.sessionId)) } }
                return
            }
            // Reply to our own heartbeat Ping: lastActivity is already bumped above.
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
                                // Not JSON at all twice in a row: some other service is on this channel.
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
        val bytes = (msg.toLine() + "\n").toByteArray(Charsets.UTF_8)
        synchronized(out) { out.write(bytes); out.flush() }
    }

    override fun close() {
        isClosed = true
        runCatching { closer() }
    }

    private companion object {
        /** Matches Linux's `BT_HEARTBEAT_INTERVAL` / `BT_HEARTBEAT_TIMEOUT` in controller.rs. */
        const val HEARTBEAT_INTERVAL_MS = 8_000L
        const val HEARTBEAT_TIMEOUT_MS = 6_000L
    }
}
