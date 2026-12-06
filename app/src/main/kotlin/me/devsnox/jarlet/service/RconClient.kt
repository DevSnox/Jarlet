package me.devsnox.jarlet.service

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.config.SysConfig
import me.devsnox.jarlet.server.ServerLayout

/** Executes explicitly declared component reload commands through local RCON. */
object RconClient {
    private const val SERVER_PROPERTIES = "server.properties"
    private const val AUTH_PACKET_TYPE = 3
    private const val COMMAND_PACKET_TYPE = 2
    private const val RESPONSE_PACKET_TYPE = 0

    fun execute(instanceDir: Path, reloads: List<JarletToml.ReloadDeclaration>) {
        if (reloads.isEmpty()) return

        val propertiesFile = ServerLayout.forInstance(instanceDir).configDir.resolve(SERVER_PROPERTIES)
        if (!Files.isRegularFile(propertiesFile)) {
            Log.warn("Cannot run declared reloads: $propertiesFile does not exist")
            return
        }

        val properties = Properties().also { Files.newInputStream(propertiesFile).use(it::load) }
        if (!properties.getProperty("enable-rcon", "false").equals("true", true)) {
            Log.warn("Cannot run declared reloads: RCON is disabled in $propertiesFile")
            return
        }

        val password = properties.getProperty("rcon.password")
        if (password.isNullOrEmpty()) {
            Log.warn("Cannot run declared reloads: rcon.password is missing in $propertiesFile")
            return
        }

        val host = properties.getProperty("rcon.host", "127.0.0.1")
        val port = properties.getProperty("rcon.port", "25575").toIntOrNull()
        if (port == null || port !in 1..65535) {
            Log.warn("Cannot run declared reloads: invalid rcon.port in $propertiesFile")
            return
        }

        val connectTimeout = SysConfig.default().value("RCON_CONNECT_TIMEOUT_SECONDS").toLongOrNull()
            ?.takeIf { it > 0 } ?: 15
        val commandTimeout = SysConfig.default().value("RCON_COMMAND_TIMEOUT_SECONDS").toIntOrNull()
            ?.takeIf { it > 0 } ?: 5

        var lastFailure: Exception? = null
        val deadline = System.nanoTime() + connectTimeout * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            var reloadCommandSent = false
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), commandTimeout * 1000)
                    socket.soTimeout = commandTimeout * 1000
                    val input = DataInputStream(socket.getInputStream())
                    val output = DataOutputStream(socket.getOutputStream())
                    authenticate(input, output, password)
                    reloads.forEachIndexed { index, reload ->
                        // Once the command is on the wire, retrying is unsafe:
                        // the server may have executed it before the response
                        // was lost, which would duplicate the reload.
                        reloadCommandSent = true
                        executeCommand(input, output, index + 2, reload.command)
                        Log.info("Reloaded ${reload.plugin}")
                    }
                }
                return
            } catch (exception: Exception) {
                lastFailure = exception
                if (reloadCommandSent) {
                    Log.warn("RCON reload response failed after command was sent; not retrying to avoid duplicate execution: ${exception.message}")
                    return
                }
                Thread.sleep(250)
            }
        }
        Log.warn("Could not execute declared reloads over RCON: ${lastFailure?.message ?: "connection timed out"}")
    }

    private fun authenticate(input: DataInputStream, output: DataOutputStream, password: String) {
        writePacket(output, 1, AUTH_PACKET_TYPE, password)
        val response = readPacket(input)
        if (response.id == -1) throw IllegalStateException("RCON authentication failed")
        if (response.id != 1) throw IllegalStateException("Unexpected RCON authentication response")
    }

    private fun executeCommand(input: DataInputStream, output: DataOutputStream, id: Int, command: String) {
        writePacket(output, id, COMMAND_PACKET_TYPE, command)
        val response = readPacket(input)
        if (response.id != id || response.type != RESPONSE_PACKET_TYPE) {
            throw IllegalStateException("Unexpected RCON command response")
        }
    }

    private fun writePacket(output: DataOutputStream, id: Int, type: Int, payload: String) {
        val body = ByteBuffer.allocate(4 + 4 + payload.toByteArray(Charsets.UTF_8).size + 2)
            .order(ByteOrder.LITTLE_ENDIAN)
        body.putInt(id)
        body.putInt(type)
        body.put(payload.toByteArray(Charsets.UTF_8))
        body.put(0)
        body.put(0)
        val bytes = body.array()
        writeInt(output, bytes.size)
        output.write(bytes)
        output.flush()
    }

    private fun readPacket(input: DataInputStream): Packet {
        val length = readInt(input)
        if (length < 10 || length > 1_048_576) throw IllegalStateException("Invalid RCON response")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val id = buffer.int
        val type = buffer.int
        return Packet(id, type)
    }

    private fun readInt(input: DataInputStream): Int {
        val bytes = ByteArray(4)
        input.readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun writeInt(output: DataOutputStream, value: Int) {
        output.write(value and 0xff)
        output.write(value shr 8 and 0xff)
        output.write(value shr 16 and 0xff)
        output.write(value shr 24 and 0xff)
    }

    private data class Packet(val id: Int, val type: Int)
}
