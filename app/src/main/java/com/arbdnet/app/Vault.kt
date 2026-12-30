package com.arbdnet.app

import android.content.Context
import android.provider.Settings
import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Locked config files. The key is inside the app, so this stops casual reading, not a skilled reverser. */
object Vault {
    private val key = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest("arbdnet-locked-v1".toByteArray()), "AES")

    fun seal(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val data = Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
        return JSONObject().put("format", "arbdnet-locked").put("data", data).toString()
    }

    /** Returns [text] unchanged when it is not a locked file. */
    fun open(text: String): String {
        val o = JSONObject(text)
        if (o.optString("format") != "arbdnet-locked") return text
        val b = Base64.decode(o.getString("data"), Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b, 0, 12)) }
        return String(c.doFinal(b, 12, b.size - 12))
    }

    fun phoneId(ctx: Context): String = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
}
