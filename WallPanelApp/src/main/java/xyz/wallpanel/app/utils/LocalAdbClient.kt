package xyz.wallpanel.app.utils

import timber.log.Timber
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal on-device ADB protocol client that talks to this device's own adbd on
 * 127.0.0.1:[port] (enabled via persist.adb.tcp.port - see tools/root-provisioning). adbd always
 * executes shell commands as uid 2000 (shell)/gid 2000, no matter which local process opened the
 * connection - unlike the app's own per-app uid, uid 2000 IS allowed to exec /system/bin/run-as
 * (mode 750 root:shell), which is how this device was rooted (see RootHelper), and is also the
 * uid needed to re-run the root exploit itself after a reboot (the patch lives in page cache and
 * does not survive one - see RootHelper.selfRoot). So instead of the app execing things itself
 * (blocked by DAC: the app's own uid can't open run-as, and there's no setuid-helper workaround
 * either, since /system is the only non-nosuid mount and it's read-only/un-remountable even as
 * root), it asks its own adbd to do it, exactly as an external `adb shell` would.
 *
 * Needs ro.adb.secure=0 (confirmed on this device - adbd accepts connections with no RSA key
 * pairing) and persist.adb.tcp.port set (this is a real persisted system property - unlike the
 * run-as patch, it DOES survive a reboot on its own), otherwise there is nothing to connect to.
 *
 * Caveat: this device's adbd appears to only service one active TCP client at a time - while a PC
 * is also connected to the same adbd (e.g. for maintenance), these calls can time out.
 *
 * This only ever sends short text commands, deliberately: this adbd's "sync:" service (file push)
 * reliably fails over loopback, and its "shell:" service allocates a pty, which echoes and mangles
 * binary data written as stdin (control bytes like 0x04 get read as EOF, etc.) - confirmed on
 * device. So RootHelper never streams exploit bytes through here; it writes them to a path the app
 * can reach directly (its external files dir) and only asks adbd to `cp` and run them.
 */
object LocalAdbClient {

    private const val A_CNXN = 0x4e584e43
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_CLSE = 0x45534c43
    private const val A_WRTE = 0x45545257
    private const val A_VERSION = 0x01000000
    private const val MAX_PAYLOAD = 256 * 1024

    private class Message(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    /** One opened adb service stream. Not thread-safe; use from a single thread and [close] it. */
    private class AdbStream(
        private val socket: Socket,
        private val out: DataOutputStream,
        private val input: DataInputStream,
        private val localId: Int,
        private val remoteId: Int
    ) : Closeable {
        private var pending = ByteArray(0)
        private var pendingOffset = 0
        private var peerClosed = false

        /** Writes [data] and waits for the peer's flow-control ack before returning. */
        fun write(data: ByteArray) {
            if (data.isEmpty()) return
            writeMessage(out, A_WRTE, localId, remoteId, data)
            while (true) {
                val msg = readMessage(input) ?: throw IOException("connection closed waiting for write ack")
                when (msg.command) {
                    A_OKAY -> return
                    A_WRTE -> {
                        buffer(msg.data)
                        writeMessage(out, A_OKAY, localId, remoteId, ByteArray(0))
                    }
                    A_CLSE -> {
                        peerClosed = true
                        return
                    }
                    else -> { /* ignore */ }
                }
            }
        }

        /** Reads everything until the peer closes the stream. */
        fun readAll(): ByteArray {
            while (!peerClosed) {
                val msg = readMessage(input) ?: break
                when (msg.command) {
                    A_WRTE -> {
                        buffer(msg.data)
                        writeMessage(out, A_OKAY, localId, remoteId, ByteArray(0))
                    }
                    A_CLSE -> peerClosed = true
                    else -> { /* ignore, e.g. a belated OKAY */ }
                }
            }
            return takeBuffered(availableBuffered())
        }

        private fun availableBuffered() = pending.size - pendingOffset

        private fun buffer(data: ByteArray) {
            pending = if (pendingOffset == 0) pending + data else pending.copyOfRange(pendingOffset, pending.size) + data
            pendingOffset = 0
        }

        private fun takeBuffered(n: Int): ByteArray {
            val result = pending.copyOfRange(pendingOffset, pendingOffset + n)
            pendingOffset += n
            return result
        }

        override fun close() {
            try {
                writeMessage(out, A_CLSE, localId, remoteId, ByteArray(0))
            } catch (e: Exception) {
                // best effort
            }
            socket.close()
        }
    }

    private fun open(port: Int, service: String): AdbStream? {
        val socket = Socket()
        try {
            // Short timeouts deliberately: when a connection stalls instead of being refused
            // outright (e.g. adbd not yet done tearing down the previous one), nothing here
            // would otherwise notice for a long time - every legitimate op is a short shell
            // command, so there's no real response that takes anywhere near this long. Failing
            // fast is what makes RootHelper's retry loop actually retry promptly instead of
            // stalling for most of a minute on a single stuck attempt.
            socket.connect(InetSocketAddress("127.0.0.1", port), 1_500)
            socket.soTimeout = 1_000
            val out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())

            writeMessage(out, A_CNXN, A_VERSION, MAX_PAYLOAD, "host::\u0000".toByteArray())
            val cnxnReply = readMessage(input)
            if (cnxnReply == null || cnxnReply.command != A_CNXN) {
                Timber.w("LocalAdbClient: handshake failed (got ${cnxnReply?.command})")
                socket.close()
                return null
            }

            val localId = 1
            writeMessage(out, A_OPEN, localId, 0, "$service\u0000".toByteArray())
            val openReply = readMessage(input)
            if (openReply == null || openReply.command != A_OKAY) {
                Timber.w("LocalAdbClient: adbd refused to open $service")
                socket.close()
                return null
            }
            return AdbStream(socket, out, input, localId, openReply.arg0)
        } catch (e: Exception) {
            Timber.w(e, "LocalAdbClient: failed to open $service")
            try { socket.close() } catch (ignored: Exception) {}
            return null
        }
    }

    /**
     * Opens "shell:$service" on this device's own adbd and feeds [stdin] to it (e.g. a run-as
     * session's interactive shell). Returns everything the command printed, or null on any
     * connection/protocol failure. Blocking - call this off the main thread.
     */
    fun runShellService(port: Int, service: String, stdin: String? = null): String? {
        val stream = open(port, "shell:$service") ?: return null
        return try {
            stream.use {
                if (!stdin.isNullOrEmpty()) it.write(stdin.toByteArray())
                String(it.readAll())
            }
        } catch (e: Exception) {
            Timber.w(e, "LocalAdbClient: shell:$service failed")
            null
        }
    }

    private fun writeMessage(out: DataOutputStream, command: Int, arg0: Int, arg1: Int, data: ByteArray) {
        var checksum = 0L
        for (b in data) checksum += (b.toInt() and 0xFF)
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(command)
        header.putInt(arg0)
        header.putInt(arg1)
        header.putInt(data.size)
        header.putInt(checksum.toInt())
        header.putInt(command.inv())
        out.write(header.array())
        if (data.isNotEmpty()) out.write(data)
        out.flush()
    }

    private fun readMessage(input: DataInputStream): Message? {
        return try {
            val headerBytes = ByteArray(24)
            input.readFully(headerBytes)
            val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
            val command = header.int
            val arg0 = header.int
            val arg1 = header.int
            val dataLength = header.int
            header.int // checksum, not validated on read
            header.int // magic, not validated on read
            val data = ByteArray(dataLength)
            if (dataLength > 0) input.readFully(data)
            Message(command, arg0, arg1, data)
        } catch (e: Exception) {
            Timber.w(e, "LocalAdbClient: readMessage failed")
            null
        }
    }
}
