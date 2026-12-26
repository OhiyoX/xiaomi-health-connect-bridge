package id.harness.hcbridge

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Test

class AccountStoreTest {
    private val values = mutableMapOf("userId" to "test", "passToken" to "secret")
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val prefs = Proxy.newProxyInstance(javaClass.classLoader,
        arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "getString" -> values[args!![0]] ?: args[1]
            "edit" -> proxy
            "putString" -> proxy.also { values[args!![0] as String] = args[1] as String }
            "remove" -> proxy.also { values.remove(args!![0]) }
            "commit" -> true
            else -> error(method.name)
        }
    } as SharedPreferences
    private val store = AccountStore(prefs) { key }

    @Test fun migratesAndRotates() {
        val old = store.read()!!
        assertEquals("test" to "secret", old)
        assertEquals(setOf("xiaomiAccount.v1"), values.keys)
        store.rotate(old, "new")
        assertEquals("test" to "new", store.read())
        assertTrue(runCatching { store.rotate(old, "stale") }.isFailure)
        assertEquals("test" to "new", store.read())
    }

    @Test fun unavailableKeyPreservesLegacyUntilMigration() {
        val before = values.toMap()
        assertTrue(runCatching { AccountStore(prefs) { error("locked") }.read() }.isFailure)
        assertEquals(before, values)
    }

    @Test fun unreadableCiphertextNeverUsesLegacy() {
        values["xiaomiAccount.v1"] = "broken"
        assertTrue(runCatching { store.read() }.isFailure)
    }

    @Test fun randomIvAndWrongKey() {
        val pair = "user" to "token"
        val sealed = CredentialCipher.seal(key, pair)
        assertNotEquals(sealed, CredentialCipher.seal(key, pair))
        val other = KeyGenerator.getInstance("AES").generateKey()
        assertTrue(runCatching { CredentialCipher.open(other, sealed) }.isFailure)
    }
}
