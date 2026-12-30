package dev.sendspintv.crypto

import org.bouncycastle.math.ec.rfc7748.X25519Field
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * CPACE-X25519-SHA512 (draft-irtf-cfrg-cpace-21) with explicit Mutual Confirmation Flow (MCF)
 * for Sendspin dynamic pairing code authentication.
 */
object CPaceX25519 {
    private const val DSI = "CPace255"
    private const val DSI_ISK = "CPace255_ISK"
    private const val S_IN_BYTES = 128
    private const val CURVE_A = 486662

    private val AD_SERVER = "server".encodeToByteArray()
    private val AD_CLIENT = "client".encodeToByteArray()
    private val SID_LABEL = "sendspin-pair-pake-v1".encodeToByteArray()
    private val WRAP_PSK_LABEL = "sendspin-pair-psk-wrap-v1".encodeToByteArray()
    private val WRAP_NONCE_LABEL = "sendspin-pair-nonce-wrap-v1".encodeToByteArray()

    fun buildSid(handshakeHash: ByteArray, pairingIndex: Int, round: Int): ByteArray {
        require(handshakeHash.size == 32)
        val buf = ByteBuffer.allocate(SID_LABEL.size + 32 + 4 + 4).order(ByteOrder.BIG_ENDIAN)
        buf.put(SID_LABEL)
        buf.put(handshakeHash)
        buf.putInt(pairingIndex)
        buf.putInt(round)
        return buf.array()
    }

    fun leb128(value: Int): ByteArray {
        require(value >= 0)
        var rem = value
        val out = ByteArrayOutputStream()
        do {
            var b = rem and 0x7F
            rem = rem ushr 7
            if (rem != 0) b = b or 0x80
            out.write(b)
        } while (rem != 0)
        return out.toByteArray()
    }

    fun prependLen(data: ByteArray): ByteArray = leb128(data.size) + data

    fun lvCat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) {
            out.write(prependLen(p))
        }
        return out.toByteArray()
    }

    fun generatorString(prs: ByteArray, ci: ByteArray, sid: ByteArray): ByteArray {
        val dsi = DSI.encodeToByteArray()
        val zpadLen = maxOf(0, S_IN_BYTES - prependLen(prs).size - prependLen(dsi).size - 1)
        return lvCat(dsi, prs, ByteArray(zpadLen), ci, sid)
    }

    fun calculateGenerator(prs: ByteArray, ci: ByteArray, sid: ByteArray): ByteArray {
        val u = CryptoPrimitives.sha512(generatorString(prs, ci, sid)).copyOf(32)
        u[31] = (u[31].toInt() and 0x7F).toByte()
        return mapToCurveElligator2(u)
    }

    fun mapToCurveElligator2(u: ByteArray): ByteArray {
        require(u.size == 32)
        val uf = X25519Field.create()
        X25519Field.decode(u, 0, uf)

        val a = X25519Field.create().apply { this[0] = CURVE_A }
        val one = X25519Field.create().also { X25519Field.one(it) }
        val zero = X25519Field.create()

        // tv1 = 2 * u^2
        val tv1 = X25519Field.create()
        X25519Field.sqr(uf, tv1)
        X25519Field.add(tv1, tv1, tv1)

        // if tv1 == -1 then tv1 = 0
        val tv1PlusOne = X25519Field.create()
        X25519Field.add(tv1, one, tv1PlusOne)
        X25519Field.normalize(tv1PlusOne)
        val e1 = X25519Field.isZero(tv1PlusOne)
        X25519Field.cmov(e1, zero, 0, tv1, 0)

        // x1 = -A / (1 + tv1)
        val denom = X25519Field.create()
        X25519Field.add(tv1, one, denom)
        val invDenom = X25519Field.create()
        X25519Field.inv(denom, invDenom)
        val x1 = X25519Field.create()
        X25519Field.mul(a, invDenom, x1)
        X25519Field.negate(x1, x1)

        // gx1 = x1^3 + A*x1^2 + x1
        val gx1 = X25519Field.create()
        X25519Field.add(x1, a, gx1)
        X25519Field.mul(gx1, x1, gx1)
        X25519Field.add(gx1, one, gx1)
        X25519Field.mul(gx1, x1, gx1)

        // x2 = -x1 - A
        val x2 = X25519Field.create()
        X25519Field.negate(x1, x2)
        X25519Field.sub(x2, a, x2)

        val sqrtOut = X25519Field.create()
        val isSquare = X25519Field.sqrtRatioVar(gx1, one, sqrtOut)

        val x = X25519Field.create()
        X25519Field.copy(x2, 0, x, 0)
        X25519Field.cmov(if (isSquare) -1 else 0, x1, 0, x, 0)
        X25519Field.normalize(x)

        val out = ByteArray(32)
        X25519Field.encode(x, out, 0)
        return out
    }

    fun scalarMultVfy(scalar: ByteArray, point: ByteArray): ByteArray? {
        if (scalar.size != 32 || point.size != 32) return null
        val res = CryptoPrimitives.x25519ScalarMult(scalar, point)
        return if (CryptoPrimitives.isAllZero(res)) null else res
    }

    fun deriveIsk(
        sid: ByteArray,
        k: ByteArray,
        ya: ByteArray,
        yb: ByteArray,
    ): ByteArray {
        val transcript = lvCat(ya, AD_SERVER) + lvCat(yb, AD_CLIENT)
        return CryptoPrimitives.sha512(
            lvCat(DSI_ISK.encodeToByteArray(), sid, k),
            transcript,
        )
    }

    fun macKey(sid: ByteArray, isk: ByteArray): ByteArray =
        CryptoPrimitives.sha512("CPaceMac".encodeToByteArray(), sid, isk)

    fun serverMcfTag(macKey: ByteArray, ya: ByteArray): ByteArray =
        CryptoPrimitives.hmacSha512(macKey, lvCat(ya, AD_SERVER))

    fun clientMcfTag(macKey: ByteArray, yb: ByteArray): ByteArray =
        CryptoPrimitives.hmacSha512(macKey, lvCat(yb, AD_CLIENT))

    fun wrapLongTermPsk(sid: ByteArray, isk: ByteArray, psk: ByteArray): ByteArray =
        wrapSecret(WRAP_PSK_LABEL, sid, isk, psk)

    fun wrapNonceB(sid: ByteArray, isk: ByteArray, nonceB: ByteArray): ByteArray =
        wrapSecret(WRAP_NONCE_LABEL, sid, isk, nonceB)

    fun unwrapLongTermPsk(sid: ByteArray, isk: ByteArray, wrapped: ByteArray): ByteArray =
        unwrapSecret(WRAP_PSK_LABEL, sid, isk, wrapped)

    fun unwrapNonceB(sid: ByteArray, isk: ByteArray, wrapped: ByteArray): ByteArray =
        unwrapSecret(WRAP_NONCE_LABEL, sid, isk, wrapped)

    private fun wrapSecret(label: ByteArray, sid: ByteArray, isk: ByteArray, secret32: ByteArray): ByteArray {
        require(secret32.size == 32)
        val kWrap = CryptoPrimitives.sha256(label, sid, isk)
        return CryptoPrimitives.chacha20Poly1305Seal(kWrap, ByteArray(12), ByteArray(0), secret32)
    }

    private fun unwrapSecret(label: ByteArray, sid: ByteArray, isk: ByteArray, wrapped48: ByteArray): ByteArray {
        require(wrapped48.size == 48)
        val kWrap = CryptoPrimitives.sha256(label, sid, isk)
        return CryptoPrimitives.chacha20Poly1305Open(kWrap, ByteArray(12), ByteArray(0), wrapped48)
    }

    data class ResponderRoundResult(
        val yb: ByteArray,
        val isk: ByteArray,
        val expectedServerTag: ByteArray,
        val clientTag: ByteArray,
    )

    /**
     * Runs the responder (client) half of a CPace-X25519-SHA512 round given server share [ya].
     * Returns null if [ya] is malformed or a low-order point (protocol error).
     */
    fun runResponderRound(
        prs: ByteArray,
        sid: ByteArray,
        ya: ByteArray,
        scalarB: ByteArray = CryptoPrimitives.randomBytes(32),
    ): ResponderRoundResult? {
        if (ya.size != 32) return null
        val generator = calculateGenerator(prs, ByteArray(0), sid)
        val yb = scalarMultVfy(scalarB, generator) ?: return null
        val k = scalarMultVfy(scalarB, ya) ?: return null
        val isk = deriveIsk(sid, k, ya, yb)
        val mk = macKey(sid, isk)
        val ta = serverMcfTag(mk, ya)
        val tb = clientMcfTag(mk, yb)
        return ResponderRoundResult(yb = yb, isk = isk, expectedServerTag = ta, clientTag = tb)
    }
}
