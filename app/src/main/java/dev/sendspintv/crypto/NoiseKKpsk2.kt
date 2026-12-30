package dev.sendspintv.crypto

import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter

/**
 * Sendspin Noise Protocol implementation for `Noise_KKpsk2_25519_ChaChaPoly_SHA256`.
 *
 * Per Sendspin spec:
 * - Server is always the Noise initiator; client is always the Noise responder.
 * - Initial handshake prologue = raw client/init UTF-8 bytes || raw server/init UTF-8 bytes.
 * - Re-handshake prologue = prior handshake hash `h` (32 bytes).
 * - Message 1 (server -> client): `e, es, ss` + encrypted JSON `{ psk_id, psk_category }` (without PSK).
 * - Message 2 (client -> server): `e, ee, se, psk` + encrypted `{}`.
 */
object SendspinCryptoConstants {
    const val SUITE_CHACHAPOLY = "25519_ChaChaPoly_SHA256"
    const val PROTOCOL_NAME = "Noise_KKpsk2_25519_ChaChaPoly_SHA256"
    const val MAX_NOISE_MESSAGE_BYTES = 65535
    const val AEAD_TAG_BYTES = 16
    const val MAX_TRANSPORT_PLAINTEXT_BYTES = MAX_NOISE_MESSAGE_BYTES - AEAD_TAG_BYTES

    private val PSK_ID_LABEL = "sendspin-psk-id-v1".encodeToByteArray()

    val SENTINEL_PSK: ByteArray =
        CryptoPrimitives.sha256("sendspin-sentinel-psk-v1".encodeToByteArray())

    val SENTINEL_PSK_ID: String = computePskId(SENTINEL_PSK)

    fun computePskId(psk: ByteArray): String {
        require(psk.size == 32) { "PSK must be 32 bytes" }
        return CryptoPrimitives.base64UrlEncode(CryptoPrimitives.sha256(PSK_ID_LABEL, psk))
    }
}

enum class PskCategory(val wireValue: String) {
    LONG_TERM("lt"),
    PAIRING("pr"),
    SENTINEL("sn");

    companion object {
        fun fromWire(value: String): PskCategory? = entries.firstOrNull { it.wireValue == value }
    }
}

class NoiseProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

private const val HASH_LEN = 32
private const val DH_LEN = 32

private fun noiseHkdf(chainingKey: ByteArray, ikm: ByteArray, outputs: Int): List<ByteArray> {
    val tempKey = CryptoPrimitives.hmacSha256(chainingKey, ikm)
    val out1 = CryptoPrimitives.hmacSha256(tempKey, byteArrayOf(0x01))
    val out2 = CryptoPrimitives.hmacSha256(tempKey, out1, byteArrayOf(0x02))
    if (outputs == 2) return listOf(out1, out2)
    val out3 = CryptoPrimitives.hmacSha256(tempKey, out2, byteArrayOf(0x03))
    return listOf(out1, out2, out3)
}

class NoiseCipherState(private var key: ByteArray?) {
    private var nonce: Long = 0L
    private val nonceBuf = ByteArray(12)
    private val cipher = ChaCha20Poly1305()
    private var keyParam: KeyParameter? = key?.let { KeyParameter(it) }

    private fun fillNextNonceLe12() {
        if (nonce == -1L) throw NoiseProtocolException("Noise nonce counter exhausted")
        val n = nonce++
        nonceBuf[4] = (n and 0xFF).toByte()
        nonceBuf[5] = ((n ushr 8) and 0xFF).toByte()
        nonceBuf[6] = ((n ushr 16) and 0xFF).toByte()
        nonceBuf[7] = ((n ushr 24) and 0xFF).toByte()
        nonceBuf[8] = ((n ushr 32) and 0xFF).toByte()
        nonceBuf[9] = ((n ushr 40) and 0xFF).toByte()
        nonceBuf[10] = ((n ushr 48) and 0xFF).toByte()
        nonceBuf[11] = ((n ushr 56) and 0xFF).toByte()
    }

    @Synchronized
    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
        val kp = keyParam ?: return plaintext.copyOf()
        if (plaintext.size + SendspinCryptoConstants.AEAD_TAG_BYTES > SendspinCryptoConstants.MAX_NOISE_MESSAGE_BYTES) {
            throw NoiseProtocolException("Noise plaintext exceeds maximum message size")
        }
        fillNextNonceLe12()
        cipher.init(true, AEADParameters(kp, 128, nonceBuf, ad))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        val finalLen = cipher.doFinal(out, len)
        return if (len + finalLen == out.size) out else out.copyOf(len + finalLen)
    }

    @Synchronized
    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val kp = keyParam ?: return ciphertext.copyOf()
        if (ciphertext.size > SendspinCryptoConstants.MAX_NOISE_MESSAGE_BYTES) {
            throw NoiseProtocolException("Noise ciphertext exceeds maximum message size")
        }
        if (ciphertext.size < SendspinCryptoConstants.AEAD_TAG_BYTES) {
            throw NoiseProtocolException("Noise ciphertext shorter than AEAD tag")
        }
        fillNextNonceLe12()
        return try {
            cipher.init(false, AEADParameters(kp, 128, nonceBuf, ad))
            val out = ByteArray(cipher.getOutputSize(ciphertext.size))
            val len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
            val finalLen = cipher.doFinal(out, len)
            if (len + finalLen == out.size) out else out.copyOf(len + finalLen)
        } catch (e: Exception) {
            throw NoiseProtocolException("Noise AEAD decryption failed", e)
        }
    }

    @Synchronized
    fun destroy() {
        key?.fill(0)
        key = null
        keyParam = null
        nonceBuf.fill(0)
    }
}

private class NoiseSymmetricState(protocolName: String) {
    private var ck: ByteArray
    var h: ByteArray
        private set
    private var cipher: NoiseCipherState

    init {
        val nameBytes = protocolName.encodeToByteArray()
        h = if (nameBytes.size <= HASH_LEN) {
            nameBytes.copyOf(HASH_LEN)
        } else {
            CryptoPrimitives.sha256(nameBytes)
        }
        ck = h.copyOf()
        cipher = NoiseCipherState(null)
    }

    fun mixHash(data: ByteArray) {
        h = CryptoPrimitives.sha256(h, data)
    }

    fun mixKey(ikm: ByteArray) {
        val (newCk, tempK) = noiseHkdf(ck, ikm, 2)
        ck = newCk
        cipher.destroy()
        cipher = NoiseCipherState(tempK)
    }

    fun mixKeyAndHash(ikm: ByteArray) {
        val (newCk, tempH, tempK) = noiseHkdf(ck, ikm, 3)
        ck = newCk
        mixHash(tempH)
        cipher.destroy()
        cipher = NoiseCipherState(tempK)
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val ct = cipher.encryptWithAd(h, plaintext)
        mixHash(ct)
        return ct
    }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val pt = cipher.decryptWithAd(h, ciphertext)
        mixHash(ciphertext)
        return pt
    }

    fun split(): Pair<NoiseCipherState, NoiseCipherState> {
        val (k1, k2) = noiseHkdf(ck, ByteArray(0), 2)
        cipher.destroy()
        ck.fill(0)
        return NoiseCipherState(k1) to NoiseCipherState(k2)
    }

    fun destroy() {
        cipher.destroy()
        ck.fill(0)
    }
}

/**
 * Completed Noise transport session.
 * `handshakeHash` is retained for re-handshake prologue and PAKE `sid`.
 */
class NoiseTransport(
    private val sendCipher: NoiseCipherState,
    private val recvCipher: NoiseCipherState,
    val handshakeHash: ByteArray,
    val matchedPskCategory: PskCategory,
) {
    fun encrypt(plaintext: ByteArray): ByteArray = sendCipher.encryptWithAd(ByteArray(0), plaintext)
    fun decrypt(ciphertext: ByteArray): ByteArray = recvCipher.decryptWithAd(ByteArray(0), ciphertext)

    fun destroy() {
        sendCipher.destroy()
        recvCipher.destroy()
    }
}

/**
 * Client-side (Responder) Noise KKpsk2 handshake state machine.
 */
class NoiseKKpsk2Responder(
    private val localStaticPrivate: ByteArray,
    private val localStaticPublic: ByteArray,
    private val remoteStaticPublic: ByteArray,
    prologue: ByteArray,
) {
    private val symmetric = NoiseSymmetricState(SendspinCryptoConstants.PROTOCOL_NAME)
    private var remoteEphemeral: ByteArray? = null
    private var message1Processed = false

    init {
        require(localStaticPrivate.size == DH_LEN)
        require(localStaticPublic.size == DH_LEN)
        require(remoteStaticPublic.size == DH_LEN)

        symmetric.mixHash(prologue)
        // KK pre-messages: -> s, <- s (initiator static first, then responder static)
        symmetric.mixHash(remoteStaticPublic)
        symmetric.mixHash(localStaticPublic)
    }

    /**
     * Processes Noise message 1 from the server (`e, es, ss`) and returns its decrypted payload.
     */
    fun readMessage1(message1: ByteArray): ByteArray {
        if (message1Processed) throw NoiseProtocolException("Message 1 already processed")
        if (message1.size < DH_LEN + SendspinCryptoConstants.AEAD_TAG_BYTES) {
            throw NoiseProtocolException("Message 1 too short")
        }

        val re = message1.copyOfRange(0, DH_LEN)
        remoteEphemeral = re
        // Token `e` in a PSK pattern: MixHash(re) AND MixKey(re)
        symmetric.mixHash(re)
        symmetric.mixKey(re)

        // Token `es`: DH(responder_static, initiator_ephemeral)
        val es = dhOrFail(localStaticPrivate, re)
        symmetric.mixKey(es)

        // Token `ss`: DH(responder_static, initiator_static)
        val ss = dhOrFail(localStaticPrivate, remoteStaticPublic)
        symmetric.mixKey(ss)

        val encryptedPayload = message1.copyOfRange(DH_LEN, message1.size)
        val payload = symmetric.decryptAndHash(encryptedPayload)
        message1Processed = true
        return payload
    }

    /**
     * Produces Noise message 2 (`e, ee, se, psk`) with the chosen [psk] and payload (default `{}`),
     * and returns `(message2Bytes, transport)`.
     */
    fun writeMessage2(
        psk: ByteArray,
        pskCategory: PskCategory,
        payload: ByteArray = "{}".encodeToByteArray(),
        ephemeralKeyPair: Pair<ByteArray, ByteArray> = CryptoPrimitives.generateX25519KeyPair(),
    ): Pair<ByteArray, NoiseTransport> {
        if (!message1Processed) throw NoiseProtocolException("Must process message 1 first")
        require(psk.size == 32) { "PSK must be 32 bytes" }

        val re = remoteEphemeral ?: throw NoiseProtocolException("Missing remote ephemeral")
        val (ePriv, ePub) = ephemeralKeyPair

        // Token `e` in a PSK pattern: MixHash(e) AND MixKey(e)
        symmetric.mixHash(ePub)
        symmetric.mixKey(ePub)

        // Token `ee`: DH(responder_ephemeral, initiator_ephemeral)
        symmetric.mixKey(dhOrFail(ePriv, re))

        // Token `se`: DH(responder_ephemeral, initiator_static)
        symmetric.mixKey(dhOrFail(ePriv, remoteStaticPublic))

        // Token `psk`
        symmetric.mixKeyAndHash(psk)

        val encryptedPayload = symmetric.encryptAndHash(payload)
        val message2 = ByteArray(ePub.size + encryptedPayload.size)
        System.arraycopy(ePub, 0, message2, 0, ePub.size)
        System.arraycopy(encryptedPayload, 0, message2, ePub.size, encryptedPayload.size)

        val handshakeHash = symmetric.h.copyOf()
        // split() -> (c1: initiator->responder, c2: responder->initiator)
        val (c1Recv, c2Send) = symmetric.split()
        val transport = NoiseTransport(
            sendCipher = c2Send,
            recvCipher = c1Recv,
            handshakeHash = handshakeHash,
            matchedPskCategory = pskCategory,
        )
        return message2 to transport
    }

    fun destroy() {
        symmetric.destroy()
    }

    private fun dhOrFail(priv: ByteArray, pub: ByteArray): ByteArray {
        val shared = CryptoPrimitives.x25519ScalarMult(priv, pub)
        if (CryptoPrimitives.isAllZero(shared)) {
            throw NoiseProtocolException("X25519 DH produced all-zero shared secret")
        }
        return shared
    }
}

/**
 * Server-side (Initiator) Noise KKpsk2 handshake — used in unit tests to verify full end-to-end
 * handshake, Sentinel fallback, and re-handshake interoperability.
 */
class NoiseKKpsk2Initiator(
    private val localStaticPrivate: ByteArray,
    private val localStaticPublic: ByteArray,
    private val remoteStaticPublic: ByteArray,
    prologue: ByteArray,
) {
    private val symmetric = NoiseSymmetricState(SendspinCryptoConstants.PROTOCOL_NAME)
    private var localEphemeralPrivate: ByteArray? = null

    init {
        symmetric.mixHash(prologue)
        symmetric.mixHash(localStaticPublic)
        symmetric.mixHash(remoteStaticPublic)
    }

    fun writeMessage1(
        payload: ByteArray,
        ephemeralKeyPair: Pair<ByteArray, ByteArray> = CryptoPrimitives.generateX25519KeyPair(),
    ): ByteArray {
        val (ePriv, ePub) = ephemeralKeyPair
        localEphemeralPrivate = ePriv

        symmetric.mixHash(ePub)
        symmetric.mixKey(ePub)
        symmetric.mixKey(CryptoPrimitives.x25519ScalarMult(ePriv, remoteStaticPublic))
        symmetric.mixKey(CryptoPrimitives.x25519ScalarMult(localStaticPrivate, remoteStaticPublic))

        val ct = symmetric.encryptAndHash(payload)
        return ePub + ct
    }

    fun readMessage2(
        message2: ByteArray,
        psk: ByteArray,
        pskCategory: PskCategory,
    ): Pair<ByteArray, NoiseTransport> {
        val ePriv = localEphemeralPrivate ?: throw NoiseProtocolException("Must write message 1 first")
        val re = message2.copyOfRange(0, DH_LEN)
        symmetric.mixHash(re)
        symmetric.mixKey(re)
        symmetric.mixKey(CryptoPrimitives.x25519ScalarMult(ePriv, re))
        symmetric.mixKey(CryptoPrimitives.x25519ScalarMult(localStaticPrivate, re))
        symmetric.mixKeyAndHash(psk)

        val pt = symmetric.decryptAndHash(message2.copyOfRange(DH_LEN, message2.size))
        val h = symmetric.h.copyOf()
        val (c1Send, c2Recv) = symmetric.split()
        val transport = NoiseTransport(
            sendCipher = c1Send,
            recvCipher = c2Recv,
            handshakeHash = h,
            matchedPskCategory = pskCategory,
        )
        return pt to transport
    }
}
