package com.hypersend.session

import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

data class SweepPoint(val streams: Int, val mbps: Double)

/** Blocking: call from a background thread. cancel() may be called from any thread. */
class TransferSender(private val host: String, private val deviceName: String, private val port: Int = Proto.TCP_PORT) {
    /** Called with the 6-digit code while waiting for the other person to accept. */
    var onCode: (String) -> Unit = {}
    var onProgress: (Progress) -> Unit = {}
    @Volatile private var cancelled = false
    @Volatile private var canceller: (() -> Unit)? = null

    fun cancel() { cancelled = true; canceller?.let { daemon("hs-cancel", it) } }
    fun send(source: TransferSource, streams: Int = Proto.DEFAULT_STREAMS): TransferResult = run(source, streams, null)

    /**
     * Measures the link with generated data for each stream count. The order is run forwards then
     * backwards so a link that drifts during the test does not favour one setting.
     */
    fun speedTest(counts: List<Int>, secondsEach: Double = 4.0): List<SweepPoint> {
        val s = Sweep(counts + counts.reversed(), secondsEach); run(null, counts.max(), s)
        return s.samples.groupBy { it.streams }.map { (k, v) -> SweepPoint(k, v.map { it.mbps }.average()) }
    }

    private class Sweep(val plan: List<Int>, val each: Double) { val samples = ArrayList<SweepPoint>(); @Volatile var allowed = plan[0] }

    private fun run(src: TransferSource?, wanted: Int, sweep: Sweep?): TransferResult {
        val streams = wanted.coerceIn(1, Proto.MAX_STREAMS); val layout = Layout(src?.files ?: emptyList(), Proto.CHUNK_SIZE)
        if (cancelled) throw TransferCancelled()
        val sock = try { Net.connect(host, port, 5000) } catch (e: Exception) {
            throw TransferException("Could not reach the other device. Make sure HyperSend is open on it and both are on the same network.", e)
        }
        val accepted = Latch<WireReader>(); val done = Latch<Long>()
        // After a cancel the other side hangs up, sometimes before our own cancel is recorded. That is not a lost connection.
        fun fail(e: Throwable) { val why = if (cancelled) TransferCancelled() else e; accepted.fail(why); done.fail(why) }
        val lost = "Connection to the other device was lost. Send again to continue where it stopped."
        val open = java.util.Collections.synchronizedSet(HashSet<SocketChannel>())
        val stop = Latch<Unit>(); val heard = AtomicLong(System.nanoTime())
        val writing = AtomicLongArray(streams); val live = arrayOfNulls<SocketChannel>(streams)
        val queue = ConcurrentLinkedQueue<Int>(); val owner = AtomicIntegerArray(layout.chunkCount); val acked = ChunkMap(layout.chunkCount)
        val moved = AtomicLong(); var resumed = 0L; val meter = RateMeter()
        // Closing the socket also ends a handshake that never answers.
        val greeted = Latch<Unit>(); daemon("hs-greet") { if (!greeted.await(Proto.LINK_TIMEOUT_MS)) sock.close() }
        val ch = try { SecureChannel.asSender(sock) } catch (e: Exception) { sock.close(); throw if (e is TransferException) e else TransferException(lost, e) } finally { greeted.ok(Unit) }
        canceller = { runCatching { ch.send(Proto.CANCEL, WireWriter().str("Cancelled by the sender").bytes()) }; fail(TransferCancelled()) }
        val workers = ArrayList<Thread>()
        try {
            val offer = WireWriter().u8(if (src == null) Proto.KIND_SPEED_TEST else Proto.KIND_FILES).u8(streams).i32(Proto.CHUNK_SIZE)
                .raw(src?.transferId ?: randomBytes(16)).str(deviceName).i32(layout.files.size)
            layout.files.forEach { offer.str(it.path).i64(it.size) }
            ch.send(Proto.OFFER, offer.bytes())
            daemon("hs-ctl") {
                try {
                    while (true) {
                        val (t, r) = ch.receive(); heard.set(System.nanoTime())
                        when (t) {
                            Proto.ACCEPT -> accepted.ok(r)
                            Proto.DECLINE, Proto.CANCEL -> { fail(TransferException(r.str())); return@daemon }
                            Proto.ACK -> repeat(r.i32()) {
                                val c = r.i32()
                                if (src == null) moved.addAndGet(Proto.CHUNK_SIZE.toLong())
                                else if (c in 0 until layout.chunkCount && acked.set(c)) moved.addAndGet(layout.chunkLength(c).toLong())
                            }
                            Proto.COMPLETE -> { done.ok(r.i64()); return@daemon }
                        }
                    }
                } catch (e: Exception) { fail(TransferException(lost, e)) }
            }
            daemon("hs-ping") {
                runCatching {
                    while (!stop.await(1000)) {
                        val now = System.nanoTime(); val limit = Proto.LINK_TIMEOUT_MS * 1_000_000
                        if (now - heard.get() > limit) { fail(TransferException(lost)); ch.close(); return@runCatching }
                        // NIO sockets have no write timeout, so a stuck stream is closed here and its chunks go again.
                        for (i in 0 until streams) { val w = writing.get(i); if (w != 0L && now - w > limit) { writing.set(i, 0); runCatching { live[i]?.close() } } }
                        ch.send(Proto.PING)
                    }
                }
            }
            if (cancelled) throw TransferCancelled()
            onCode(ch.keys.code)
            val ar = accepted.get(); val session = ar.i64(); val map = ar.raw(ar.i32()); val have = ChunkMap(layout.chunkCount, map.takeIf { it.isNotEmpty() })
            for (i in 0 until layout.chunkCount) if (have.has(i)) { acked.set(i); resumed += layout.chunkLength(i) } else queue.add(i)
            val nextId = AtomicInteger(); val failures = AtomicInteger(); meter.start()
            fun finished() = stop.isSet || done.isSet

            fun worker(slot: Int) {
                val plain = ByteBuffer.allocateDirect(Proto.CHUNK_SIZE); val frame = ByteBuffer.allocateDirect(8 + Proto.CHUNK_SIZE + Proto.TAG)
                if (src == null) plain.put(randomBytes(Proto.CHUNK_SIZE))
                while (!finished()) {
                    val id = nextId.incrementAndGet(); var s: SocketChannel? = null
                    try {
                        s = Net.connect(host, port, 5000); open.add(s); live[slot] = s
                        if (finished()) return
                        Net.writeAll(s, ByteBuffer.allocate(52).put(Proto.DAT_MAGIC).putLong(session).putInt(id).put(ch.keys.streamAuth(session, id)).array())
                        val gcm = GcmStream(ch.keys.derive("hs2 data $id"), true)
                        while (!finished()) {
                            var chunk = 0; var len = Proto.CHUNK_SIZE; plain.clear()
                            if (sweep != null) { if (slot >= sweep.allowed) { Thread.sleep(5); continue } }
                            else {
                                // Nothing queued, but a chunk may come back if another stream drops.
                                chunk = queue.poll() ?: run {
                                    Thread.sleep(5)
                                    if (acked.full) return
                                    -1
                                }
                                if (chunk < 0) { if (!s.isOpen) throw java.nio.channels.ClosedChannelException(); continue }
                                owner.set(chunk, id); len = layout.chunkLength(chunk)
                                try {
                                    for (g in layout.segments(chunk)) { plain.limit(g.chunkOffset + g.length); plain.position(g.chunkOffset); src!!.read(g.file, g.fileOffset, plain) }
                                } catch (e: Exception) { fail(TransferException("Could not read the file: ${e.message}", e)); return }
                            }
                            plain.position(0); plain.limit(len)
                            val head = ByteBuffer.allocate(8).putInt(chunk).putInt(len).array()
                            frame.clear(); frame.put(head); gcm.run(plain, frame, head); frame.flip()
                            writing.set(slot, System.nanoTime()); Net.writeAll(s, frame); writing.set(slot, 0)
                        }
                        return
                    } catch (e: Exception) {
                        writing.set(slot, 0)
                        if (finished()) return
                        // Only this stream's unconfirmed chunks go again.
                        for (i in 0 until layout.chunkCount) if (owner.get(i) == id && !acked.has(i)) queue.add(i)
                        if (failures.incrementAndGet() > 40) { fail(TransferException("The connection keeps dropping. Send again to continue where it stopped.", e)); return }
                        Thread.sleep(200)
                    } finally { s?.let { runCatching { it.close() }; open.remove(it) } }
                }
            }
            val count = if (sweep != null) streams else minOf(streams, queue.size)
            for (i in 0 until count) workers += daemon("hs-send") { worker(i) }

            fun report() { val m = moved.get(); onProgress(meter.sample(m, resumed + m, layout.totalBytes)) }
            if (sweep != null) {
                fun hold(s: Double) { val until = meter.seconds + s; while (meter.seconds < until) { if (done.await(100)) done.get(); report() } }
                for (n in sweep.plan) {
                    sweep.allowed = n; hold(1.0) // settle before measuring
                    val m0 = moved.get(); val t0 = meter.seconds; hold(sweep.each)
                    sweep.samples += SweepPoint(n, (moved.get() - m0) / 1e6 / (meter.seconds - t0))
                }
                sweep.allowed = 0; ch.send(Proto.END)
            }
            while (!done.await(200)) report()
            val bytes = done.get(); report()
            return TransferResult(bytes, meter.seconds)
        } finally {
            canceller = null; stop.ok(Unit); ch.close()
            synchronized(open) { open.toList() }.forEach { runCatching { it.close() } }
            workers.forEach { it.join(3000) }
        }
    }

    companion object {
        /** Prefer fewer streams unless more are clearly (3%) faster. */
        fun best(p: List<SweepPoint>): Int { val top = p.maxOf { it.mbps }; return p.filter { it.mbps >= top * 0.97 }.minOf { it.streams } }
    }
}
