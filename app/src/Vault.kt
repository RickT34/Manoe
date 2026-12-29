package io.manoe.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Vault(private val context: Context) {
    private val keyPrefs = context.getSharedPreferences("mcp_keys", Context.MODE_PRIVATE)
    private val policyPrefs = context.getSharedPreferences("policy", Context.MODE_PRIVATE)
    private val alias = "manoe.mcp.keys.v1"
    private val historyFile get() = File(context.filesDir, "task_history.json")

    fun loadTaskHistory(): List<TaskRecord> {
        val file = historyFile
        if (!file.exists()) return emptyList()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return TaskHistoryStore.deserialize(raw)
    }

    fun saveTaskHistory(records: List<TaskRecord>) {
        val raw = TaskHistoryStore.serialize(records)
        val tmp = File(context.filesDir, "task_history.json.tmp")
        tmp.writeText(raw, Charsets.UTF_8)
        if (!tmp.renameTo(historyFile)) {
            historyFile.writeText(raw, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun loadPolicy(): SecurityPolicy = SecurityPolicy.fromWire(policyPrefs.getString("mode", null))

    fun savePolicy(value: SecurityPolicy) {
        check(policyPrefs.edit().putString("mode", value.wire).commit())
    }

    fun loadConfig(): ServerConfig = ServerConfig(
        port = policyPrefs.getInt("mcp_port", 18080).coerceIn(1024, 65535),
        bindAll = policyPrefs.getBoolean("mcp_bind_all", true),
        autoStart = policyPrefs.getBoolean("auto_start", true),
        keepOnLock = policyPrefs.getBoolean("keep_on_lock", true)
    )

    fun saveConfig(value: ServerConfig) {
        check(policyPrefs.edit()
            .putInt("mcp_port", value.port.coerceIn(1024, 65535))
            .putBoolean("mcp_bind_all", value.bindAll)
            .putBoolean("auto_start", value.autoStart)
            .putBoolean("keep_on_lock", value.keepOnLock)
            .commit())
    }

    fun loadDesiredActive(): Boolean = policyPrefs.getBoolean("desired_active", false)

    fun saveDesiredActive(active: Boolean) {
        policyPrefs.edit().putBoolean("desired_active", active).commit()
    }

    fun loadOnboardingDone(): Boolean = policyPrefs.getBoolean("onboarding_done", false)

    fun saveOnboardingDone(done: Boolean) {
        policyPrefs.edit().putBoolean("onboarding_done", done).commit()
    }

    fun loadOverlayEnabled(): Boolean = policyPrefs.getBoolean("overlay_enabled", true)

    fun saveOverlayEnabled(enabled: Boolean) {
        policyPrefs.edit().putBoolean("overlay_enabled", enabled).commit()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = store()
        val existing = ks.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    fun saveApiKeys(records: List<ApiKeyRecord>) {
        val arr = JArr()
        for (r in records) arr.add(r.toJson())
        val plaintext = JsonCodec.stringify(arr).toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.iv + cipher.doFinal(plaintext)
        check(keyPrefs.edit().putString("keys_enc", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    fun loadApiKeys(): List<ApiKeyRecord> {
        val encoded = keyPrefs.getString("keys_enc", null) ?: return emptyList()
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        if (bytes.size <= 12) return emptyList()
        val key = store().getKey(alias, null) as? SecretKey ?: return emptyList()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        val raw = String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        val parsed = JsonCodec.parse(raw) as? JArr ?: return emptyList()
        val out = ArrayList<ApiKeyRecord>(parsed.size)
        for (i in 0 until parsed.size) {
            val item = parsed[i] as? JObj ?: continue
            runCatching { out.add(ApiKeyRecord.fromJson(item)) }
        }
        return out
    }

    fun saveLlmProfiles(store: LlmProfileStore) {
        val plaintext = JsonCodec.stringify(store.toJson()).toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.iv + cipher.doFinal(plaintext)
        check(keyPrefs.edit().putString("llm_enc", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    fun loadLlmProfiles(): LlmProfileStore {
        val encoded = keyPrefs.getString("llm_enc", null) ?: return LlmProfileStore()
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        if (bytes.size <= 12) return LlmProfileStore()
        val key = store().getKey(alias, null) as? SecretKey ?: return LlmProfileStore()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        val raw = String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        return LlmProfileStore.fromJson(JsonCodec.parseObject(raw))
    }

    fun saveLlmConfig(config: LlmConfig) {
        val current = runCatching { loadLlmProfiles() }.getOrDefault(LlmProfileStore())
        val active = current.activeProfile
        saveLlmProfiles(current.upsert(active.copy(config = config), activate = true))
    }

    fun loadLlmConfig(): LlmConfig = loadLlmProfiles().activeConfig
}
