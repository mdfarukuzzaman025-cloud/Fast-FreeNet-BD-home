package com.arbdnet.app.vpn

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Home screen "Test latency": three Google "generate_204" requests through the tunnel (the local
 * SOCKS5 port, because this app's own traffic never goes through the VPN). It measures the time
 * to connect and get the reply, not download speed.
 */
object LatencyTest {
    private const val HOST = "connectivitycheck.gstatic.com"
    private const val TRIES = 3

    suspend fun run(socksPort: Int = 41080): String = withContext(Dispatchers.IO) {
        val times = ArrayList<Long>()
        var lastError = ""
        repeat(TRIES) {
            try {
                times.add(once(socksPort, 20_000))
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        if (times.isEmpty()) {
            "Failed: $lastError"
        } else {
            times.sort()
            val median = times[times.size / 2]
            "204 OK • $median ms (best ${times.first()} ms, ${times.size}/$TRIES replied)"
        }
    }

    /** One generate_204 request through [socksPort]; returns the time in ms, throws if it fails. */
    fun once(socksPort: Int, timeoutMs: Int): Long {
        val t0 = SystemClock.elapsedRealtime()
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", socksPort), 2000)
            s.soTimeout = timeoutMs // a DNS tunnel needs more time than a normal link
            val out = s.getOutputStream()
            val inp = DataInputStream(s.getInputStream())
            out.write(byteArrayOf(5, 1, 0)); out.flush()
            val greet = ByteArray(2); inp.readFully(greet)
            val host = HOST.toByteArray(Charsets.US_ASCII)
            val req = java.io.ByteArrayOutputStream()
            req.write(byteArrayOf(5, 1, 0, 3, host.size.toByte())); req.write(host); req.write(byteArrayOf(0, 80))
            out.write(req.toByteArray()); out.flush()
            val head = ByteArray(4); inp.readFully(head)
            if (head[1].toInt() != 0) throw java.io.IOException("SOCKS reply code ${head[1]}")
            val rest = when (head[3].toInt()) {
                1 -> 6
                4 -> 18
                3 -> inp.readUnsignedByte() + 2
                else -> 6
            }
            inp.readFully(ByteArray(rest))
            out.write("GET /generate_204 HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val line = inp.bufferedReader().readLine() ?: throw java.io.IOException("no reply")
            if (!line.contains(" 204")) throw java.io.IOException("unexpected reply: ${line.take(40)}")
        }
        return SystemClock.elapsedRealtime() - t0
    }

}
