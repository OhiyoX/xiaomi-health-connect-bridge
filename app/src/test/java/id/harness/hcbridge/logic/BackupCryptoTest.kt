package id.harness.hcbridge.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.json.JSONObject

class BackupCryptoTest {

    @Test
    fun `roundtrip keeps payload and hides plaintext`() {
        val payload = """{"format":"hcb-backup-data","note":"敏感内容 secret-token-123"}"""
        val pw = "correct horse battery".toCharArray()
        val env = BackupCrypto.encrypt(payload, pw)
        assertTrue(env.contains("hcb-backup"))
        assertFalse(env.contains("secret-token-123"))
        assertEquals(payload, BackupCrypto.decrypt(env, pw))
        // 同一明文/口令两次加密盐和 IV 不同
        val env2 = BackupCrypto.encrypt(payload, pw)
        assertFalse(env == env2)
    }

    @Test
    fun `wrong password fails with crypto error`() {
        val env = BackupCrypto.encrypt("{}", "right-password".toCharArray())
        try {
            BackupCrypto.decrypt(env, "wrong-password".toCharArray())
            fail("expected failure")
        } catch (e: BackupCryptoException) {
            assertFalse(e.message.orEmpty().contains("wrong-password"))
        }
    }

    @Test
    fun `tampered ciphertext fails`() {
        val env = JSONObject(BackupCrypto.encrypt("hello", "password-8".toCharArray()))
        val data = env.getString("data")
        val bad = data.substring(0, data.length - 2) + (if (data.endsWith("AA")) "BB" else "AA")
        env.put("data", bad)
        try {
            BackupCrypto.decrypt(env.toString(), "password-8".toCharArray())
            fail("expected failure")
        } catch (e: BackupCryptoException) {
            // ok
        }
    }

    @Test
    fun `bad envelope fields throw format error`() {
        val env = JSONObject(BackupCrypto.encrypt("hello", "password-8".toCharArray()))
        for (mut in listOf<(JSONObject) -> Unit>(
            { it.put("format", "other") },
            { it.put("version", 2) },
            { it.put("kdf", "md5") },
            { it.put("iterations", 1) },
            { it.put("iterations", 10_000_000) },
            { it.put("iv", "AAAA") },
        )) {
            val o = JSONObject(env.toString())
            mut(o)
            try {
                BackupCrypto.decrypt(o.toString(), "password-8".toCharArray())
                fail("expected format error for $o")
            } catch (e: BackupFormatException) {
                // ok
            }
        }
        try {
            BackupCrypto.decrypt("not json", "password-8".toCharArray())
            fail("expected format error")
        } catch (e: BackupFormatException) {
            // ok
        }
    }

    @Test
    fun `empty password rejected`() {
        try {
            BackupCrypto.encrypt("{}", CharArray(0))
            fail("expected failure")
        } catch (e: IllegalArgumentException) {
            // ok
        }
        val env = BackupCrypto.encrypt("{}", "password-8".toCharArray())
        try {
            BackupCrypto.decrypt(env, CharArray(0))
            fail("expected failure")
        } catch (e: BackupCryptoException) {
            // ok
        }
    }
}
