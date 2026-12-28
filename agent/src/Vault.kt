package io.droidbox.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Vault(context: Context) {
    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
    private val policyPrefs = context.getSharedPreferences("policy", Context.MODE_PRIVATE)
    private val alias = "droidbox.agent.v1"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun loadPolicy(): SecurityPolicy = SecurityPolicy.fromWire(policyPrefs.getString("mode", null))

    fun savePolicy(value: SecurityPolicy) {
        check(policyPrefs.edit().putString("mode", value.wire).commit())
    }

    fun loadSettings(): SessionSettings = SessionSettings(
        autoReconnect = policyPrefs.getBoolean("auto_reconnect", true),
        autoStart = policyPrefs.getBoolean("auto_start", true),
        keepOnLock = policyPrefs.getBoolean("keep_on_lock", true)
    )

    fun saveSettings(value: SessionSettings) {
        check(policyPrefs.edit()
            .putBoolean("auto_reconnect", value.autoReconnect)
            .putBoolean("auto_start", value.autoStart)
            .putBoolean("keep_on_lock", value.keepOnLock)
            .commit())
    }

    fun loadDesiredActive(): Boolean = policyPrefs.getBoolean("desired_active", false)

    fun saveDesiredActive(active: Boolean) {
        policyPrefs.edit().putBoolean("desired_active", active).commit()
    }

    fun save(value: Credential) {
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
        val data = json("origin" to value.target.origin, "mode" to value.target.mode.name,
            "id" to value.deviceId, "name" to value.name, "token" to value.token)
        value.target.pin?.let { data.put("pin", it) }
        val encrypted = cipher.iv + cipher.doFinal(data.toString().toByteArray())
        check(prefs.edit().putString("pair", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    fun load(): Credential? {
        val encoded = prefs.getString("pair", null) ?: return null
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, store().getKey(alias, null) as SecretKey,
            GCMParameterSpec(128, bytes, 0, 12))
        val data = JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        val target = Target(data.getString("origin"), if (data.has("pin")) data.getString("pin") else null)
        // Older encrypted records always contained a certificate pin.
        check(data.optString("mode", Mode.PINNED_HTTPS.name) == target.mode.name)
        return Credential(target, data.getString("name"), data.getString("id"), data.getString("token"))
    }

    fun clear() {
        prefs.edit().clear().commit()
        policyPrefs.edit().putBoolean("desired_active", false).commit()
        store().deleteEntry(alias)
    }
}
