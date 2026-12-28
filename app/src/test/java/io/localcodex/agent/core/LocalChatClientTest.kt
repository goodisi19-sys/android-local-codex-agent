package io.localcodex.agent.core

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalChatClientTest {
    private val messages = listOf(ChatMessage("user","test"))
    private fun responseWith(reason:String):String =
        """{"model":"test","choices":[{"finish_reason":"$reason","message":{"content":"{\"type\":\"tool\",\"tool\":\"workspace.write\",\"arguments\":{\"path\":\"x.txt\",\"content\":\"x\"}}"}}]}"""

    private fun readRequest(socket:java.net.Socket) {
        socket.soTimeout=5000
        val input=socket.getInputStream().buffered()
        fun line():String {
            val out=java.io.ByteArrayOutputStream()
            while(true) { val b=input.read();check(b>=0);if(b==10)break; if(b!=13)out.write(b) }
            return out.toString("UTF-8")
        }
        check(line().startsWith("POST "))
        var size=0
        while(true){val h=line();if(h.isEmpty())break;if(h.startsWith("Content-Length:",true))size=h.substringAfter(':').trim().toInt()}
        check(size>0); repeat(size){ check(input.read()>=0) }
    }
    private fun withResponse(body:String, action:(LocalChatClient)->Unit) {
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { server ->
            val t=Thread {
                server.accept().use { socket ->
                    readRequest(socket)
                    val bytes=body.toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes);flush()
                    }
                }
            }.apply { isDaemon=true;start() }
            action(LocalChatClient("http://127.0.0.1:${server.localPort}/v1/chat/completions","test"))
            t.join(3000);assertFalse(t.isAlive)
        }
    }

    @Test fun explicitTruncationIsNotAPlan() {
        withResponse(responseWith("length")) { client ->
            assertThrows(ModelOutputLimitException::class.java){ client.complete(messages,128) }
        }
        withResponse(responseWith("content_filter")) { client ->
            assertThrows(ChatTransportException::class.java){ client.complete(messages,128) }
        }
        withResponse(responseWith("stop")) { client ->
            assertTrue(client.complete(messages,128).content.contains("workspace.write"))
        }
    }

    @Test fun cancelBeforeRequestIsTerminalForThatClient() {
        val client=LocalChatClient("http://127.0.0.1:1/v1/chat/completions","test")
        client.cancel()
        val failure=assertThrows(ChatTransportException::class.java){client.complete(messages,128)}
        assertEquals("Local model request cancelled",failure.message)
    }

    @Test fun cancelReleasesBlockedLoopbackResponseWithoutWaitingForReadTimeout() {
        val received=CountDownLatch(1)
        val release=CountDownLatch(1)
        val pool=Executors.newFixedThreadPool(2)
        try {
            ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { server ->
                val peer=pool.submit { server.accept().use { socket -> readRequest(socket); received.countDown(); release.await(15,TimeUnit.SECONDS) } }
                val client=LocalChatClient("http://127.0.0.1:${server.localPort}/v1/chat/completions","test",readTimeoutMs=15000)
                val result=pool.submit<Throwable?> { runCatching{client.complete(messages,128)}.exceptionOrNull() }
                try {
                    assertTrue(received.await(5,TimeUnit.SECONDS))
                    client.cancel()
                    assertTrue(result.get(3,TimeUnit.SECONDS) is ChatTransportException)
                } finally { release.countDown(); peer.get(5,TimeUnit.SECONDS) }
            }
        } finally { release.countDown();pool.shutdownNow() }
    }
}
