package me.devsnox.jarlet.service

import java.net.ServerSocket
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
}
