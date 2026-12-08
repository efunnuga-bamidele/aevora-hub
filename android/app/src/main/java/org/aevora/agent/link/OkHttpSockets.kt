package org.aevora.agent.link

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** [SocketFactory] over OkHttp WebSockets (pings every 20 s so a dead link is noticed). */
class OkHttpSockets(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build(),
) : SocketFactory {
    private class Socket(val ws: WebSocket) : LinkSocket {
        override fun send(text: String) = ws.send(text)

        /** Polls OkHttp's count of queued bytes not yet written to the network. */
        override fun awaitWritten(timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (ws.queueSize() > 0) {
                if (System.nanoTime() >= deadline) return false
                Thread.sleep(10)
            }
            return true
        }

        override fun close() {
            ws.close(1000, null)
        }
    }

    override fun open(url: String, listener: SocketListener): LinkSocket {
        val closed = AtomicBoolean(false)
        fun closedOnce(reason: String) {
            if (closed.compareAndSet(false, true)) listener.onClosed(reason)
        }
        val ws = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen(Socket(webSocket))

                override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(text)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    closedOnce("closed by hub ($code)")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closedOnce("closed ($code)")

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                    closedOnce(t.message ?: t.javaClass.simpleName)
            },
        )
        return Socket(ws)
    }
}
