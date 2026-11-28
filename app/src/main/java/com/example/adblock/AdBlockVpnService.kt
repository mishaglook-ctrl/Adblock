package com.example.adblock

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Локальный VPN, в туннель которого направлены ТОЛЬКО DNS-запросы (адрес 10.0.0.1).
 * Реклама -> ответ NXDOMAIN, остальное -> пересылается на обычный DNS-сервер.
 * Весь остальной трафик идёт мимо VPN напрямую, поэтому интернет работает как обычно.
 */
class AdBlockVpnService : VpnService() {

    companion object {
        const val ACTION_STOP = "com.example.adblock.STOP"
        @Volatile var running = false
        val blockedCount = AtomicInteger(0)
        val recent = ConcurrentLinkedDeque<String>()
        fun log(line: String) { recent.addFirst(line); while (recent.size > 40) recent.pollLast() }
        private const val DNS_ADDR = "10.0.0.1"
        private const val CLIENT_ADDR = "10.0.0.2"
        private const val UPSTREAM = "1.1.1.1"
    }

    private var tun: ParcelFileDescriptor? = null
    private var thread: Thread? = null
    private val pool = Executors.newFixedThreadPool(8)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stop()
            return START_NOT_STICKY
        }
        if (!running) start()
        return START_STICKY
    }

    private fun start() {
        val blocklist = Blocklist(this)
        tun = Builder()
            .setSession("AdBlock")
            .addAddress(CLIENT_ADDR, 32)
            .addDnsServer(DNS_ADDR)
            .addRoute(DNS_ADDR, 32) // в туннель идёт только трафик к «DNS-серверу»
            .setBlocking(true)
            .establish() ?: return
        running = true
        thread = Thread { loop(tun!!, blocklist) }.also { it.start() }
    }

    private fun stop() {
        running = false
        thread?.interrupt()
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        stopSelf()
    }

    override fun onDestroy() { stop(); pool.shutdownNow(); super.onDestroy() }
    override fun onRevoke() { stop() }

    private fun loop(fd: ParcelFileDescriptor, blocklist: Blocklist) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buf = ByteArray(32767)
        try {
            while (running) {
                val n = input.read(buf)
                if (n <= 0) continue
                val packet = buf.copyOf(n)
                pool.execute { handle(packet, blocklist, output) }
            }
        } catch (_: Exception) {
        } finally {
            running = false
        }
    }

    private fun handle(p: ByteArray, blocklist: Blocklist, out: FileOutputStream) {
        try {
            if (p.size < 28 || (p[0].toInt() shr 4) != 4) return        // только IPv4
            val ihl = (p[0].toInt() and 0x0F) * 4
            if (p[9].toInt() != 17) return                              // только UDP
            val dnsOff = ihl + 8
            if (p.size < dnsOff + 12) return
            val query = p.copyOfRange(dnsOff, p.size)

            val name = parseName(query) ?: return
            val answer: ByteArray = if (blocklist.isBlocked(name)) {
                blockedCount.incrementAndGet()
                log("✕ $name")
                nxdomain(query)
            } else {
                log("✓ $name")
                forward(query) ?: return
            }
            val reply = buildReply(p, ihl, answer)
            synchronized(out) { out.write(reply) }
        } catch (_: Exception) {
        }
    }

    private fun parseName(q: ByteArray): String? {
        val sb = StringBuilder()
        var i = 12
        while (i < q.size) {
            val len = q[i].toInt() and 0xFF
            if (len == 0) break
            if (len and 0xC0 != 0 || i + 1 + len > q.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(q, i + 1, len, Charsets.US_ASCII))
            i += len + 1
        }
        return sb.toString()
    }

    private fun nxdomain(q: ByteArray): ByteArray {
        val r = q.copyOf()
        r[2] = (0x80 or (q[2].toInt() and 0x01)).toByte() // QR=1, сохраняем RD
        r[3] = 0x83.toByte()                              // RA=1, RCODE=3 (NXDOMAIN)
        r[6] = 0; r[7] = 0; r[8] = 0; r[9] = 0; r[10] = 0; r[11] = 0 // нет ответов
        return r
    }

    private fun forward(q: ByteArray): ByteArray? {
        DatagramSocket().use { s ->
            protect(s) // чтобы запрос ушёл мимо VPN, а не зациклился
            s.soTimeout = 4000
            val addr = InetAddress.getByName(UPSTREAM)
            s.send(DatagramPacket(q, q.size, addr, 53))
            val rb = ByteArray(4096)
            val rp = DatagramPacket(rb, rb.size)
            s.receive(rp)
            return rb.copyOf(rp.length)
        }
    }

    /** Собирает IPv4+UDP пакет-ответ, меняя местами адреса и порты. */
    private fun buildReply(req: ByteArray, ihl: Int, dns: ByteArray): ByteArray {
        val total = 20 + 8 + dns.size
        val r = ByteArray(total)
        r[0] = 0x45; r[8] = 64; r[9] = 17
        r[2] = (total shr 8).toByte(); r[3] = total.toByte()
        System.arraycopy(req, 16, r, 12, 4) // src = бывший dst
        System.arraycopy(req, 12, r, 16, 4) // dst = бывший src
        var sum = 0
        for (i in 0 until 20 step 2) sum += ((r[i].toInt() and 0xFF) shl 8) or (r[i + 1].toInt() and 0xFF)
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        val ck = sum.inv() and 0xFFFF
        r[10] = (ck shr 8).toByte(); r[11] = ck.toByte()
        System.arraycopy(req, ihl + 2, r, 20, 2)     // src port = бывший dst port
        System.arraycopy(req, ihl, r, 22, 2)         // dst port = бывший src port
        val ulen = 8 + dns.size
        r[24] = (ulen shr 8).toByte(); r[25] = ulen.toByte()
        // контрольная сумма UDP = 0 (допустима для IPv4)
        System.arraycopy(dns, 0, r, 28, dns.size)
        return r
    }
}
