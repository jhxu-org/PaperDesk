package com.paperdesk.android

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

data class CloudCredentials(val appKey: String, val secret: String, val root: String, val token: BaiduToken? = null, val account: String? = null)

class CloudVault(context: Context, name: String = "baidu-cloud") {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("paperdesk.baidu.v1", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("paperdesk.baidu.v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun read(): CloudCredentials? {
        val encrypted = preferences.getString("credentials", null) ?: return null
        try {
            val parts = encrypted.split(':'); require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            val json = JSONObject(String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8))
            val token = json.optJSONObject("token")?.let { BaiduToken(it.getString("access"), it.getString("refresh"), it.getLong("expiresAt")) }
            return CloudCredentials(json.getString("appKey"), json.getString("secret"), BaiduPaths.root(json.getString("root")), token, json.optional("account"))
        } catch (_: Exception) { error("无法解密网盘授权，请重新填写并登录百度网盘。") }
    }
    fun save(value: CloudCredentials) {
        val json = JSONObject().put("appKey", value.appKey).put("secret", value.secret).put("root", BaiduPaths.root(value.root)).put("account", value.account)
        value.token?.let { json.put("token", JSONObject().put("access", it.access).put("refresh", it.refresh).put("expiresAt", it.expiresAt)) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP); val ciphertext = Base64.encodeToString(cipher.doFinal(json.toString().toByteArray()), Base64.NO_WRAP)
        check(preferences.edit().putString("credentials", "$iv:$ciphertext").commit()) { "网盘授权保存失败。" }
    }
    fun clear() { check(preferences.edit().clear().commit()) { "移除网盘授权失败。" } }
}
