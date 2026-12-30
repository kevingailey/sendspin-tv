package dev.sendspintv.crypto

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class ConnectionMode {
    SERVER_INITIATED,
    CLIENT_INITIATED,
}

@Serializable
data class PairingRecord(
    val serverId: String,
    val longTermPskBase64: String,
    val lastUsedMs: Long,
)

interface ConfigStore {
    val clientPrivateKey: ByteArray
    val clientPublicKey: ByteArray
    val clientId: String
    val pairingPsk: ByteArray
    val pairingToken: String

    var clientName: String
    var unpairedAccessEnabled: Boolean
    var connectionMode: ConnectionMode
    var listenPort: Int
    var manualServerUrl: String
    var volume: Int
    var muted: Boolean
    var outputDelayMs: Int
    var lastPlaybackServerId: String?
    var blurredBackdropEnabled: Boolean
    var showTimeRemaining: Boolean

    fun getOutputDelayMs(routeKey: String): Int
    fun setOutputDelayMs(routeKey: String, delayMs: Int)

    fun getPairingRecords(): List<PairingRecord>
    fun findLongTermPskByPskId(pskId: String): Pair<String, ByteArray>?
    fun savePairingRecord(serverId: String, longTermPsk: ByteArray, activeServerIds: Set<String> = emptySet())
    fun removePairingRecord(serverId: String)
    fun clearAllPairingRecords()
    fun hasAnyPairingRecord(): Boolean
}

class AndroidConfigStore(context: Context) : ConfigStore {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("sendspin_tv_config", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override val clientPrivateKey: ByteArray
    override val clientPublicKey: ByteArray
    override val clientId: String
    override val pairingPsk: ByteArray
    override val pairingToken: String

    init {
        val existingPriv = prefs.getString(KEY_STATIC_PRIV, null)
        if (existingPriv != null) {
            clientPrivateKey = CryptoPrimitives.base64UrlDecode(existingPriv)
            clientPublicKey = CryptoPrimitives.x25519PublicFromPrivate(clientPrivateKey)
        } else {
            val (priv, pub) = CryptoPrimitives.generateX25519KeyPair()
            clientPrivateKey = priv
            clientPublicKey = pub
            prefs.edit().putString(KEY_STATIC_PRIV, CryptoPrimitives.base64UrlEncode(priv)).apply()
        }
        clientId = CryptoPrimitives.base64UrlEncode(clientPublicKey)

        val existingPairingPsk = prefs.getString(KEY_PAIRING_PSK, null)
        if (existingPairingPsk != null) {
            pairingPsk = CryptoPrimitives.base64UrlDecode(existingPairingPsk)
        } else {
            pairingPsk = CryptoPrimitives.randomBytes(32)
            prefs.edit().putString(KEY_PAIRING_PSK, CryptoPrimitives.base64UrlEncode(pairingPsk)).apply()
        }
        pairingToken = PairingToken.encodeVersion0(clientPublicKey, pairingPsk)
    }

    override var clientName: String
        get() = prefs.getString(KEY_CLIENT_NAME, null)
            ?.takeIf { it.isNotBlank() }
            ?: defaultDeviceName()
        set(value) {
            val trimmed = value.trim().take(64).ifEmpty { defaultDeviceName() }
            prefs.edit().putString(KEY_CLIENT_NAME, trimmed).apply()
        }

    override var unpairedAccessEnabled: Boolean
        get() = prefs.getBoolean(KEY_UNPAIRED_ACCESS, true)
        set(value) = prefs.edit().putBoolean(KEY_UNPAIRED_ACCESS, value).apply()

    override var connectionMode: ConnectionMode
        get() = when (prefs.getString(KEY_CONN_MODE, ConnectionMode.SERVER_INITIATED.name)) {
            ConnectionMode.CLIENT_INITIATED.name -> ConnectionMode.CLIENT_INITIATED
            else -> ConnectionMode.SERVER_INITIATED
        }
        set(value) = prefs.edit().putString(KEY_CONN_MODE, value.name).apply()

    override var listenPort: Int
        get() = prefs.getInt(KEY_LISTEN_PORT, 8928).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_LISTEN_PORT, value.coerceIn(1024, 65535)).apply()

    override var manualServerUrl: String
        get() = prefs.getString(KEY_MANUAL_SERVER_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MANUAL_SERVER_URL, value.trim()).apply()

    override var volume: Int
        get() = prefs.getInt(KEY_VOLUME, 100).coerceIn(0, 100)
        set(value) = prefs.edit().putInt(KEY_VOLUME, value.coerceIn(0, 100)).apply()

    override var muted: Boolean
        get() = prefs.getBoolean(KEY_MUTED, false)
        set(value) = prefs.edit().putBoolean(KEY_MUTED, value).apply()

    override var outputDelayMs: Int
        get() = prefs.getInt(KEY_OUTPUT_DELAY_MS, 0).coerceIn(0, 5000)
        set(value) = prefs.edit().putInt(KEY_OUTPUT_DELAY_MS, value.coerceIn(0, 5000)).apply()

    override fun getOutputDelayMs(routeKey: String): Int {
        val key = KEY_ROUTE_DELAY_PREFIX + routeKey
        return if (prefs.contains(key)) {
            prefs.getInt(key, 0).coerceIn(0, 5000)
        } else {
            outputDelayMs
        }
    }

    override fun setOutputDelayMs(routeKey: String, delayMs: Int) {
        val clamped = delayMs.coerceIn(0, 5000)
        prefs.edit()
            .putInt(KEY_ROUTE_DELAY_PREFIX + routeKey, clamped)
            .putInt(KEY_OUTPUT_DELAY_MS, clamped)
            .apply()
    }

    override var lastPlaybackServerId: String?
        get() = prefs.getString(KEY_LAST_PLAYBACK_SERVER, null)
        set(value) = prefs.edit().putString(KEY_LAST_PLAYBACK_SERVER, value).apply()

    override var blurredBackdropEnabled: Boolean
        get() = prefs.getBoolean(KEY_BLURRED_BACKDROP, true)
        set(value) = prefs.edit().putBoolean(KEY_BLURRED_BACKDROP, value).apply()

    override var showTimeRemaining: Boolean
        get() = prefs.getBoolean(KEY_SHOW_TIME_REMAINING, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_TIME_REMAINING, value).apply()

    @Synchronized
    override fun getPairingRecords(): List<PairingRecord> {
        val raw = prefs.getString(KEY_PAIRING_RECORDS, null) ?: return emptyList()
        return try {
            json.decodeFromString<List<PairingRecord>>(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    override fun findLongTermPskByPskId(pskId: String): Pair<String, ByteArray>? {
        val records = getPairingRecords()
        for (record in records) {
            val psk = CryptoPrimitives.base64UrlDecode(record.longTermPskBase64)
            if (psk.size == 32 && SendspinCryptoConstants.computePskId(psk) == pskId) {
                return record.serverId to psk
            }
        }
        return null
    }

    @Synchronized
    override fun savePairingRecord(
        serverId: String,
        longTermPsk: ByteArray,
        activeServerIds: Set<String>,
    ) {
        require(longTermPsk.size == 32)
        val now = System.currentTimeMillis()
        val updated = getPairingRecords()
            .filterNot { it.serverId == serverId }
            .toMutableList()

        while (updated.size >= MAX_PAIRING_RECORDS) {
            val evictCandidate = updated
                .filterNot { it.serverId in activeServerIds }
                .minByOrNull { it.lastUsedMs }
                ?: updated.minByOrNull { it.lastUsedMs }
                ?: break
            updated.remove(evictCandidate)
        }

        updated.add(
            PairingRecord(
                serverId = serverId,
                longTermPskBase64 = CryptoPrimitives.base64UrlEncode(longTermPsk),
                lastUsedMs = now,
            )
        )
        prefs.edit().putString(KEY_PAIRING_RECORDS, json.encodeToString(updated)).apply()
    }

    @Synchronized
    override fun removePairingRecord(serverId: String) {
        val updated = getPairingRecords().filterNot { it.serverId == serverId }
        prefs.edit().putString(KEY_PAIRING_RECORDS, json.encodeToString(updated)).apply()
    }

    @Synchronized
    override fun clearAllPairingRecords() {
        prefs.edit().remove(KEY_PAIRING_RECORDS).apply()
    }

    @Synchronized
    override fun hasAnyPairingRecord(): Boolean = getPairingRecords().isNotEmpty()

    private fun defaultDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotEmpty()) "Sendspin ($model)".take(64) else "Sendspin TV"
    }

    companion object {
        private const val MAX_PAIRING_RECORDS = 16
        private const val KEY_STATIC_PRIV = "static_priv_v1"
        private const val KEY_PAIRING_PSK = "pairing_psk_v1"
        private const val KEY_PAIRING_RECORDS = "pairing_records_v1"
        private const val KEY_CLIENT_NAME = "client_name"
        private const val KEY_UNPAIRED_ACCESS = "unpaired_access"
        private const val KEY_CONN_MODE = "connection_mode"
        private const val KEY_LISTEN_PORT = "listen_port"
        private const val KEY_MANUAL_SERVER_URL = "manual_server_url"
        private const val KEY_VOLUME = "volume"
        private const val KEY_MUTED = "muted"
        private const val KEY_OUTPUT_DELAY_MS = "output_delay_ms"
        private const val KEY_ROUTE_DELAY_PREFIX = "route_delay_ms_"
        private const val KEY_LAST_PLAYBACK_SERVER = "last_playback_server_id"
        private const val KEY_BLURRED_BACKDROP = "blurred_backdrop_enabled"
        private const val KEY_SHOW_TIME_REMAINING = "show_time_remaining"
    }
}
