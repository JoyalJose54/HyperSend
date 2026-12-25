package com.hypersend.session

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SessionTest {
    private lateinit var root: File
    private val src get() = File(root, "src")
    private val dst get() = File(root, "dst")
    private val results = LinkedBlockingQueue<Any>()
    private var accept = true
    private fun server() = ReceiverServer({ dst }, object : ReceiverEvents {
        override fun onOffer(offer: IncomingOffer, answer: (Boolean) -> Unit) = answer(accept)
        override fun onProgress(p: Progress) {}
        override fun onFinished(offer: IncomingOffer, result: TransferResult) { results.add(result) }
        override fun onFailed(message: String) { results.add(message) }
    }, 0, File(root, "scratch"))
    private fun make(path: String, size: Int) = File(src, path).apply { parentFile!!.mkdirs(); writeBytes(randomBytes(size)) }

    @Before fun setUp() { root = java.nio.file.Files.createTempDirectory("hs2k").toFile(); src.mkdirs(); dst.mkdirs() }
    @After fun tearDown() { root.deleteRecursively() }

    @Test fun filesFoldersAndEmptyFilesArrive() {
        make("video.mp4", 9_876_543); make("empty.txt", 0); repeat(200) { make("photos/a${it % 4}/$it.jpg", it * 41) }
        server().use { srv -> FolderSource(src).use { TransferSender("127.0.0.1", "t", srv.port).send(it) } }
        assertEquals(202, (results.poll(10, TimeUnit.SECONDS) as TransferResult).savedFiles.size)
        src.walk().filter { it.isFile }.forEach { assertArrayEquals(it.readBytes(), File(dst, it.relativeTo(src).path).readBytes()) }
    }

    @Test fun existingFilesAndClashingNamesAreKept() {
        File(dst, "note.txt").writeText("mine"); File(dst, "set").mkdirs(); File(dst, "set/a.txt").writeText("mine")
        make("note.txt", 100); repeat(12) { make("set/$it.txt", 50 + it) }; make("set/a.txt", 60)
        server().use { srv -> FolderSource(src).use { TransferSender("127.0.0.1", "t", srv.port).send(it) } }
        assertEquals(14, (results.poll(10, TimeUnit.SECONDS) as TransferResult).savedFiles.toSet().size)
        assertEquals("mine", File(dst, "note.txt").readText()); assertEquals("mine", File(dst, "set/a.txt").readText())
        assertArrayEquals(File(src, "note.txt").readBytes(), File(dst, "note (1).txt").readBytes())
        assertArrayEquals(File(src, "set/a.txt").readBytes(), File(dst, "set (1)/a.txt").readBytes())
    }

    @Test fun declineReachesTheSender() {
        make("a", 10); accept = false
        server().use { srv ->
            val e = assertThrows(TransferException::class.java) { FolderSource(src).use { TransferSender("127.0.0.1", "t", srv.port).send(it) } }
            assertEquals("Declined", e.message)
        }
    }

    @Test fun cancelledTransferResumes() {
        val f = make("big.bin", 40_000_000)
        server().use { srv ->
            val tx = TransferSender("127.0.0.1", "t", srv.port); val n = AtomicInteger()
            FolderSource(src).use { s ->
                s.onRead = { if (n.incrementAndGet() == 20) tx.cancel(); Thread.sleep(20) }
                assertThrows(TransferCancelled::class.java) { tx.send(s, 4) }
            }
            assertEquals("Cancelled by the sender", results.poll(10, TimeUnit.SECONDS)); assertFalse(File(dst, "big.bin").exists())
        }
        server().use { srv -> FolderSource(src).use { TransferSender("127.0.0.1", "t", srv.port).send(it) } }
        assertTrue((results.poll(10, TimeUnit.SECONDS) as TransferResult).bytes in 1..38_000_000)
        assertArrayEquals(f.readBytes(), File(dst, "big.bin").readBytes())
    }

    @Test fun smallFilesResumeAndLeaveNothingBehind() {
        repeat(300) { make("set/$it.jpg", 200_000 + it) }
        server().use { srv ->
            val tx = TransferSender("127.0.0.1", "t", srv.port); val n = AtomicInteger()
            FolderSource(src).use { s -> s.onRead = { if (n.incrementAndGet() == 150) tx.cancel(); Thread.sleep(2) }; assertThrows(TransferCancelled::class.java) { tx.send(s, 4) } }
            results.poll(10, TimeUnit.SECONDS); assertFalse(File(dst, "set").exists())
        }
        server().use { srv -> FolderSource(src).use { TransferSender("127.0.0.1", "t", srv.port).send(it) } }
        val r = results.poll(10, TimeUnit.SECONDS) as TransferResult
        assertEquals(300, r.savedFiles.size); assertTrue("resumed", r.bytes < 60_000_000)
        repeat(300) { assertArrayEquals(File(src, "set/$it.jpg").readBytes(), File(dst, "set/$it.jpg").readBytes()) }
        assertEquals(0, File(root, "scratch").list()!!.size); assertEquals(0, File(dst, ".incoming").list()!!.size)
    }

    @Test fun cancelIsNeverReportedAsALostConnection() {
        server().use { srv ->
            repeat(40) {
                src.listFiles()!!.forEach { f -> f.delete() }; make("big$it.bin", 20_000_000) // a new file, so nothing resumes
                val tx = TransferSender("127.0.0.1", "t", srv.port); val n = AtomicInteger()
                FolderSource(src).use { s -> s.onRead = { if (n.incrementAndGet() == 5) tx.cancel(); Thread.sleep(3) }; assertThrows("round $it", TransferCancelled::class.java) { tx.send(s, 4) } }
                results.poll(10, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun namesAreMadeSafe() {
        assertEquals("Shot 10_30_.png", SafeNames.clean("Shot 10:30?.png")); assertEquals("_CON.txt", SafeNames.clean("CON.txt"))
        for (p in listOf("../x", "a/../../x", "..\\x")) assertThrows(TransferException::class.java) { SafeNames.clean(p) }
    }

    @Test fun speedTestReportsEachSetting() {
        server().use { srv -> val r = TransferSender("127.0.0.1", "t", srv.port).speedTest(listOf(1, 4), 0.3); assertEquals(listOf(1, 4), r.map { it.streams }); assertTrue(r.all { it.mbps > 20 }) }
        assertEquals(0, dst.list()!!.size)
    }
}
