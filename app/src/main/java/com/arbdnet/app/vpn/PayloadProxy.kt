package com.arbdnet.app.vpn

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Local port for Xray: connects to the server, sends the HTTP payload, skips one reply header, then pipes. */
object PayloadProxy {
    @Volatile private var server: ServerSocket? = null

    fun start(ip: String, port: Int, host: String, payload: String): Int {
        stop()
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = ss
        val bytes = payload.replace("[crlf]", "\r\n").replace("[host]", host).replace("[port]", port.toString()).toByteArray()
        thread(isDaemon = true) {
            while (!ss.isClosed) {
                val c = try { ss.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) {
                    try {
                        Socket(ip, port).use { r ->
                            r.getOutputStream().write(bytes)
                            thread(isDaemon = true) { try { c.getInputStream().copyTo(r.getOutputStream()) } catch (_: Exception) { } }
                            val input = r.getInputStream()
                            var tail = 0
                            var n = 0
                            while (tail != 0x0D0A0D0A && n++ < 8192) {
                                val b = input.read()
                                if (b < 0) return@use
                                tail = (tail shl 8) or b
                            }
                            input.copyTo(c.getOutputStream())
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { c.close() } catch (_: Exception) { }
                    }
                }
            }
        }
        return ss.localPort
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) { }
        server = null
    }
}
