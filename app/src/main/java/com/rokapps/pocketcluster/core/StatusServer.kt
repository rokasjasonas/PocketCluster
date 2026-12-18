package com.rokapps.pocketcluster.core

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

/**
 * Tiny HTTP endpoint every worker exposes (GET /status → JSON). rpc-server itself can only say
 * "total RAM", so the coordinator asks the app for live available memory before planning.
 */
class StatusServer(private val port: Int, private val status: () -> JSONObject) {
    @Volatile private var socket: ServerSocket? = null

    fun start() {
        if (socket != null) return
        val ss = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
        socket = ss
        thread(name = "status-server", isDaemon = true) {
            while (!ss.isClosed) {
                val client = try { ss.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) { handle(client) }
            }
        }
    }

    fun stop() {
        socket?.close()
        socket = null
    }

    private fun handle(s: Socket): Unit = s.use {
        s.soTimeout = 3000
        val request = s.getInputStream().bufferedReader().readLine() ?: return
        val ok = request.startsWith("GET /status")
        val body = if (ok) status().toString() else """{"error":"not found"}"""
        val bytes = body.toByteArray()
        s.getOutputStream().apply {
            write(
                ("HTTP/1.1 ${if (ok) "200 OK" else "404 Not Found"}\r\n" +
                    "Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray()
            )
            write(bytes)
            flush()
        }
        Unit
    }

    companion object {
        fun fetch(host: String, port: Int, connectTimeoutMs: Int = 2000): JSONObject? = runCatching {
            val c = URL("http://$host:$port/status").openConnection() as HttpURLConnection
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = 2000
            try { JSONObject(c.inputStream.bufferedReader().readText()) } finally { c.disconnect() }
        }.getOrNull()
    }
}
