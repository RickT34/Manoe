package io.manoe.agent.core.mcp

import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.jObj
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private fun sha256Bytes(text: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

internal data class ApiKeyRecord(
    val id: String,
    val name: String,
    val token: String,
    val createdAt: Long,
    @Volatile var lastUsed: Long = 0L
) {
    val tokenHash: ByteArray = sha256Bytes(token)
    val prefix: String get() = if (token.length > 10) token.take(10) + "..." else token

    fun toJson(): JObj = jObj(
        "id" to id,
        "name" to name,
        "token" to token,
        "created_at" to createdAt,
        "last_used" to lastUsed
    )

    companion object {
        fun fromJson(obj: JObj): ApiKeyRecord = ApiKeyRecord(
            id = obj.str("id"),
            name = obj.str("name"),
            token = obj.str("token"),
            createdAt = (obj["created_at"] as? Number)?.toLong() ?: 0L,
            lastUsed = (obj["last_used"] as? Number)?.toLong() ?: 0L
        )
    }
}

internal class ApiKeyManager(
    initial: List<ApiKeyRecord> = emptyList(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onChanged: (List<ApiKeyRecord>) -> Unit = {}
) {
    private val rng = SecureRandom()
    private val keys = ArrayList<ApiKeyRecord>(initial)

    @Synchronized
    fun list(): List<ApiKeyRecord> = keys.toList()

    @Synchronized
    fun ensureDefault(): ApiKeyRecord {
        if (keys.isNotEmpty()) return keys[0]
        return create("default")
    }

    fun create(rawName: String): ApiKeyRecord {
        val (rec, snapshot) = synchronized(this) {
            val clean = rawName.trim().take(48).ifEmpty { "client-${keys.size + 1}" }
            val idBytes = ByteArray(4)
            rng.nextBytes(idBytes)
            val id = "key_" + idBytes.joinToString("") { "%02x".format(it) }
            val secretBytes = ByteArray(24)
            rng.nextBytes(secretBytes)
            val token = "mn_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes)
            val created = ApiKeyRecord(id, clean, token, clockMs(), 0L)
            keys.add(created)
            created to keys.toList()
        }
        onChanged(snapshot)
        return rec
    }

    fun revoke(id: String): Boolean {
        val snapshot = synchronized(this) {
            if (!keys.removeAll { it.id == id }) return false
            keys.toList()
        }
        onChanged(snapshot)
        return true
    }

    fun verify(bearerToken: String): ApiKeyRecord? {
        if (bearerToken.isEmpty() || bearerToken.length > 256) return null
        val candidateHash = sha256Bytes(bearerToken)
        var snapshotToSave: List<ApiKeyRecord>? = null
        val matched = synchronized(this) {
            var hit: ApiKeyRecord? = null
            for (k in keys) {
                if (MessageDigest.isEqual(candidateHash, k.tokenHash)) {
                    hit = k
                }
            }
            if (hit != null) {
                val now = clockMs()
                val prev = hit.lastUsed
                hit.lastUsed = now
                if (now - prev >= 15_000L) {
                    snapshotToSave = keys.toList()
                }
            }
            hit
        }
        snapshotToSave?.let(onChanged)
        return matched
    }
}

internal data class McpCallLog(
    val timestampMs: Long,
    val keyName: String,
    val tool: String,
    val ok: Boolean,
    val durationMs: Long,
    val note: String = ""
)
