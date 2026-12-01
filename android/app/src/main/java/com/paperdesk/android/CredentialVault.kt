package com.paperdesk.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only encrypted API keys are written to disk. The encryption key never leaves Android Keystore. */
class CredentialVault(context: Context, preferencesName: String = "model-settings") {
    private val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private fun account(url: String) = MessageDigest.getInstance("SHA-256").digest(ModelEndpoint.root(url).toByteArray()).joinToString("") { "%02x".format(it) }
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("paperdesk.model.v1", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("paperdesk.model.v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun read(url: String): String {
        val blob = preferences.getString("credential.${account(url)}", null) ?: return ""
        try {
            val parts = blob.split(":"); require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            return String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { error("无法解密保存的 API Key，请在模型设置中重新输入。") }
    }
    fun save(settings: ModelSettings, secret: String) {
        val root = ModelEndpoint.root(settings.baseUrl)
        require(settings.model.isNotBlank()) { "请填写模型 ID。" }
        val editor = preferences.edit()
        if (secret.isBlank()) editor.remove("credential.${account(root)}")
        else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val encrypted = Base64.encodeToString(cipher.doFinal(secret.trim().toByteArray()), Base64.NO_WRAP)
            editor.putString("credential.${account(root)}", "$iv:$encrypted")
        }
        check(editor.putString("url", root).putString("model", settings.model.trim()).putBoolean("images", settings.sendImage).commit()) { "模型设置保存失败。" }
    }
    fun settings() = ModelSettings(preferences.getString("url", "https://api.openai.com/v1")!!,
        preferences.getString("model", "")!!, preferences.getBoolean("images", false))
}
