package id.harness.hcbridge

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import id.harness.hcbridge.auth.McpDb
import id.harness.hcbridge.auth.TotpSecret
import id.harness.hcbridge.auth.Tunnel
import id.harness.hcbridge.logic.BackupCrypto
import id.harness.hcbridge.logic.BackupCryptoException
import id.harness.hcbridge.logic.BackupFormatException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** Full encrypted files through ContentResolver, with synthetic settings/credentials/database rows. */
@RunWith(AndroidJUnit4::class)
class BackupFileTest {
    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs get() = Prefs.get(ctx)
    private val files = mutableListOf<Uri>()
    private val secrets = listOf("remoteToken", TotpSecret.KEY, Tunnel.SECURE_KEY)
    private fun password() = "synthetic-file-test-only".toCharArray()

    @Before fun prepare() {
        stopWork()
        check(prefs.edit().clear().commit())
        seed("saved")
    }

    @After fun clean() {
        stopWork()
        for (uri in files) ctx.contentResolver.delete(uri, null, null)
        check(prefs.edit().clear().commit())
        for (key in secrets) Secure.putString(ctx, key, null)
        val helper = McpDb(ctx)
        try {
            helper.writableDatabase.delete("settings", "key=?", arrayOf("backup-test"))
            helper.writableDatabase.delete("static_keys", "label=?", arrayOf("synthetic-backup-key"))
        } finally { helper.close() }
    }

    private fun stopWork() = WorkManager.getInstance(ctx).cancelAllWork().result.get(10, TimeUnit.SECONDS)

    private fun newFile(): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "hcb-test-${System.nanoTime()}.hcbak")
            put(MediaStore.MediaColumns.MIME_TYPE, Backup.MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/hcb-backup-tests")
        }
        return ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
            .also { files.add(it) }
    }

    private fun read(uri: Uri): String = ctx.contentResolver.openInputStream(uri)!!.use {
        it.readBytes().toString(Charsets.UTF_8)
    }

    private fun write(uri: Uri, value: String) = ctx.contentResolver.openOutputStream(uri, "wt")!!.use {
        it.write(value.toByteArray(Charsets.UTF_8))
    }

    private fun seed(marker: String) {
        check(prefs.edit().putString("backup-test-string", marker).putInt("backup-test-int", 42)
            .putLong("backup-test-long", 8_000_000_000L).putFloat("backup-test-float", 1.25f)
            .putBoolean("backup-test-bool", true).commit())
        for (key in secrets) Secure.putString(ctx, key, "synthetic-$marker-$key")
        val helper = McpDb(ctx)
        try {
            val db = helper.writableDatabase
            db.execSQL("INSERT OR REPLACE INTO settings(key,value) VALUES(?,?)", arrayOf("backup-test", marker))
            db.delete("static_keys", "label=?", arrayOf("synthetic-backup-key"))
            db.execSQL("INSERT INTO static_keys(label,hash,tool_policy_json,window_json,created_at) VALUES(?,?,?,?,?)",
                arrayOf("synthetic-backup-key", "synthetic-$marker-hash", "[\"query_sleep\"]", "{\"days\":7}", 1234L))
        } finally { helper.close() }
    }

    private fun assertMarker(marker: String) {
        assertEquals(marker, prefs.getString("backup-test-string", null))
        assertEquals(42, prefs.getInt("backup-test-int", 0))
        assertEquals(8_000_000_000L, prefs.getLong("backup-test-long", 0))
        assertEquals(1.25f, prefs.getFloat("backup-test-float", 0f), 0f)
        assertTrue(prefs.getBoolean("backup-test-bool", false))
        for (key in secrets) assertEquals("synthetic-$marker-$key", Secure.getString(ctx, key))
        val helper = McpDb(ctx)
        try {
            helper.readableDatabase.rawQuery("SELECT value FROM settings WHERE key=?", arrayOf("backup-test")).use {
                assertTrue(it.moveToFirst()); assertEquals(marker, it.getString(0))
            }
            helper.readableDatabase.rawQuery("SELECT hash,tool_policy_json,window_json FROM static_keys WHERE label=?",
                arrayOf("synthetic-backup-key")).use {
                assertTrue(it.moveToFirst())
                assertEquals("synthetic-$marker-hash", it.getString(0))
                assertEquals("[\"query_sleep\"]", it.getString(1))
                assertEquals("{\"days\":7}", it.getString(2))
            }
        } finally { helper.close() }
    }

    private fun export(uri: Uri) {
        val pw = password()
        try { Backup.exportTo(ctx, uri, pw, "zh-CN") } finally { pw.fill('\u0000') }
    }

    private fun importFile(uri: Uri): String? {
        val pw = password()
        return try { Backup.importFrom(ctx, uri, pw) } finally { pw.fill('\u0000') }
    }

    @Test fun encryptedFileRestoresTypesMcpSecretsAndDatabaseAfterLocalChanges() {
        Prefs.saveCreds(ctx, "synthetic-user", "synthetic-xiaomi-token")
        val file = newFile()
        export(file)
        val encrypted = read(file)
        assertEquals("hcb-backup", JSONObject(encrypted).getString("format"))
        assertFalse(encrypted.contains("synthetic-saved-remoteToken"))
        assertFalse(encrypted.contains("synthetic-xiaomi-token"))
        seed("changed")
        assertEquals("zh-CN", importFile(file))
        stopWork()
        assertMarker("saved")
        assertNull(Prefs.creds(ctx))
    }

    @Test fun wrongPasswordDoesNotReplaceCurrentData() {
        val file = newFile()
        export(file)
        seed("changed")
        val wrong = "synthetic-incorrect-password".toCharArray()
        val failure = try { runCatching { Backup.importFrom(ctx, file, wrong) }.exceptionOrNull() }
            finally { wrong.fill('\u0000') }
        assertTrue(failure is BackupCryptoException)
        assertMarker("changed")
    }

    @Test fun damagedCiphertextDoesNotReplaceCurrentData() {
        val file = newFile()
        export(file)
        val envelope = JSONObject(read(file))
        val data = envelope.getString("data")
        envelope.put("data", (if (data[0] == 'A') "B" else "A") + data.substring(1))
        write(file, envelope.toString())
        seed("changed")
        assertTrue(runCatching { importFile(file) }.exceptionOrNull() is BackupCryptoException)
        assertMarker("changed")
    }

    @Test fun malformedFileAndUnsupportedVersionDoNotReplaceCurrentData() {
        val file = newFile()
        seed("changed")
        for (text in listOf("not a backup", "", "{\"format\":\"hcb-backup\",\"version\":999}")) {
            write(file, text)
            assertTrue(runCatching { importFile(file) }.exceptionOrNull() is BackupFormatException)
            assertMarker("changed")
        }
    }

    @Test fun invalidDatabaseRowsRollBackTheWholeDatabaseAndLeavePrefsAndSecrets() {
        val payload = Backup.collect(ctx, "en")
        val table = payload.getJSONObject("mcp_db").getJSONObject("tables").getJSONObject("static_keys")
        // A duplicate primary key passes JSON/schema parsing but must fail the insert transaction.
        val rows = table.getJSONArray("rows")
        rows.put(rows.getJSONArray(0))
        val file = newFile()
        val pw = password()
        try { write(file, BackupCrypto.encrypt(payload.toString(), pw)) } finally { pw.fill('\u0000') }
        seed("changed")
        assertNotNull(runCatching { importFile(file) }.exceptionOrNull())
        assertMarker("changed")
    }

    @Test fun legacyEncryptedBackupRestoresSettingsButNotXiaomiCredentials() {
        val payload = Backup.collect(ctx, "en")
        val entries = payload.getJSONObject("prefs").getJSONObject("hc_bridge").getJSONArray("entries")
        entries.put(JSONObject().put("key", "userId").put("type", "s").put("value", "legacy-user"))
        entries.put(JSONObject().put("key", "passToken").put("type", "s").put("value", "legacy-token"))
        val file = newFile()
        val pw = password()
        try { write(file, BackupCrypto.encrypt(payload.toString(), pw)) } finally { pw.fill('\u0000') }
        seed("changed")
        Prefs.saveCreds(ctx, "current-user", "current-token")
        assertEquals("en", importFile(file))
        stopWork()
        assertMarker("saved")
        assertNull(Prefs.creds(ctx))
        assertFalse(prefs.contains("passToken"))
    }

    @Test fun oversizedFileIsRejectedBeforeAnyRestore() {
        val file = newFile()
        ctx.contentResolver.openOutputStream(file, "wt")!!.use { out ->
            val chunk = ByteArray(1024 * 1024)
            repeat(16) { out.write(chunk) }
        }
        seed("changed")
        assertNotNull(runCatching { importFile(file) }.exceptionOrNull())
        assertMarker("changed")
    }
}
