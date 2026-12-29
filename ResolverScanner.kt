package com.arbdnet.app.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.security.SecureRandom
import com.arbdnet.app.data.DnsRecordType

/**
 * Measures which DNS resolvers work well for a DNSTT tunnel domain.
 *
 * For each resolver it sends a few TXT queries for random names under the tunnel domain. The
 * resolver has to reach the provider's name server to answer, which is exactly the path DNSTT
 * uses, so the time it takes is a good (not perfect) sign of tunnel speed.
 * Run it with the VPN off or on: this app's own sockets never go through the VPN.
 */
object ResolverScanner {
    private const val QUERIES = 5
    private const val TIMEOUT_MS = 2000
    private const val PARALLEL = 12
    private val rnd = SecureRandom()

    /** Well-known public resolvers (plain UDP 53). */
    val PUBLIC = listOf(
        "8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1", "9.9.9.9", "149.112.112.112",
        "208.67.222.222", "208.67.220.220", "94.140.14.14", "94.140.15.15",
        "185.228.168.9", "185.228.169.9", "76.76.2.0", "76.76.10.0",
        "8.26.56.26", "8.20.247.20", "4.2.2.1", "4.2.2.2", "64.6.64.6", "64.6.65.6",
        "77.88.8.8", "77.88.8.1", "84.200.69.80", "84.200.70.40", "156.154.70.1", "156.154.71.1"
    )

    data class Result(val resolver: String, val source: String, val ok: Int, val sent: Int, val medianMs: Long) {
        /** At least 3 of 5 queries answered. */
        val isGood: Boolean get() = ok * 5 >= sent * 3
    }

    /** DNS servers of the phone's own (mobile or Wi-Fi) networks, i.e. the operator DNS. VPN networks are skipped. */
    fun phoneDns(ctx: Context): List<String> = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val out = LinkedHashSet<String>()
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            for (a in lp.dnsServers) if (a is Inet4Address) a.hostAddress?.let { out.add(it) }
        }
        out.toList()
    } catch (_: Throwable) {
        emptyList()
    }

    /** [list] plus the phone's own network DNS (operator DNS), as host:53, without duplicates. Call BEFORE the VPN is up. */
    fun withOperatorDns(ctx: Context, list: List<String>): Pair<List<String>, List<String>> {
        val have = list.map { norm(it) }.toSet()
        val added = phoneDns(ctx).filter { it !in have }
        return Pair(list + added.map { "$it:53" }, added)
    }

    private fun norm(r: String) = r.trim().removeSuffix(":53")

    /**
     * [recordType]: the profile's DNS record type. AUTOMATIC/TXT (and NULL, which stock dnstt-compat
     * answers over a TXT-shaped wire query too) probe with a TXT question, since that is what a stock
     * dnstt-server or a -dnstt-compat vaydns-server actually answers. Any other type probes with THAT
     * type's own DNS question (e.g. an A query for A-type profiles) because a vaydns-server configured
     * for, say, -record-type a will not necessarily answer a TXT question for the same name.
     */
    suspend fun scan(
        ctx: Context, domain: String, mine: List<String>, recordType: DnsRecordType = DnsRecordType.AUTOMATIC
    ): List<Result> = withContext(Dispatchers.IO) {
        val cands = LinkedHashMap<String, String>() // resolver -> where it came from
        mine.map { norm(it) }.filter { it.isNotEmpty() }.forEach { cands.putIfAbsent(it, "yours") }
        phoneDns(ctx).forEach { cands.putIfAbsent(it, "phone") }
        PUBLIC.forEach { cands.putIfAbsent(it, "public") }
        val sem = Semaphore(PARALLEL)
        val results = coroutineScope {
            cands.map { (r, src) -> async { sem.withPermit { probe(r, src, domain.trim().trim('.'), recordType = recordType) } } }.awaitAll()
        }
        results.sortedWith(compareByDescending<Result> { it.isGood }.thenByDescending { it.ok }.thenBy { it.medianMs })
    }

    /**
     * Quick check used when connecting: 2 queries per resolver, in parallel, at most about 3 seconds.
     * The resolver strings are returned exactly as given; the fastest answering ones come first.
     */
    suspend fun check(
        domain: String, resolvers: List<String>, recordType: DnsRecordType = DnsRecordType.AUTOMATIC
    ): List<Result> = withContext(Dispatchers.IO) {
        val dom = domain.trim().trim('.')
        coroutineScope {
            resolvers.map { r -> async { probe(r, "", dom, queries = 2, timeoutMs = 1500, recordType = recordType) } }.awaitAll()
        }.sortedWith(compareByDescending<Result> { it.ok >= 1 }.thenBy { it.medianMs })
    }

    /** DNS QTYPE code for the probe query. AUTOMATIC/TXT (compat mode's actual wire type) -> TXT; otherwise the type itself. */
    private fun qtypeFor(recordType: DnsRecordType): Int = when (recordType) {
        DnsRecordType.AUTOMATIC, DnsRecordType.TXT, DnsRecordType.NULL -> 16 // TXT; NULL records are rare/filtered by many resolvers, probe with TXT instead
        DnsRecordType.CNAME -> 5
        DnsRecordType.A -> 1
        DnsRecordType.AAAA -> 28
        DnsRecordType.MX -> 15
        DnsRecordType.NS -> 2
        DnsRecordType.SRV -> 33
        DnsRecordType.CAA -> 257
    }

    private fun probe(
        resolver: String, source: String, domain: String,
        queries: Int = QUERIES, timeoutMs: Int = TIMEOUT_MS, recordType: DnsRecordType = DnsRecordType.AUTOMATIC
    ): Result {
        val host = resolver.substringBefore(":")
        val port = if (resolver.contains(":")) resolver.substringAfter(":").toIntOrNull() ?: 53 else 53
        val qtype = qtypeFor(recordType)
        val times = ArrayList<Long>()
        try {
            val addr = InetAddress.getByName(host)
            DatagramSocket().use { s ->
                s.soTimeout = timeoutMs
                s.connect(addr, port)
                val buf = ByteArray(4096)
                for (i in 0 until queries) {
                    val id = rnd.nextInt(65536)
                    val name = randomLabel() + "." + domain
                    val q = buildQuery(id, name, qtype)
                    try {
                        val t0 = SystemClock.elapsedRealtime()
                        s.send(DatagramPacket(q, q.size))
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val ms = SystemClock.elapsedRealtime() - t0
                        if (p.length >= 12) {
                            val rid = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                            val isReply = (buf[2].toInt() and 0x80) != 0
                            val rcode = buf[3].toInt() and 0x0F
                            // NOERROR / FORMERR / NXDOMAIN all mean the resolver got an answer from the
                            // provider; SERVFAIL and REFUSED mean it could not reach or would not ask.
                            if (rid == id && isReply && (rcode == 0 || rcode == 1 || rcode == 3)) times.add(ms)
                        }
                    } catch (_: Exception) { /* timeout or error: counts as a failed query */ }
                }
            }
        } catch (_: Exception) { }
        times.sort()
        val median = if (times.isEmpty()) Long.MAX_VALUE else times[times.size / 2]
        return Result(resolver, source, times.size, queries, median)
    }

    private fun randomLabel(): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        return buildString { repeat(10) { append(chars[rnd.nextInt(chars.length)]) } }
    }

    /** DNS query: one [qtype] question for [name], with an EDNS0 option like DNSTT/VayDNS clients send. */
    private fun buildQuery(id: Int, name: String, qtype: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun w16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }
        w16(id); w16(0x0100); w16(1); w16(0); w16(0); w16(1)
        for (label in name.split('.')) {
            if (label.isEmpty()) continue
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size); out.write(b)
        }
        out.write(0); w16(qtype); w16(1)        // end of name, requested type, class IN
        out.write(0); w16(41); w16(4096)        // OPT record, UDP payload size 4096
        w16(0); w16(0); w16(0)                  // extended rcode/flags (TTL) and empty RDATA
        return out.toByteArray()
    }
}
