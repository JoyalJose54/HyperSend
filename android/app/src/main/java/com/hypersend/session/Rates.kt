package com.hypersend.session

import java.io.File

data class IncomingOffer(val deviceName: String, val code: String, val isSpeedTest: Boolean, val files: List<ManifestEntry>, val totalBytes: Long)
data class Progress(val done: Long, val total: Long, val currentMBps: Double, val averageMBps: Double, val seconds: Double)
/** Speeds are decimal megabytes per second, the unit used by link speeds. */
data class TransferResult(val bytes: Long, val seconds: Double, val savedFiles: List<File> = emptyList()) {
    val mbps get() = if (seconds > 0) bytes / 1e6 / seconds else 0.0
}

/** Speed over a sliding two-second window plus the overall average. */
class RateMeter {
    private var t0 = 0L
    private val window = ArrayDeque<Pair<Double, Long>>()
    @Synchronized fun start() { if (t0 == 0L) t0 = System.nanoTime() }
    val seconds: Double @Synchronized get() = if (t0 == 0L) 0.0 else (System.nanoTime() - t0) / 1e9
    @Synchronized fun sample(moved: Long, done: Long, total: Long): Progress {
        val t = seconds; window.addLast(t to moved)
        while (window.size > 2 && t - window.first().first > 2) window.removeFirst()
        val (a, b) = window.first()
        return Progress(done, total, if (t - a > 0.05) (moved - b) / 1e6 / (t - a) else 0.0, if (t > 0.05) moved / 1e6 / t else 0.0, t)
    }
}

/** A value or an error, set once. */
internal class Latch<T> {
    private val gate = java.util.concurrent.CountDownLatch(1)
    private val r = java.util.concurrent.atomic.AtomicReference<Result<T>?>()
    fun ok(v: T) { if (r.compareAndSet(null, Result.success(v))) gate.countDown() }
    fun fail(e: Throwable) { if (r.compareAndSet(null, Result.failure(e))) gate.countDown() }
    val isSet get() = r.get() != null
    fun await(ms: Long): Boolean = gate.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
    fun get(): T { gate.await(); return r.get()!!.getOrThrow() }
}
internal fun daemon(name: String, body: () -> Unit) = kotlin.concurrent.thread(isDaemon = true, name = name, block = body)
