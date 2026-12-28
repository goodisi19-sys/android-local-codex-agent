package io.localcodex.agent.github

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores the PAT only as AES-GCM ciphertext in app-private SharedPreferences; key is non-exportable. */
class AndroidKeystoreTokenStore(context: Context) : GitHubTokenProvider {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    @Synchronized override fun token(): String? {
        val iv = prefs.getString(IV, null) ?: return null
        val encrypted = prefs.getString(DATA, null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { null }
    }

    @Synchronized fun save(token: String) {
        require(token.length in 20..512 && token.matches(Regex("[A-Za-z0-9_]+"))) { "Invalid GitHub token" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ciphertext = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString(IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).putString(DATA, Base64.encodeToString(ciphertext, Base64.NO_WRAP)).commit()) { "Could not save GitHub token" }
    }

    @Synchronized fun clear() { check(prefs.edit().remove(IV).remove(DATA).commit()) { "Could not clear GitHub token" }; Unit }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    private companion object {
        const val PREFS = "github_secure_token"
        const val IV = "iv"
        const val DATA = "ciphertext"
        const val KEY_ALIAS = "neurofusion.github.pat.aesgcm.v1"
    }
}
