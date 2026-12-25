package com.hypersend.session

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Test source: every file under a folder. */
class FolderSource(private val root: File) : TransferSource {
    private val list = root.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
    private val open = ConcurrentHashMap<Int, RandomAccessFile>()
    override val files = list.map { ManifestEntry(it.relativeTo(root).path.replace('\\', '/'), it.length()) }
    override val transferId = sha256(files.toString().toByteArray()).copyOf(16)
    @Volatile var onRead: () -> Unit = {}
    override fun read(file: Int, offset: Long, dest: ByteBuffer) {
        onRead(); val ch = open.computeIfAbsent(file) { RandomAccessFile(list[it], "r") }.channel; var at = offset
        while (dest.hasRemaining()) { val n = ch.read(dest, at); check(n > 0); at += n }
    }
    override fun close() { open.values.forEach { it.close() } }
}

/** Command-line peer used to check this engine against the Windows one. */
object InteropPeer {
    @JvmStatic fun main(a: Array<String>) {
        when (a[0]) {
            "recv" -> {
                val left = java.util.concurrent.CountDownLatch(a[3].toInt())
                ReceiverServer({ File(a[1]) }, object : ReceiverEvents {
                    override fun onOffer(offer: IncomingOffer, answer: (Boolean) -> Unit) { println("CODE ${offer.code}"); answer(true) }
                    override fun onProgress(p: Progress) {}
                    override fun onFinished(offer: IncomingOffer, result: TransferResult) { println("OK ${result.bytes} ${"%.0f".format(result.mbps)} MB/s"); left.countDown() }
                    override fun onFailed(message: String) { println("FAIL $message"); left.countDown() }
                }, a[2].toInt()).use { println("READY"); left.await(); Thread.sleep(500) }
            }
            "send" -> FolderSource(File(a[1])).use { s ->
                val r = TransferSender("127.0.0.1", "Kotlin", a[2].toInt()).apply { onCode = { println("CODE $it") } }.send(s)
                println("OK ${r.bytes} ${"%.0f".format(r.mbps)} MB/s")
            }
        }
    }
}
