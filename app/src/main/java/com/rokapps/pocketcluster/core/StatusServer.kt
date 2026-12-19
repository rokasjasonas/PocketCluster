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
class StatusServer(
    private val port: Int,
    /** Query parameters of the request and the caller's address. */
    private val status: (query: Map<String, String>, remote: String) -> JSONObject,
) {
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
        val query = request.substringAfter("GET /status", "").substringBefore(' ').substringAfter('?', "")
            .split('&').filter { '=' in it }
            .associate { kv -> kv.substringBefore('=').let(::decode) to kv.substringAfter('=').let(::decode) }
        val remote = (s.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: ""
        val body = if (ok) status(query, remote).toString() else """{"error":"not found"}"""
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
        private fun decode(v: String) = runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)

        /** [query] e.g. "from=Pixel&using=1" (already encoded). */
        fun fetch(host: String, port: Int, connectTimeoutMs: Int = 2000, query: String = ""): JSONObject? = runCatching {
            val c = URL("http://$host:$port/status" + (if (query.isNotEmpty()) "?$query" else "")).openConnection() as HttpURLConnection
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = 2000
            try { JSONObject(c.inputStream.bufferedReader().readText()) } finally { c.disconnect() }
        }.getOrNull()
    }
}
