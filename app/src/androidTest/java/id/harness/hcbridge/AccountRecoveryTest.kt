package id.harness.hcbridge

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import java.util.concurrent.TimeUnit

/** Real Keystore / SharedPreferences / WorkManager paths, using synthetic accounts only. */
@RunWith(AndroidJUnit4::class)
class AccountRecoveryTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context get() = instrumentation.targetContext
    private val prefs get() = Prefs.get(ctx)
    private val manager get() = ctx.getSystemService(NotificationManager::class.java)
    private val work get() = WorkManager.getInstance(ctx)
    private val alias = "hcbridge.xiaomi.v1"

    @Before fun prepare() {
        work.cancelAllWork().result.get(10, TimeUnit.SECONDS)
        check(prefs.edit().clear().commit())
        deleteKey()
        manager.cancelAll()
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(ctx.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @After fun clean() {
        work.cancelAllWork().result.get(10, TimeUnit.SECONDS)
        check(prefs.edit().clear().commit())
        Secure.putString(ctx, "remoteToken", null)
        deleteKey()
        manager.cancelAll()
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun deleteKey() = keyStore().deleteEntry(alias)

    @Test fun legacyCredentialsMigrateWithRealNonExportableKey() {
        check(prefs.edit().putString("userId", "synthetic-user")
            .putString("passToken", "synthetic-old-token").commit())
        assertEquals("synthetic-user" to "synthetic-old-token", Prefs.creds(ctx))
        assertFalse(prefs.contains("userId"))
        assertFalse(prefs.contains("passToken"))
        val sealed = prefs.getString("xiaomiAccount.v1", null)!!
        assertFalse(sealed.contains("synthetic-old-token"))
        val key = keyStore().getKey(alias, null)
        assertEquals("AES", key.algorithm)
        assertNull("Android Keystore key must not be exportable", key.encoded)
        val old = Prefs.creds(ctx)!!
        Prefs.savePassToken(ctx, old, "synthetic-rotated-token")
        assertEquals(old.first to "synthetic-rotated-token", Prefs.creds(ctx))
        assertTrue(runCatching { Prefs.savePassToken(ctx, old, "stale-token") }.isFailure)
    }

    @Test fun lostKeyProducesActionableNotificationAndFreshSignInRecovers() {
        Prefs.saveCreds(ctx, "synthetic-user", "synthetic-token")
        val sealed = prefs.getString("xiaomiAccount.v1", null)
        deleteKey()
        assertNull(Prefs.creds(ctx))
        assertEquals("Failed reads must preserve the encrypted value", sealed,
            prefs.getString("xiaomiAccount.v1", null))
        assertFalse(prefs.contains("passToken"))

        SyncWorker.runNow(ctx)
        val deadline = System.currentTimeMillis() + 20_000
        var finished = false
        while (System.currentTimeMillis() < deadline) {
            val states = work.getWorkInfosForUniqueWork("hc-sync-now").get(5, TimeUnit.SECONDS)
            if (states.isNotEmpty() && states.all { it.state.isFinished }) {
                finished = true
                break
            }
            Thread.sleep(100)
        }
        assertTrue("No-account sync must terminate without reaching the cloud", finished)
        val notification = manager.activeNotifications.single { it.id == 4712 }.notification
        assertNotNull("The recovery notification must have a sign-in action", notification.contentIntent)
        assertEquals(ctx.packageName, notification.contentIntent.creatorPackage)

        Prefs.saveCreds(ctx, "synthetic-new-user", "synthetic-new-token")
        assertEquals("synthetic-new-user" to "synthetic-new-token", Prefs.creds(ctx))
        assertFalse(prefs.contains("userId"))
        assertFalse(prefs.contains("passToken"))
    }

    @Test fun unreadableCiphertextDoesNotUseLegacyAndNewSignInReplacesIt() {
        check(prefs.edit().putString("xiaomiAccount.v1", "broken")
            .putString("userId", "legacy-user").putString("passToken", "legacy-token").commit())
        assertNull(Prefs.creds(ctx))
        Prefs.saveCreds(ctx, "synthetic-new-user", "synthetic-new-token")
        assertEquals("synthetic-new-user" to "synthetic-new-token", Prefs.creds(ctx))
        assertFalse(prefs.contains("passToken"))
    }

    private fun entries(payload: JSONObject): JSONArray = payload.getJSONObject("prefs")
        .getJSONObject("hc_bridge").getJSONArray("entries")

    @Test fun backupExcludesBothCredentialFormatsButKeepsMcpCredentials() {
        check(prefs.edit().putString("userId", "legacy-user").putString("passToken", "legacy-token")
            .putString("unrelated", "kept").commit())
        Secure.putString(ctx, "remoteToken", "synthetic-mcp-token")
        val legacy = Backup.collect(ctx, "en")
        val legacyKeys = (0 until entries(legacy).length()).map { entries(legacy).getJSONObject(it).getString("key") }
        assertFalse(legacyKeys.any(AccountStore::isCredential))
        assertEquals("synthetic-mcp-token", legacy.getJSONObject("secure").getString("remoteToken"))
        Prefs.creds(ctx) // migrate before the second export
        val encrypted = Backup.collect(ctx, "en")
        val encryptedKeys = (0 until entries(encrypted).length()).map { entries(encrypted).getJSONObject(it).getString("key") }
        assertFalse(encryptedKeys.any(AccountStore::isCredential))
        assertTrue(encryptedKeys.contains("unrelated"))
    }

    @Test fun oldBackupCannotRestoreXiaomiCredentialsOrKeepCurrentAccount() {
        Prefs.saveCreds(ctx, "current-user", "current-token")
        val previous = Prefs.creds(ctx)!!
        val payload = Backup.collect(ctx, "en")
        for ((key, value) in listOf("userId" to "old-user", "passToken" to "old-token",
                "xiaomiAccount.v1" to prefs.getString("xiaomiAccount.v1", null)!!)) {
            entries(payload).put(JSONObject().put("key", key).put("type", "s").put("value", value))
        }
        Backup.restore(ctx, payload)
        assertNull(Prefs.creds(ctx))
        assertFalse(prefs.all.keys.any(AccountStore::isCredential))
        assertTrue(runCatching { Prefs.savePassToken(ctx, previous, "stale-sync-token") }.isFailure)
        assertNull(Prefs.creds(ctx))
    }

    @Test fun newBackupRestoresSettingsAndMcpButRequiresFreshXiaomiSignIn() {
        Prefs.saveCreds(ctx, "synthetic-user", "synthetic-token")
        check(prefs.edit().putString("unrelated", "saved-setting").commit())
        Secure.putString(ctx, "remoteToken", "synthetic-mcp-token")
        val payload = Backup.collect(ctx, "en")
        Prefs.saveCreds(ctx, "other-user", "other-token")
        check(prefs.edit().putString("unrelated", "changed-setting").commit())
        Secure.putString(ctx, "remoteToken", "changed-mcp-token")
        assertEquals("en", Backup.restore(ctx, payload))
        work.cancelAllWork().result.get(10, TimeUnit.SECONDS)
        assertNull(Prefs.creds(ctx))
        assertEquals("saved-setting", prefs.getString("unrelated", null))
        assertEquals("synthetic-mcp-token", Secure.getString(ctx, "remoteToken"))
        Prefs.saveCreds(ctx, "signed-in-again", "new-token")
        assertEquals("signed-in-again" to "new-token", Prefs.creds(ctx))
    }
}
