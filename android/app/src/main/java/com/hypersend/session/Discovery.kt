package com.hypersend.session

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

data class Peer(val id: String, val name: String, val kind: String, val host: String, val port: Int, val link: String, val rank: Int)

/** Finds devices with HyperSend open, on every link at once: Wi-Fi, hotspot or USB tethering. */
class Discovery(private val id: String, name: String, kind: String, tcpPort: Int = Proto.TCP_PORT, private val udpPort: Int = Proto.UDP_PORT) : AutoCloseable {
    @Volatile private var closed = false
    private val server = runCatching { DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress("0.0.0.0", udpPort)) } }.getOrNull()
    val visible get() = server != null

    init {
        val reply = "HS2!\n$id\n${name.replace('\n', ' ')}\n$kind\n$tcpPort".toByteArray()
        if (server != null) daemon("hs-visible") {
            val p = DatagramPacket(ByteArray(1024), 1024)
            while (!closed) try {
                p.length = 1024; server.receive(p)
                val m = String(p.data, 0, p.length).split('\n')
                if (m[0] == "HS2?" && m.size > 1 && m[1] != id) server.send(DatagramPacket(reply, reply.size, p.socketAddress))
            } catch (_: Exception) { if (!closed) Thread.sleep(50) }
        }
    }

    /** One blocking round of searching. Each device appears once, on its fastest link. */
    fun scan(waitMs: Int = 700, extraTargets: List<String> = emptyList()): List<Peer> {
        val found = java.util.concurrent.ConcurrentLinkedQueue<Peer>(); val ask = "HS2?\n$id".toByteArray()
        links().map { l ->
            daemon("hs-scan") {
                runCatching {
                    DatagramSocket(InetSocketAddress(l.address, 0)).use { u ->
                        u.broadcast = true
                        for (t in (l.targets + extraTargets.map { InetAddress.getByName(it) }).distinct()) runCatching { u.send(DatagramPacket(ask, ask.size, t, udpPort)) }
                        val end = System.nanoTime() + waitMs * 1_000_000L; val p = DatagramPacket(ByteArray(1024), 1024)
                        while (true) {
                            val left = ((end - System.nanoTime()) / 1_000_000).toInt(); if (left <= 0) break
                            u.soTimeout = left; p.length = 1024
                            try { u.receive(p) } catch (_: SocketTimeoutException) { break }
                            val m = String(p.data, 0, p.length).split('\n'); val port = m.getOrNull(4)?.toIntOrNull() ?: continue
                            if (m[0] == "HS2!" && m[1] != id && port in 1..65535) found += Peer(m[1], m[2], m[3], p.address.hostAddress!!, port, l.name, l.rank)
                        }
                    }
                }
            }
        }.forEach { it.join(waitMs + 1000L) }
        return found.groupBy { it.id }.map { (_, v) -> v.maxBy { it.rank } }.sortedBy { it.name }
    }

    private class Link(val address: InetAddress, val targets: List<InetAddress>, val name: String, val rank: Int)
    private fun links(): List<Link> = NetworkInterface.getNetworkInterfaces().toList().filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }.flatMap { ni ->
        val n = ni.name.lowercase()
        if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun")) return@flatMap emptyList() // mobile data and VPN
        val usb = n.startsWith("rndis") || n.startsWith("ncm") || n.startsWith("usb"); val wifi = n.contains("wlan") || n.startsWith("ap") || n.startsWith("p2p")
        ni.interfaceAddresses.filter { it.address is Inet4Address }.map { a ->
            Link(a.address, listOfNotNull(a.broadcast, InetAddress.getByName("255.255.255.255")), if (usb) "USB" else if (wifi) "Wi-Fi" else "Network", if (usb) 3 else if (wifi) 2 else 1)
        }
    }

    override fun close() { closed = true; server?.close() }
}
