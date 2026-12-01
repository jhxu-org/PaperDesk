package com.paperdesk.android

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VaultTests {
    @Test fun encryptedKeysPersistAndRemainBoundToTheirEndpoint() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "qa-vault-${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            val settings = ModelSettings("https://example.com/v1", "test-model")
            val secret = "test-only-${UUID.randomUUID()}"
            CredentialVault(context, name).save(settings, secret)
            assertFalse(preferences.all.values.any { it.toString().contains(secret) })
            assertEquals(secret, CredentialVault(context, name).read("https://example.com/v1/chat/completions/"))
            assertEquals("", CredentialVault(context, name).read("https://another.example.com/v1"))
            CredentialVault(context, name).save(settings, "")
            assertEquals("", CredentialVault(context, name).read(settings.baseUrl))
        } finally { context.deleteSharedPreferences(name) }
    }
}
