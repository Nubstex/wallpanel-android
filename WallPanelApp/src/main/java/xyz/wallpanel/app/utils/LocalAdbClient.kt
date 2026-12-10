package xyz.wallpanel.app.utils

import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal on-device ADB protocol client that talks to this device's own adbd on
 * 127.0.0.1:[port] (enabled via persist.adb.tcp.port - see tools/root-provisioning). adbd always
 * executes shell commands as uid 2000 (shell)/gid 2000, no matter which local process opened the
 * connection - unlike the app's own per-app uid, uid 2000 IS allowed to exec /system/bin/run-as
 * (mode 750 root:shell), which is how this device was rooted (see RootHelper). So instead of the
 * app execing run-as itself (blocked by DAC, confirmed: no setuid binary can exist anywhere on
 * this device - /system is the only non-nosuid mount and it's read-only/un-remountable), it asks
 * its own adbd to do it, exactly as an external `adb shell` would.
 *
 * Needs ro.adb.secure=0 (confirmed on this device - adbd accepts connections with no RSA key
 * pairing) and persist.adb.tcp.port set, otherwise there is nothing listening to connect to.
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

    /**
     * Opens "shell:$service" on this device's own adbd and feeds [stdin] to it (e.g. a run-as
     * session's interactive shell). Returns everything the command printed, or null on any
     * connection/protocol failure. Blocking - call this off the main thread.
     */
    fun runShellService(port: Int, service: String, stdin: String? = null): String? {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
                socket.soTimeout = 15_000
                val out = DataOutputStream(socket.getOutputStream())
                val input = DataInputStream(socket.getInputStream())

                writeMessage(out, A_CNXN, A_VERSION, MAX_PAYLOAD, "host::\u0000".toByteArray())
                val cnxnReply = readMessage(input)
                if (cnxnReply == null || cnxnReply.command != A_CNXN) {
                    Timber.w("LocalAdbClient: handshake failed (got ${cnxnReply?.command})")
                    return null
                }

                val localId = 1
                writeMessage(out, A_OPEN, localId, 0, "shell:$service\u0000".toByteArray())
                val openReply = readMessage(input)
                if (openReply == null || openReply.command != A_OKAY) {
                    Timber.w("LocalAdbClient: adbd refused to open shell:$service")
                    return null
                }
                val remoteId = openReply.arg0

                if (!stdin.isNullOrEmpty()) {
                    writeMessage(out, A_WRTE, localId, remoteId, stdin.toByteArray())
                }

                val output = StringBuilder()
                while (true) {
                    val msg = readMessage(input) ?: break
                    when (msg.command) {
                        A_WRTE -> {
                            output.append(String(msg.data))
                            writeMessage(out, A_OKAY, localId, remoteId, ByteArray(0))
                        }
                        A_CLSE -> {
                            writeMessage(out, A_CLSE, localId, remoteId, ByteArray(0))
                            break
                        }
                        else -> { /* e.g. A_OKAY ack'ing our own WRTE - nothing to do */ }
                    }
                }
                output.toString()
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
