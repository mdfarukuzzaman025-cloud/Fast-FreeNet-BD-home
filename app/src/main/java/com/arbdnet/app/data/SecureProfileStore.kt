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

    fun hasData() = prefs.contains("profiles")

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
            TunnelConfig(
                id = o.optString("id"), profileName = o.optString("name"),
                protocol = enumOr(o.optString("protocol"), SlowDnsProtocol.DNSTT),
                dnsResolver = o.optString("resolver"), nameserver = o.optString("nameserver"),
                dnsPublicKey = o.optString("key"), tunnelDomain = o.optString("domain"),
                sshHost = o.optString("host"), sshPort = o.optInt("port", 22),
                sshUsername = o.optString("username"), sshPassword = o.optString("password"),
                draft = o.optBoolean("draft", false),
                // V2Ray fields: absent in profiles saved by older versions -> defaults.
                kind = enumOr(o.optString("kind"), ProfileKind.SLOWDNS_SSH),
                v2Protocol = enumOr(o.optString("v2proto"), V2Protocol.VLESS),
                v2Network = enumOr(o.optString("v2net"), V2Network.TCP),
                v2Host = o.optString("v2host"), v2Port = o.optInt("v2port", 443),
                v2Uuid = o.optString("v2uuid"), v2Tls = o.optBoolean("v2tls", true),
                v2Sni = o.optString("v2sni"), v2WsPath = o.optString("v2path", "/").ifBlank { "/" },
                v2BypassLan = o.optBoolean("v2lan", true), vpnDns = o.optString("vdns"),
                v2ViaDns = o.optBoolean("v2dns", false),
                note = o.optString("note"), v2Mux = o.optBoolean("v2mux", false),
                dnsResolvers = o.optString("dnsres"), dnsTunnels = o.optInt("dnstun", 2).coerceIn(1, 16),
                // Absent in profiles saved before this field existed -> AUTOMATIC (stock dnstt-compatible).
                dnsRecordType = enumOr(o.optString("rectype"), DnsRecordType.AUTOMATIC)
            ).withExtras(o)
        }
    } catch (_: Exception) {
        // Keep the unreadable blob so a later save cannot destroy it.
        prefs.edit().putString("profiles_backup", prefs.getString("profiles", null)).apply()
        emptyList()
    }

    fun save(items: List<TunnelConfig>) {
        val arr = JSONArray()
        items.forEach { c -> arr.put(JSONObject().apply {
            c.putExtras(this)
            put("id",c.id); put("name",c.profileName); put("protocol",c.protocol.name); put("resolver",c.dnsResolver); put("nameserver",c.nameserver)
            put("key",c.dnsPublicKey); put("domain",c.tunnelDomain); put("host",c.sshHost); put("port",c.sshPort); put("username",c.sshUsername); put("password",c.sshPassword); put("draft",c.draft)
            put("kind",c.kind.name); put("v2proto",c.v2Protocol.name); put("v2net",c.v2Network.name); put("v2host",c.v2Host); put("v2port",c.v2Port)
            put("v2uuid",c.v2Uuid); put("v2tls",c.v2Tls); put("v2sni",c.v2Sni); put("v2path",c.v2WsPath); put("v2lan",c.v2BypassLan); put("vdns",c.vpnDns); put("v2dns",c.v2ViaDns); put("note",c.note); put("v2mux",c.v2Mux); put("dnsres",c.dnsResolvers); put("dnstun",c.dnsTunnels); put("rectype",c.dnsRecordType.name)
        }) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(arr.toString().toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        prefs.edit().putString("profiles", Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }
}
