package com.hypersend.session

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
internal fun hmac(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
internal fun randomBytes(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

/**
 * Ephemeral P-256 key exchange with a commitment, so a man in the middle cannot
 * steer the 6-digit code both users compare. Every session has fresh keys.
 */
class SessionKeys(shared: ByteArray, commit: ByteArray, pubR: ByteArray, nonceR: ByteArray, pubS: ByteArray, nonceS: ByteArray) {
    private val transcript = sha256(commit + pubR + nonceR + pubS + nonceS)
    private val prk = hmac(nonceS + nonceR, shared) // HKDF-Extract
    val code: String = String.format(java.util.Locale.US, "%06d", (ByteBuffer.wrap(derive("hs2 sas")).int and 0x7fffffff) % 1_000_000)

    /** HKDF-Expand for one 32-byte block. */
    fun derive(label: String): ByteArray = hmac(prk, label.toByteArray(Charsets.UTF_8) + transcript + byteArrayOf(1))
    fun streamAuth(sessionId: Long, stream: Int): ByteArray =
        hmac(derive("hs2 auth"), ByteBuffer.allocate(12).putLong(sessionId).putInt(stream).array())
}

/** AES-256-GCM with a counter nonce. One instance per key and direction. */
class GcmStream(key: ByteArray, private val seal: Boolean) {
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val spec = SecretKeySpec(key, "AES")
    private var counter = 0L

    /** Seals or opens `input` into `output`; the tag follows the ciphertext. */
    fun run(input: ByteBuffer, output: ByteBuffer, aad: ByteArray) {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter++).array()
        cipher.init(if (seal) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, spec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        cipher.doFinal(input, output)
    }
}

/** Encrypted, ordered message channel used for the offer, acks and completion. */
class SecureChannel private constructor(val socket: SocketChannel, val keys: SessionKeys, sender: Boolean) : AutoCloseable {
    private val tx = GcmStream(keys.derive(if (sender) "hs2 ctl s2r" else "hs2 ctl r2s"), true)
    private val rx = GcmStream(keys.derive(if (sender) "hs2 ctl r2s" else "hs2 ctl s2r"), false)
    private val txLock = Any()

    fun send(type: Int, body: ByteArray = ByteArray(0)) {
        val head = ByteBuffer.allocate(4).putInt(1 + body.size + Proto.TAG).array()
        val frame = ByteBuffer.allocate(4 + 1 + body.size + Proto.TAG)
        frame.put(head)
        synchronized(txLock) {
            tx.run(ByteBuffer.wrap(byteArrayOf(type.toByte()) + body), frame, head)
            frame.flip()
            Net.writeAll(socket, frame)
        }
    }

    fun receive(): Pair<Int, WireReader> {
        val head = Net.readExact(socket, 4)
        val n = ByteBuffer.wrap(head).int
        if (n < Proto.TAG + 1 || n > Proto.MAX_CONTROL_FRAME) throw TransferException("Malformed message from the other device")
        val sealed = Net.readExact(socket, n)
        val plain = ByteBuffer.allocate(n)
        try { rx.run(ByteBuffer.wrap(sealed), plain, head) }
        catch (e: java.security.GeneralSecurityException) { throw TransferException("Message failed its security check", e) }
        val p = plain.array()
        return (p[0].toInt() and 0xFF) to WireReader(p.copyOfRange(1, plain.position()))
    }

    override fun close() { runCatching { socket.close() } }

    companion object {
        fun asSender(ch: SocketChannel): SecureChannel {
            val kp = newKey(); val pub = export(kp); val nonce = randomBytes(16); val commit = sha256(pub + nonce)
            Net.writeAll(ch, Proto.CTL_MAGIC + commit)
            val peerPub = Net.readExact(ch, 65); val peerNonce = Net.readExact(ch, 16)
            Net.writeAll(ch, pub + nonce)
            return SecureChannel(ch, SessionKeys(agree(kp, peerPub), commit, peerPub, peerNonce, pub, nonce), true)
        }

        /** The caller has already consumed the 8-byte magic. */
        fun asReceiver(ch: SocketChannel): SecureChannel {
            val commit = Net.readExact(ch, 32)
            val kp = newKey(); val pub = export(kp); val nonce = randomBytes(16)
            Net.writeAll(ch, pub + nonce)
            val peerPub = Net.readExact(ch, 65); val peerNonce = Net.readExact(ch, 16)
            if (!MessageDigest.isEqual(commit, sha256(peerPub + peerNonce)))
                throw TransferException("Security check failed: the other device changed its key")
            return SecureChannel(ch, SessionKeys(agree(kp, peerPub), commit, pub, nonce, peerPub, peerNonce), false)
        }

        private fun newKey(): KeyPair = KeyPairGenerator.getInstance("EC").run { initialize(ECGenParameterSpec("secp256r1")); generateKeyPair() }

        private fun fixed(v: BigInteger): ByteArray {
            val b = v.toByteArray(); val out = ByteArray(32); val n = minOf(32, b.size)
            System.arraycopy(b, b.size - n, out, 32 - n, n); return out
        }

        private fun export(kp: KeyPair): ByteArray { val w = (kp.public as ECPublicKey).w; return byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY) }

        private fun agree(kp: KeyPair, peer: ByteArray): ByteArray {
            val x = BigInteger(1, peer.copyOfRange(1, 33)); val y = BigInteger(1, peer.copyOfRange(33, 65))
            val params = AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java) }
            val p = (params.curve.field as ECFieldFp).p
            val onCurve = x < p && y < p && y.multiply(y).mod(p) == x.pow(3).add(params.curve.a.multiply(x)).add(params.curve.b).mod(p)
            if (peer[0].toInt() != 4 || !onCurve) throw TransferException("Invalid key from the other device")
            val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
            return KeyAgreement.getInstance("ECDH").run { init(kp.private); doPhase(pub, true); generateSecret() }
        }
    }
}
