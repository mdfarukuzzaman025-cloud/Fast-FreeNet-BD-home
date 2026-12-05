package com.arbdnet.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts saved provider profiles at rest with an Android Keystore AES-GCM key. */
class SecureProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("arbdnet_profiles", Context.MODE_PRIVATE)
    private val alias = "arbdnet_profile_key_v1"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }

    fun load(): List<TunnelConfig> = try {
        val blob = prefs.getString("profiles", null) ?: return emptyList()
        val packed = Base64.decode(blob, Base64.NO_WRAP)
        val iv = packed.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(packed.copyOfRange(12, packed.size)).toString(Charsets.UTF_8)
        val arr = JSONArray(plain)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            TunnelConfig(id=o.optString("id"), profileName=o.optString("name"), protocol=SlowDnsProtocol.valueOf(o.optString("protocol")),
                dnsResolver=o.optString("resolver"), nameserver=o.optString("nameserver"), dnsPublicKey=o.optString("key"), tunnelDomain=o.optString("domain"),
                sshHost=o.optString("host"), sshPort=o.optInt("port",22), sshUsername=o.optString("username"), sshPassword=o.optString("password"), draft=o.optBoolean("draft", false))
        }
    } catch (_: Exception) { emptyList() }

    fun save(items: List<TunnelConfig>) {
        val arr = JSONArray()
        items.forEach { c -> arr.put(JSONObject().apply {
            put("id",c.id); put("name",c.profileName); put("protocol",c.protocol.name); put("resolver",c.dnsResolver); put("nameserver",c.nameserver)
            put("key",c.dnsPublicKey); put("domain",c.tunnelDomain); put("host",c.sshHost); put("port",c.sshPort); put("username",c.sshUsername); put("password",c.sshPassword); put("draft",c.draft)
        }) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(arr.toString().toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        prefs.edit().putString("profiles", Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }
}
