package id.harness.hcbridge

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal class AccountStore(
    private val prefs: SharedPreferences,
    private val key: (Boolean) -> SecretKey = ::accountKey,
) {
    companion object {
        private const val SEALED = "xiaomiAccount.v1"
        private const val USER = "userId"
        private const val TOKEN = "passToken"
        fun isCredential(k: String) = k == SEALED || k == USER || k == TOKEN
    }

    fun read(): Pair<String, String>? {
        val encrypted = prefs.getString(SEALED, null)
        if (encrypted != null) return CredentialCipher.open(key(false), encrypted)
        val user = prefs.getString(USER, null) ?: return null
        val token = prefs.getString(TOKEN, null) ?: return null
        if (user.isBlank() || token.isBlank()) return null
        return (user to token).also { save(it) }
    }

    fun save(pair: Pair<String, String>) {
        val secret = key(true)
        val encrypted = CredentialCipher.seal(secret, pair)
        check(CredentialCipher.open(secret, encrypted) == pair)
        // One transaction: never remove the old values before verifying their replacement.
        check(prefs.edit().putString(SEALED, encrypted).remove(USER).remove(TOKEN).commit())
    }

    fun rotate(previous: Pair<String, String>, token: String) {
        check(read() == previous) { "Account changed during sync" }
        save(previous.first to token)
    }
}

private fun accountKey(create: Boolean): SecretKey {
    val alias = "hcbridge.xiaomi.v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    check(create) { "Missing account key" }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        generateKey()
    }
}
