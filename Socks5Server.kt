package com.arbdnet.app.vpn

import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.Session
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Local SOCKS5 server (127.0.0.1 only, no auth). Each CONNECT request is forwarded
 * through the existing JSch SSH session using direct-tcpip channels.
 */
class Socks5Server(
    private val port: Int,
    private val sessionProvider: () -> Session?,
    private val log: (String) -> Unit,
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var lastFailLogAt = 0L
    private val failCount = AtomicInteger(0)

    fun start() {
        val ss = ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
        server = ss
        log("SOCKS5 listening on 127.0.0.1:$port")
        thread(isDaemon = true, name = "socks-accept") {
            while (!ss.isClosed) {
                try {
                    val client = ss.accept()
                    thread(isDaemon = true, name = "socks-conn") { handle(client) }
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) { }
        server = null
    }

    private fun handle(client: Socket) {
        client.use { c ->
            try {
                c.tcpNoDelay = true
                val inp = DataInputStream(c.getInputStream())
                val out = c.getOutputStream()

                // Greeting: VER NMETHODS METHODS...
                if (inp.readUnsignedByte() != 5) return
                val nMethods = inp.readUnsignedByte()
                repeat(nMethods) { inp.readUnsignedByte() }
                out.write(byteArrayOf(5, 0)) // no auth
                out.flush()

                // Request: VER CMD RSV ATYP DST.ADDR DST.PORT
                if (inp.readUnsignedByte() != 5) return
                val cmd = inp.readUnsignedByte()
                inp.readUnsignedByte()
                val atyp = inp.readUnsignedByte()
                val host = when (atyp) {
                    1 -> ByteArray(4).also { inp.readFully(it) }.let { InetAddress.getByAddress(it).hostAddress }
                    3 -> {
                        val len = inp.readUnsignedByte()
                        ByteArray(len).also { inp.readFully(it) }.toString(Charsets.US_ASCII)
                    }
                    4 -> ByteArray(16).also { inp.readFully(it) }.let { InetAddress.getByAddress(it).hostAddress }
                    else -> { reply(out, 8); return }
                }
                val port = inp.readUnsignedShort()

                if (cmd != 1) { reply(out, 7); return } // only CONNECT supported

                val s = sessionProvider()
                if (s == null || !s.isConnected) { reply(out, 1); return }

                val ch = try {
                    (s.openChannel("direct-tcpip") as ChannelDirectTCPIP).also {
                        it.setHost(host)
                        it.setPort(port)
                        it.connect(30000)
                    }
                } catch (e: Exception) {
                    val now = System.currentTimeMillis()
                    val n = failCount.incrementAndGet()
                    if (now - lastFailLogAt > 5000) {
                        lastFailLogAt = now
                        failCount.set(0)
                        log("SOCKS connect failed $host:$port: ${e.message}" + if (n > 1) " (+${n - 1} similar)" else "")
                    }
                    reply(out, 5) // connection refused
                    return
                }

                reply(out, 0)
                pipe(c, ch.inputStream, ch.outputStream, inp, ch)
            } catch (_: Exception) {
            }
        }
    }

    private fun reply(out: OutputStream, code: Int) {
        out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun pipe(
        client: Socket,
        remoteIn: InputStream,
        remoteOut: OutputStream,
        clientIn: InputStream,
        ch: ChannelDirectTCPIP,
    ) {
        val up = thread(isDaemon = true, name = "socks-up") {
            try {
                val buf = ByteArray(16384)
                while (true) {
                    val n = clientIn.read(buf)
                    if (n < 0) break
                    remoteOut.write(buf, 0, n)
                    remoteOut.flush()
                    TrafficCounter.tx.addAndGet(n.toLong())
                }
            } catch (_: Exception) {
            } finally {
                try { ch.disconnect() } catch (_: Exception) { }
            }
        }
        try {
            val buf = ByteArray(16384)
            val clientOut = client.getOutputStream()
            while (true) {
                val n = remoteIn.read(buf)
                if (n < 0) break
                clientOut.write(buf, 0, n)
                clientOut.flush()
                TrafficCounter.rx.addAndGet(n.toLong())
            }
        } catch (_: Exception) {
        } finally {
            try { ch.disconnect() } catch (_: Exception) { }
            up.join(1000)
        }
    }
}
