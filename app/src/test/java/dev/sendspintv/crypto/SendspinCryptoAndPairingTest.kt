package dev.sendspintv.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendspinCryptoAndPairingTest {

    @Test
    fun sentinelPskAndPskIdMatchSpecConstants() {
        val expectedHex = "1b5e24dbc1aed95fc2a5a338a90c05df44bd10f5ec1f4cd66cbf86272767b9d3"
        val actualHex = SendspinCryptoConstants.SENTINEL_PSK.joinToString("") { "%02x".format(it) }
        assertEquals(expectedHex, actualHex)
        assertEquals("GFsV9tLaSQm9HcFWpKsgYQOr7wFTvNUtkmFwuVz3zoo", SendspinCryptoConstants.SENTINEL_PSK_ID)
    }

    @Test
    fun pairingTokenVersion0MatchesSpecReferenceVector() {
        val clientKey = ByteArray(32) { it.toByte() }
        val pairingPsk = ByteArray(32) { (0xE0 + it).toByte() }
        val expected = "SP:0AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYP6BYPC4PSOLZXH5DU6V97M5XXO74HR6LZ7J5PW674PT6X37T6757Y"
        assertEquals(expected, PairingToken.encodeVersion0(clientKey, pairingPsk))
    }

    @Test
    fun pairingTokenVersion1MatchesSpecReferenceVector() {
        val code24 = ByteArray(24) { (0xE0 + it).toByte() }
        val expected = "SP:14DQ6FY7E4XTOP9HJ5LV6Z3PO57YPD4XT6T97N5Y"
        assertEquals(expected, PairingToken.encodeVersion1(code24))
    }

    @Test
    fun noiseKKpsk2HandshakeAndRehandshakeRoundTrip() {
        val (serverPriv, serverPub) = CryptoPrimitives.generateX25519KeyPair()
        val (clientPriv, clientPub) = CryptoPrimitives.generateX25519KeyPair()
        val prologue = """{"type":"client/init","payload":{}}{"type":"server/init","payload":{}}""".encodeToByteArray()

        val initiator = NoiseKKpsk2Initiator(serverPriv, serverPub, clientPub, prologue)
        val responder = NoiseKKpsk2Responder(clientPriv, clientPub, serverPub, prologue)

        val msg1Payload = """{"psk_id":"${SendspinCryptoConstants.SENTINEL_PSK_ID}","psk_category":"sn"}""".encodeToByteArray()
        val msg1 = initiator.writeMessage1(msg1Payload)
        val decryptedMsg1 = responder.readMessage1(msg1)
        assertArrayEquals(msg1Payload, decryptedMsg1)

        val (msg2, clientTransport) = responder.writeMessage2(
            psk = SendspinCryptoConstants.SENTINEL_PSK,
            pskCategory = PskCategory.SENTINEL,
        )
        val (decryptedMsg2, serverTransport) = initiator.readMessage2(
            message2 = msg2,
            psk = SendspinCryptoConstants.SENTINEL_PSK,
            pskCategory = PskCategory.SENTINEL,
        )
        assertEquals("{}", decryptedMsg2.decodeToString())
        assertArrayEquals(serverTransport.handshakeHash, clientTransport.handshakeHash)

        // Verify multiple transport messages in both directions (tests nonce increment n = 0, 1, 2)
        for (i in 0..4) {
            val s2c = "server-msg-$i".encodeToByteArray()
            assertArrayEquals(s2c, clientTransport.decrypt(serverTransport.encrypt(s2c)))

            val c2s = "client-msg-$i".encodeToByteArray()
            assertArrayEquals(c2s, serverTransport.decrypt(clientTransport.encrypt(c2s)))
        }

        // Verify re-handshake using prior handshake hash as prologue and a new long-term PSK
        val newLtPsk = CryptoPrimitives.randomBytes(32)
        val reInit = NoiseKKpsk2Initiator(serverPriv, serverPub, clientPub, serverTransport.handshakeHash)
        val reResp = NoiseKKpsk2Responder(clientPriv, clientPub, serverPub, clientTransport.handshakeHash)

        val reMsg1 = reInit.writeMessage1("""{"psk_id":"${SendspinCryptoConstants.computePskId(newLtPsk)}","psk_category":"lt"}""".encodeToByteArray())
        reResp.readMessage1(reMsg1)
        val (reMsg2, newClientTransport) = reResp.writeMessage2(newLtPsk, PskCategory.LONG_TERM)
        val (_, newServerTransport) = reInit.readMessage2(reMsg2, newLtPsk, PskCategory.LONG_TERM)

        assertArrayEquals(newServerTransport.handshakeHash, newClientTransport.handshakeHash)
        val afterRekey = "after-rehandshake".encodeToByteArray()
        assertArrayEquals(afterRekey, newClientTransport.decrypt(newServerTransport.encrypt(afterRekey)))
    }

    @Test
    fun cpaceResponderMatchesInitiatorAndUnwrapsSecrets() {
        val h = CryptoPrimitives.randomBytes(32)
        val nonceA = CryptoPrimitives.randomBytes(32)
        val nonceB = CryptoPrimitives.randomBytes(32)
        val digits = PairingToken.deriveDynamicDigits(h, nonceA, nonceB)
        assertEquals(6, digits.length)
        assertTrue(digits.all { it.isDigit() })

        val prs = digits.encodeToByteArray()
        val sid = CPaceX25519.buildSid(h, pairingIndex = 1, round = 1)
        val g = CPaceX25519.calculateGenerator(prs, ByteArray(0), sid)

        // Initiator (server) side
        val scalarA = CryptoPrimitives.randomBytes(32)
        val ya = CPaceX25519.scalarMultVfy(scalarA, g)!!

        // Responder (client) side
        val resp = CPaceX25519.runResponderRound(prs, sid, ya)
        assertNotNull(resp)
        resp!!

        // Server derives ISK & tags from client's Yb
        val serverK = CPaceX25519.scalarMultVfy(scalarA, resp.yb)!!
        val serverIsk = CPaceX25519.deriveIsk(sid, serverK, ya, resp.yb)
        val serverMk = CPaceX25519.macKey(sid, serverIsk)
        val serverTa = CPaceX25519.serverMcfTag(serverMk, ya)
        val serverTb = CPaceX25519.clientMcfTag(serverMk, resp.yb)

        assertArrayEquals(serverIsk, resp.isk)
        assertArrayEquals(serverTa, resp.expectedServerTag)
        assertArrayEquals(serverTb, resp.clientTag)

        // Wrap and unwrap nonceB and long-term PSK
        val newPsk = CryptoPrimitives.randomBytes(32)
        val wrappedNonce = CPaceX25519.wrapNonceB(sid, resp.isk, nonceB)
        val wrappedPsk = CPaceX25519.wrapLongTermPsk(sid, resp.isk, newPsk)

        assertEquals(48, wrappedNonce.size)
        assertEquals(48, wrappedPsk.size)
        assertArrayEquals(nonceB, CPaceX25519.unwrapNonceB(sid, serverIsk, wrappedNonce))
        assertArrayEquals(newPsk, CPaceX25519.unwrapLongTermPsk(sid, serverIsk, wrappedPsk))
    }
}
