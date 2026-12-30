package dev.sendspintv.crypto

import java.math.BigInteger

/**
 * Sendspin pairing token encoding/decoding (RFC 4648 base32 with `2 <-> 9` transliteration)
 * and dynamic pairing code derivation.
 */
object PairingToken {
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val COMMIT_LABEL = "sendspin-pair-commit-v1".encodeToByteArray()
    private val DERIVE_LABEL = "sendspin-pairing-code-derive-v1".encodeToByteArray()
    private val ONE_MILLION = BigInteger.valueOf(1_000_000L)

    /**
     * Encodes a version-0 pairing token: `SP:0` + base32(`clientKey || pairingPsk`) with `2 -> 9`.
     */
    fun encodeVersion0(clientPublicKey: ByteArray, pairingPsk: ByteArray): String {
        require(clientPublicKey.size == 32)
        require(pairingPsk.size == 32)
        val payload = ByteArray(64)
        System.arraycopy(clientPublicKey, 0, payload, 0, 32)
        System.arraycopy(pairingPsk, 0, payload, 32, 32)
        return "SP:0" + encodeBody(payload)
    }

    /**
     * Encodes a version-1 dynamic QR pairing token: `SP:1` + base32(`code24`) with `2 -> 9`.
     */
    fun encodeVersion1(code24: ByteArray): String {
        require(code24.size == 24)
        return "SP:1" + encodeBody(code24)
    }

    /**
     * Derives the raw 24-byte dynamic pairing code for `qr_code` emission format:
     * `digest[0..23]` of `SHA-256("sendspin-pairing-code-derive-v1" || h || nonceA || nonceB)`.
     */
    fun deriveDynamicQrCodeBytes(handshakeHash: ByteArray, nonceA: ByteArray, nonceB: ByteArray): ByteArray {
        require(handshakeHash.size == 32)
        require(nonceA.size == 32)
        require(nonceB.size == 32)
        return CryptoPrimitives.sha256(DERIVE_LABEL, handshakeHash, nonceA, nonceB).copyOf(24)
    }

    internal fun encodeBody(payload: ByteArray): String {
        val sb = StringBuilder((payload.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (b in payload) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                val idx = (buffer ushr bitsLeft) and 0x1F
                val ch = BASE32_ALPHABET[idx]
                sb.append(if (ch == '2') '9' else ch)
            }
        }
        if (bitsLeft > 0) {
            val idx = (buffer shl (5 - bitsLeft)) and 0x1F
            val ch = BASE32_ALPHABET[idx]
            sb.append(if (ch == '2') '9' else ch)
        }
        return sb.toString()
    }

    fun computeCommitB(nonceB: ByteArray): ByteArray {
        require(nonceB.size == 32)
        return CryptoPrimitives.sha256(COMMIT_LABEL, nonceB)
    }

    /**
     * Derives the 6-digit dynamic pairing code string (contiguous, zero-padded, e.g. "042819").
     */
    fun deriveDynamicDigits(handshakeHash: ByteArray, nonceA: ByteArray, nonceB: ByteArray): String {
        require(handshakeHash.size == 32)
        require(nonceA.size == 32)
        require(nonceB.size == 32)
        val digest = CryptoPrimitives.sha256(DERIVE_LABEL, handshakeHash, nonceA, nonceB)
        val unsigned = BigInteger(1, digest)
        val codeInt = unsigned.mod(ONE_MILLION).toInt()
        return codeInt.toString().padStart(6, '0')
    }

    fun formatDigitsForDisplay(digits6: String): String =
        if (digits6.length == 6) "${digits6.substring(0, 3)}-${digits6.substring(3, 6)}" else digits6
}
