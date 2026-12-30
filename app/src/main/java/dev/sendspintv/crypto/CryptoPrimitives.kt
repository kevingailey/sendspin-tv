package dev.sendspintv.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.SecureRandom
import java.util.Base64

object CryptoPrimitives {

    private val secureRandom = SecureRandom()
    private val b64UrlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val b64UrlDecoder = Base64.getUrlDecoder()

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    fun base64UrlEncode(bytes: ByteArray): String = b64UrlEncoder.encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray = b64UrlDecoder.decode(text)

    fun sha256(vararg chunks: ByteArray): ByteArray {
        val digest = SHA256Digest()
        for (chunk in chunks) {
            digest.update(chunk, 0, chunk.size)
        }
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out
    }

    fun sha512(vararg chunks: ByteArray): ByteArray {
        val digest = SHA512Digest()
        for (chunk in chunks) {
            digest.update(chunk, 0, chunk.size)
        }
        val out = ByteArray(digest.digestSize)
        digest.doFinal(out, 0)
        return out
    }

    fun hmacSha256(key: ByteArray, vararg chunks: ByteArray): ByteArray {
        val mac = HMac(SHA256Digest())
        mac.init(KeyParameter(key))
        for (chunk in chunks) {
            mac.update(chunk, 0, chunk.size)
        }
        val out = ByteArray(mac.macSize)
        mac.doFinal(out, 0)
        return out
    }

    fun hmacSha512(key: ByteArray, vararg chunks: ByteArray): ByteArray {
        val mac = HMac(SHA512Digest())
        mac.init(KeyParameter(key))
        for (chunk in chunks) {
            mac.update(chunk, 0, chunk.size)
        }
        val out = ByteArray(mac.macSize)
        mac.doFinal(out, 0)
        return out
    }

    fun generateX25519KeyPair(): Pair<ByteArray, ByteArray> {
        val privateKey = ByteArray(X25519.SCALAR_SIZE)
        X25519.generatePrivateKey(secureRandom, privateKey)
        val publicKey = ByteArray(X25519.POINT_SIZE)
        X25519.generatePublicKey(privateKey, 0, publicKey, 0)
        return privateKey to publicKey
    }

    fun x25519PublicFromPrivate(privateKey: ByteArray): ByteArray {
        require(privateKey.size == X25519.SCALAR_SIZE)
        val publicKey = ByteArray(X25519.POINT_SIZE)
        X25519.generatePublicKey(privateKey, 0, publicKey, 0)
        return publicKey
    }

    fun x25519ScalarMult(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        require(privateKey.size == X25519.SCALAR_SIZE)
        require(publicKey.size == X25519.POINT_SIZE)
        val shared = ByteArray(X25519.POINT_SIZE)
        X25519.scalarMult(privateKey, 0, publicKey, 0, shared, 0)
        return shared
    }

    fun chacha20Poly1305Seal(
        key: ByteArray,
        nonce12: ByteArray,
        ad: ByteArray,
        plaintext: ByteArray,
    ): ByteArray {
        require(key.size == 32)
        require(nonce12.size == 12)
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce12, ad))
        val out = ByteArray(cipher.getOutputSize(plaintext.size))
        val len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
        val finalLen = cipher.doFinal(out, len)
        return if (len + finalLen == out.size) out else out.copyOf(len + finalLen)
    }

    fun chacha20Poly1305Open(
        key: ByteArray,
        nonce12: ByteArray,
        ad: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        require(key.size == 32)
        require(nonce12.size == 12)
        if (ciphertext.size < 16) throw AeadException("Ciphertext shorter than AEAD tag")
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce12, ad))
        val out = ByteArray(cipher.getOutputSize(ciphertext.size))
        return try {
            val len = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
            val finalLen = cipher.doFinal(out, len)
            if (len + finalLen == out.size) out else out.copyOf(len + finalLen)
        } catch (e: Exception) {
            throw AeadException("AEAD authentication failed", e)
        }
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    fun isAllZero(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) acc = acc or b.toInt()
        return acc == 0
    }
}

class AeadException(message: String, cause: Throwable? = null) : Exception(message, cause)
