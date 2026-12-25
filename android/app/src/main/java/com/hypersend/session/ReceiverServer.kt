package com.hypersend.session

import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

interface ReceiverEvents {
    /** Ask the user and call answer once. */
    fun onOffer(offer: IncomingOffer, answer: (Boolean) -> Unit)
    /** Runs just before data flows, for wake locks. */
    fun onAccepted(offer: IncomingOffer) {}
    fun onProgress(p: Progress)
    fun onFinished(offer: IncomingOffer, result: TransferResult)
    fun onFailed(message: String)
}

/** Listens for the whole life of the app and handles one transfer at a time. */
class ReceiverServer(private val destination: () -> File, private val events: ReceiverEvents, port: Int = Proto.TCP_PORT, private val scratch: File? = null) : AutoCloseable {
    private class Active(val ctl: SecureChannel, val offer: IncomingOffer, val layout: Layout, val maxStreams: Int) {
        @Volatile var store: IncomingStore? = null
        @Volatile var accepted = false
        @Volatile var stopped = false
        @Volatile var heard = System.nanoTime()
        var sessionId = 0L
        var resumed = 0L
        val ids = HashSet<Int>()
        val streams = HashSet<SocketChannel>()
        val acks = ConcurrentLinkedQueue<Int>()
        val meter = RateMeter()
        val moved = AtomicLong()
        val done = Latch<Unit>()
        val answer = Latch<Boolean>()
        fun fail(e: Throwable) { done.fail(e); answer.fail(e) }
        fun stop() { stopped = true; ctl.close(); synchronized(streams) { streams.forEach { runCatching { it.close() } } } }
    }

    private val lock = Any()
    private var active: Active? = null
    @Volatile private var closed = false
    private val listener = ServerSocketChannel.open().apply {
        socket().reuseAddress = true
        // Must be set before bind: the TCP window scale is fixed during the handshake.
        socket().receiveBufferSize = Proto.SOCKET_BUFFER
        try { bind(InetSocketAddress("0.0.0.0", port), 64) } catch (e: Throwable) { close(); throw e }
    }
    val port: Int get() = listener.socket().localPort

    init {
        daemon("hs-accept") {
            while (!closed) {
                val ch = try { listener.accept() } catch (_: Exception) { if (closed) break; Thread.sleep(50); continue }
                daemon("hs-conn") { handle(ch) }
            }
        }
    }

    private fun handle(ch: SocketChannel) {
        try {
            ch.socket().tcpNoDelay = true
            // Strangers that connect and say nothing are dropped.
            val greeted = Latch<Unit>()
            daemon("hs-greet") { if (!greeted.await(Proto.LINK_TIMEOUT_MS)) ch.close() }
            val magic = Net.readExact(ch, 8)
            if (magic.contentEquals(Proto.DAT_MAGIC)) dataStream(ch) { greeted.ok(Unit) }
            else if (magic.contentEquals(Proto.CTL_MAGIC)) control(ch) { greeted.ok(Unit) }
            greeted.ok(Unit)
        } catch (_: Exception) { // A stranger or a dropped stream; the session reports its own failures.
        } finally { runCatching { ch.close() } }
    }

    private fun control(sock: SocketChannel, greeted: () -> Unit) {
        val ch = SecureChannel.asReceiver(sock)
        val (type, r) = ch.receive()
        if (type != Proto.OFFER) return
        val kind = r.u8(); val streams = r.u8(); val chunk = r.i32(); val id = r.raw(16); val name = r.str(); val n = r.i32()
        if (n < 0 || n > r.remaining / 10 || streams !in 1..Proto.MAX_STREAMS) throw TransferException("Malformed offer")
        val files = List(n) { ManifestEntry(r.str(), r.i64()) }
        val layout = Layout(files, chunk); val test = kind == Proto.KIND_SPEED_TEST
        greeted()
        val a = Active(ch, IncomingOffer(name, ch.keys.code, test, files, layout.totalBytes), layout, streams)
        val busy = synchronized(lock) { if (active == null) { active = a; false } else true }
        if (busy) { ch.send(Proto.DECLINE, WireWriter().str("This device is busy with another transfer").bytes()); return }
        var failure: String? = null // reported last, once the next transfer can be accepted
        try {
            val reader = daemon("hs-ctl") { readControl(a) }
            daemon("hs-ack") { pump(a) }
            events.onOffer(a.offer) { a.answer.ok(it) }
            val answered = a.answer.await(Proto.ACCEPT_TIMEOUT_MS)
            if (!answered || !a.answer.get()) {
                ch.send(Proto.DECLINE, WireWriter().str(if (answered) "Declined" else "No one accepted the transfer").bytes())
                if (!answered) failure = "The request timed out"
                reader.join(3000); return
            }
            events.onAccepted(a.offer)
            if (!test) try { a.store = IncomingStore(destination(), layout, id, scratch) } catch (e: Exception) {
                ch.send(Proto.DECLINE, WireWriter().str(e.message ?: "The receiver could not save files").bytes()); reader.join(3000); throw e
            }
            val store = a.store
            if (store != null) for (i in 0 until layout.chunkCount) if (store.map.has(i)) a.resumed += layout.chunkLength(i)
            synchronized(lock) { a.sessionId = java.security.SecureRandom().nextLong(); a.accepted = true }
            val map = store?.map?.toBytes() ?: ByteArray(0)
            ch.send(Proto.ACCEPT, WireWriter().i64(a.sessionId).i32(map.size).raw(map).bytes())
            if (store?.map?.full == true) a.done.ok(Unit)

            a.done.get()
            val secs = a.meter.seconds
            store?.finish()
            flushAcks(a)
            // Counted from the layout: another thread may not have added its last chunk yet.
            val bytes = if (test) a.moved.get() else layout.totalBytes - a.resumed
            ch.send(Proto.COMPLETE, WireWriter().i64(bytes).i64((secs * 1000).toLong()).bytes())
            events.onFinished(a.offer, TransferResult(bytes, secs, store?.savedFiles ?: emptyList()))
            reader.join(3000) // let the sender read our last message first
        } catch (e: Exception) {
            val m = e.message ?: e.javaClass.simpleName
            runCatching { ch.send(Proto.CANCEL, WireWriter().str(if (e is TransferException) m else "The receiver had a problem: $m").bytes()) }
            failure = m
        } finally {
            a.stop()
            for (i in 0 until 100) { if (synchronized(a.streams) { a.streams.isEmpty() }) break; Thread.sleep(20) }
            a.store?.close()
            synchronized(lock) { active = null }
            failure?.let { events.onFailed(it) }
        }
    }

    private fun readControl(a: Active) {
        try {
            while (true) {
                val (t, _) = a.ctl.receive(); a.heard = System.nanoTime()
                if (t == Proto.CANCEL) { a.fail(TransferException("Cancelled by the sender")); return }
                if (t == Proto.END && a.offer.isSpeedTest) a.done.ok(Unit)
            }
        } catch (e: Exception) { a.fail(TransferException("Connection to the sender was lost", e)) }
    }

    private fun pump(a: Active) {
        var beat = 0L
        runCatching {
            while (!a.stopped) {
                Thread.sleep(50)
                val now = System.nanoTime()
                if (flushAcks(a)) beat = now else if (now - beat > 1_000_000_000L) { a.ctl.send(Proto.PING); beat = now }
                if (now - a.heard > Proto.LINK_TIMEOUT_MS * 1_000_000) { a.fail(TransferException("Connection to the sender was lost")); a.ctl.close(); return@runCatching }
                if (a.accepted && a.meter.seconds > 0 && !a.done.isSet) { val m = a.moved.get(); events.onProgress(a.meter.sample(m, a.resumed + m, a.offer.totalBytes)) }
            }
        }
    }

    private fun flushAcks(a: Active): Boolean = synchronized(a.acks) {
        val l = ArrayList<Int>(); while (l.size < 100_000) l += a.acks.poll() ?: break
        if (l.isEmpty()) return false
        val b = ByteBuffer.allocate(4 + 4 * l.size).putInt(l.size); l.forEach { b.putInt(it) }
        a.ctl.send(Proto.ACK, b.array()); true
    }

    private fun dataStream(ch: SocketChannel, greeted: () -> Unit) {
        val head = ByteBuffer.wrap(Net.readExact(ch, 44)); val sid = head.long; val stream = head.int; val auth = ByteArray(32).also { head.get(it) }
        val a = synchronized(lock) { active?.takeIf { it.accepted && it.sessionId == sid } } ?: return
        if (!MessageDigest.isEqual(auth, a.ctl.keys.streamAuth(sid, stream))) return
        // A stream id is a key: accepting one twice would reuse nonces.
        synchronized(a.streams) {
            if (a.stopped || a.streams.size >= a.maxStreams + 4 || !a.ids.add(stream)) return
            a.streams.add(ch)
        }
        greeted()
        try {
            val gcm = GcmStream(a.ctl.keys.derive("hs2 data $stream"), false); val cs = a.layout.chunkSize; val store = a.store
            val h = ByteBuffer.allocate(8); val sealed = ByteBuffer.allocateDirect(cs + Proto.TAG)
            val plain = ByteBuffer.allocateDirect(cs + Proto.TAG)
            while (true) {
                h.clear(); if (!Net.readFull(ch, h)) return
                val chunk = h.getInt(0); val len = h.getInt(4)
                val ok = if (store == null) len in 1..cs else chunk in 0 until a.layout.chunkCount && len == a.layout.chunkLength(chunk)
                if (!ok) throw TransferException("Malformed data from the sender")
                a.meter.start()
                sealed.clear(); sealed.limit(len + Proto.TAG); if (!Net.readFull(ch, sealed)) return
                sealed.flip(); plain.clear(); gcm.run(sealed, plain, h.array()); plain.flip()
                if (store == null) a.moved.addAndGet(len.toLong())
                else if (!store.map.has(chunk)) {
                    try { store.write(chunk, plain) } catch (e: java.nio.channels.ClosedChannelException) { throw e
                    } catch (e: java.io.IOException) { a.fail(TransferException("Could not save the file: ${e.message}", e)); return }
                    if (store.map.set(chunk)) { a.moved.addAndGet(len.toLong()); store.commit(chunk) }
                }
                a.acks.add(chunk)
                if (store?.map?.full == true) a.done.ok(Unit)
            }
        } finally { synchronized(a.streams) { a.streams.remove(ch) } }
    }

    fun cancelCurrent() { synchronized(lock) { active }?.fail(TransferException("Cancelled by the receiver")) }
    override fun close() { closed = true; cancelCurrent(); runCatching { listener.close() } }
}
