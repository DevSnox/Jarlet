package me.devsnox.jarlet.service

import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.server.ServerLayout

class RconClientTest {
    @Test
    fun `authenticates and executes declared reload command`() {
        val instance = Files.createTempDirectory("jarlet-rcon-test-")
        val socket = ServerSocket(0)
        val received = mutableListOf<String>()
        val server = thread(start = true) {
            socket.use { listener ->
                listener.accept().use { connection ->
                    val input = connection.getInputStream()
                    val output = connection.getOutputStream()
                    repeat(2) {
                        val lengthBytes = input.readNBytes(4)
                        val length = ByteBuffer.wrap(lengthBytes).order(ByteOrder.LITTLE_ENDIAN).int
                        val payload = input.readNBytes(length)
                        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                        val id = buffer.int
                        buffer.int
                        val commandBytes = ByteArray(payload.size - 10)
                        buffer.get(commandBytes)
                        received += String(commandBytes, Charsets.UTF_8)
                            .trimEnd('\u0000')
                        val response = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                        response.putInt(id)
                        response.putInt(0)
                        response.put(0)
                        response.put(0)
                        val bytes = response.array()
                        val header = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size).array()
                        output.write(header)
                        output.write(bytes)
                        output.flush()
                    }
                }
            }
        }

        try {
            val layout = ServerLayout.forInstance(instance)
            layout.ensure()
            Files.writeString(
                layout.configDir.resolve("server.properties"),
                "enable-rcon=true\nrcon.port=${socket.localPort}\nrcon.password=secret\n",
            )

            RconClient.execute(
                instance,
                listOf(JarletToml.ReloadDeclaration("Example", "example reload")),
            )

            server.join(2_000)
            assertEquals(2, received.size)
            assertTrue(received[0].isNotBlank())
            assertEquals("example reload", received[1])
        } finally {
            socket.close()
            server.join(2_000)
            instance.toFile().deleteRecursively()
        }
    }

    @Test
    fun `does not resend a reload when the first command response is lost`() {
        val instance = Files.createTempDirectory("jarlet-rcon-no-retry-test-")
        val socket = ServerSocket(0)
        socket.soTimeout = 1_000
        val received = mutableListOf<String>()
        var connections = 0
        val server = thread(start = true) {
            socket.use { listener ->
                try {
                    while (true) {
                        listener.accept().use { connection ->
                            connections++
                            val input = connection.getInputStream()
                            val output = connection.getOutputStream()
                            readRequest(input) // authentication
                            writeResponse(output, 1)
                            val commandId = readRequest(input).also { received += it.second }.first
                            if (connections > 1) writeResponse(output, commandId)
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // One connection is the expected result.
                }
            }
        }

        try {
            val layout = ServerLayout.forInstance(instance)
            layout.ensure()
            Files.writeString(
                layout.configDir.resolve("server.properties"),
                "enable-rcon=true\nrcon.port=${socket.localPort}\nrcon.password=secret\n",
            )

            RconClient.execute(
                instance,
                listOf(JarletToml.ReloadDeclaration("Example", "example reload")),
            )

            server.join(2_000)
            assertEquals(1, connections)
            assertEquals(listOf("example reload"), received)
        } finally {
            socket.close()
            server.join(2_000)
            instance.toFile().deleteRecursively()
        }
    }

    private fun readRequest(input: java.io.InputStream): Pair<Int, String> {
        val lengthBytes = input.readNBytes(4)
        val length = ByteBuffer.wrap(lengthBytes).order(ByteOrder.LITTLE_ENDIAN).int
        val payload = input.readNBytes(length)
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val id = buffer.int
        buffer.int
        val commandBytes = ByteArray(payload.size - 10)
        buffer.get(commandBytes)
        return id to String(commandBytes, Charsets.UTF_8).trimEnd('\u0000')
    }

    private fun writeResponse(output: java.io.OutputStream, id: Int) {
        val response = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(id).putInt(0).put(0).put(0).array()
        val header = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(response.size).array()
        output.write(header)
        output.write(response)
        output.flush()
    }
}
