package com.hypersend.session

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel

/** Constants shared with the Windows engine (see protocol/PROTOCOL_V2.md). */
object Proto {
    const val TCP_PORT = 5000
    const val UDP_PORT = 5001
    const val CHUNK_SIZE = 1024 * 1024
    const val MAX_STREAMS = 16
    const val DEFAULT_STREAMS = 6
    const val SOCKET_BUFFER = 4 * 1024 * 1024
    const val MAX_CONTROL_FRAME = 32 * 1024 * 1024
    const val LINK_TIMEOUT_MS = 15_000L
    const val ACCEPT_TIMEOUT_MS = 120_000L
    const val TAG = 16

    val CTL_MAGIC = "HS_CTL2\u0000".toByteArray(Charsets.US_ASCII)
    val DAT_MAGIC = "HS_DAT2\u0000".toByteArray(Charsets.US_ASCII)

    const val OFFER = 1
    const val ACCEPT = 2
    const val DECLINE = 3
    const val ACK = 4
    const val COMPLETE = 5
    const val CANCEL = 6
    const val END = 7
    const val PING = 8
    const val KIND_FILES = 0
    const val KIND_SPEED_TEST = 1
}

open class TransferException(message: String, cause: Throwable? = null) : IOException(message, cause)
class TransferCancelled : TransferException("Cancelled")

class WireWriter {
    private val out = ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v) }
    fun i32(v: Int) = apply { out.write(ByteBuffer.allocate(4).putInt(v).array()) }
    fun i64(v: Long) = apply { out.write(ByteBuffer.allocate(8).putLong(v).array()) }
    fun raw(v: ByteArray) = apply { out.write(v) }
    fun str(s: String) = apply {
        val b = s.toByteArray(Charsets.UTF_8)
        if (b.size > 0xFFFF) throw TransferException("Name is too long")
        out.write(b.size shr 8); out.write(b.size); out.write(b)
    }
    fun bytes(): ByteArray = out.toByteArray()
}

class WireReader(bytes: ByteArray) {
    private val b = ByteBuffer.wrap(bytes)
    val remaining get() = b.remaining()
    private fun need(n: Int) { if (n < 0 || n > b.remaining()) throw TransferException("Malformed message from the other device") }
    fun u8(): Int { need(1); return b.get().toInt() and 0xFF }
    fun i32(): Int { need(4); return b.int }
    fun i64(): Long { need(8); return b.long }
    fun raw(n: Int): ByteArray { need(n); return ByteArray(n).also { b.get(it) } }
    fun str(): String { need(2); return String(raw(b.short.toInt() and 0xFFFF), Charsets.UTF_8) }
}

internal object Net {
    fun connect(host: String, port: Int, timeoutMs: Int): SocketChannel {
        val ch = SocketChannel.open()
        try {
            val s = ch.socket()
            s.tcpNoDelay = true
            s.sendBufferSize = Proto.SOCKET_BUFFER
            s.connect(InetSocketAddress(host, port), timeoutMs)
            return ch
        } catch (e: Throwable) { ch.close(); throw e }
    }

    fun writeAll(ch: SocketChannel, b: ByteBuffer) { while (b.hasRemaining()) ch.write(b) }
    fun writeAll(ch: SocketChannel, b: ByteArray) = writeAll(ch, ByteBuffer.wrap(b))

    /** Fills the buffer. Returns false only on a clean end before the first byte. */
    fun readFull(ch: SocketChannel, b: ByteBuffer): Boolean {
        val start = b.position()
        while (b.hasRemaining()) {
            if (ch.read(b) < 0) { if (b.position() == start) return false; throw EOFException("Connection closed unexpectedly") }
        }
        return true
    }

    fun readExact(ch: SocketChannel, n: Int): ByteArray {
        val b = ByteBuffer.allocate(n)
        if (n > 0 && !readFull(ch, b)) throw TransferException("The other device closed the connection")
        return b.array()
    }
}
