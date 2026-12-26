package id.harness.hcbridge

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import id.harness.hcbridge.auth.AdminThrottle
import id.harness.hcbridge.auth.McpDb
import id.harness.hcbridge.auth.TotpSecret
import id.harness.hcbridge.auth.Tunnel
import id.harness.hcbridge.logic.BackupCrypto
import id.harness.hcbridge.logic.BackupFormatException
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 全量备份导出/导入（口令加密，见 [BackupCrypto]）。
 *
 * 覆盖切换签名（卸载重装 release APK）后会丢的全部内容：
 * - `mcp.db` 全部表（MCP 客户端/令牌/静态 key/审计/设置）；
 * - `hc_bridge` SharedPreferences（远程地址/卡片顺序/角色等设置，不含小米账号凭据）；
 * - `Secure` 里的密文值解密后一并打包，导入时用新安装的 Keystore 重新加密
 *   （Android Keystore 的密钥不可导出，直接拷 secure_prefs.xml 解不开）；
 * - 应用内语言选择。
 * 小米登录态不导出，旧备份中的小米凭据也不导入；恢复后必须重新登录。
 *
 * 导入顺序：先校验整份数据，再事务替换数据库 → 写 prefs → 写 Secure。
 * JSON/schema/数据库写入失败不会替换数据库；后续 prefs/Keystore I/O 不具备跨存储全局事务。
 * 不写入日志/不包含口令；错误消息也不带密文或口令。
 */
object Backup {

    const val MIME = "application/octet-stream"
    const val EXT = ".hcbak"
    private const val DATA_FORMAT = "hcb-backup-data"
    private const val DATA_VERSION = 1
    private const val MAX_FILE_BYTES = 15 * 1024 * 1024

    private val TABLES = listOf(
        "oauth_clients", "oauth_pending", "oauth_codes", "oauth_tokens",
        "static_keys", "audit_log", "settings",
    )
    private val SECRET_KEYS = listOf("remoteToken", TotpSecret.KEY, Tunnel.SECURE_KEY)

    fun suggestedName(): String {
        val f = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
        return "hc-bridge-backup-" + f.format(java.util.Date()) + EXT
    }

    /** 导出到 SAF Uri（ContentResolver 输出流）。password 由调用方清零；localeTag 在主线程取。 */
    @Synchronized
    fun exportTo(ctx: Context, uri: Uri, password: CharArray, localeTag: String) {
        val payload = collect(ctx, localeTag).toString()
        val envelope = BackupCrypto.encrypt(payload, password)
        val out = ctx.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("cannot open output stream")
        out.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
    }

    /** 从 SAF Uri 导入；返回备份里记录的语言标签（`""`=跟随系统，`null`=旧备份没记录）。 */
    @Synchronized
    fun importFrom(ctx: Context, uri: Uri, password: CharArray): String? {
        val input = ctx.contentResolver.openInputStream(uri) ?: throw IOException("cannot open input stream")
        val bytes = input.use { readLimited(it, MAX_FILE_BYTES) }
        val plain = BackupCrypto.decrypt(String(bytes, Charsets.UTF_8), password)
        val payload = try {
            JSONObject(plain)
        } catch (t: Throwable) {
            throw BackupFormatException("bad payload json")
        }
        return restore(ctx, payload)
    }

    // ---------------------------------------------------------------- collect

    @Synchronized
    fun collect(ctx: Context, localeTag: String = AppCompatDelegate.getApplicationLocales().toLanguageTags()): JSONObject {
        val prefs = JSONObject()
        prefs.put("hc_bridge", JSONObject().put("entries", dumpPrefs(ctx)))
        val secure = JSONObject()
        for (k in SECRET_KEYS) Secure.getString(ctx, k)?.takeIf { it.isNotBlank() }?.let { secure.put(k, it) }
        return JSONObject()
            .put("format", DATA_FORMAT)
            .put("version", DATA_VERSION)
            .put("exported_at", System.currentTimeMillis() / 1000)
            .put("app", JSONObject()
                .put("version_name", BuildConfig.VERSION_NAME)
                .put("version_code", BuildConfig.VERSION_CODE))
            .put("locale", localeTag)
            .put("prefs", prefs)
            .put("secure", secure)
            .put("mcp_db", JSONObject().put("db_version", McpDb.VERSION).put("tables", dumpTables(ctx)))
    }

    private fun dumpPrefs(ctx: Context): JSONArray {
        val arr = JSONArray()
        for ((k, v) in Prefs.get(ctx).all.toSortedMap()) {
            if (AccountStore.isCredential(k)) continue // Sign in again after restore.
            val e = JSONObject().put("key", k)
            when (v) {
                is String -> e.put("type", "s").put("value", v)
                is Int -> e.put("type", "i").put("value", v)
                is Long -> e.put("type", "l").put("value", v)
                is Float -> e.put("type", "f").put("value", v.toDouble())
                is Boolean -> e.put("type", "b").put("value", v)
                else -> continue
            }
            arr.put(e)
        }
        return arr
    }

    private fun dumpTables(ctx: Context): JSONObject {
        val helper = McpDb(ctx)
        try {
            val db = helper.readableDatabase
            val tables = JSONObject()
            db.beginTransaction()
            try {
                for (t in TABLES) tables.put(t, dumpTable(db, t))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return tables
        } finally {
            helper.close()
        }
    }

    private fun dumpTable(db: SQLiteDatabase, table: String): JSONObject {
        val cols = JSONArray()
        val rows = JSONArray()
        db.rawQuery("SELECT * FROM $table", null).use { c ->
            for (i in 0 until c.columnCount) cols.put(c.getColumnName(i))
            while (c.moveToNext()) {
                val row = JSONArray()
                for (i in 0 until c.columnCount) {
                    when (c.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> row.put(JSONObject.NULL)
                        android.database.Cursor.FIELD_TYPE_INTEGER -> row.put(c.getLong(i))
                        android.database.Cursor.FIELD_TYPE_FLOAT -> row.put(c.getDouble(i))
                        android.database.Cursor.FIELD_TYPE_STRING -> row.put(c.getString(i))
                        else -> throw BackupFormatException("unsupported blob in $table")
                    }
                }
                rows.put(row)
            }
        }
        return JSONObject().put("columns", cols).put("rows", rows)
    }

    // ---------------------------------------------------------------- restore

    /** 校验 payload → 替换数据库表 → 写 prefs → 写 Secure → 重排周期任务。返回语言标签。 */
    @Synchronized
    fun restore(ctx: Context, payload: JSONObject): String? {
        if (payload.optString("format") != DATA_FORMAT) throw BackupFormatException("bad payload format")
        if (payload.optInt("version", -1) != DATA_VERSION) throw BackupFormatException("unsupported payload version")
        val prefsJson = payload.optJSONObject("prefs")?.optJSONObject("hc_bridge")
            ?: throw BackupFormatException("missing prefs")
        val entries = parsePrefs(prefsJson)
        val secureJson = payload.optJSONObject("secure") ?: throw BackupFormatException("missing secure")
        val secrets = parseSecrets(secureJson)
        val tablesJson = payload.optJSONObject("mcp_db")?.optJSONObject("tables")
            ?: throw BackupFormatException("missing mcp_db")

        // 先完成 schema/类型校验；数据库仍未被改动
        val helper = McpDb(ctx)
        try {
            val db = helper.writableDatabase
            val parsed = parseTables(db, tablesJson)
            db.beginTransaction()
            try {
                for (t in TABLES.reversed()) db.delete(t, null, null)
                for (t in TABLES) {
                    val data = parsed[t] ?: continue
                    for (row in data.rows) {
                        val cv = ContentValues()
                        for (i in data.columns.indices) {
                            val col = data.columns[i]
                            when (val v = row[i]) {
                                null -> cv.putNull(col)
                                is String -> cv.put(col, v)
                                is Double -> cv.put(col, v)
                                is Float -> cv.put(col, v)
                                is Number -> cv.put(col, v.toLong())
                                is Boolean -> cv.put(col, if (v) 1L else 0L)
                                else -> throw BackupFormatException("bad cell type")
                            }
                        }
                        db.insertOrThrow(t, null, cv)
                    }
                }
                val ok = db.rawQuery("PRAGMA quick_check", null).use { it.moveToFirst() && it.getString(0) == "ok" }
                if (!ok) throw BackupFormatException("db integrity check failed")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            helper.close()
        }

        // Share the credential lock with save/rotate: an in-flight sync cannot
        // restore its old account between the rotation check and write.
        synchronized(Prefs) {
            val ed = Prefs.get(ctx).edit().clear()
            for (e in entries) {
                val k = e.key
                if (AccountStore.isCredential(k)) continue
                when (e.type) {
                    "s" -> ed.putString(k, e.value as String)
                    "i" -> ed.putInt(k, (e.value as Number).toInt())
                    "l" -> ed.putLong(k, (e.value as Number).toLong())
                    "f" -> ed.putFloat(k, (e.value as Number).toFloat())
                    "b" -> ed.putBoolean(k, e.value as Boolean)
                }
            }
            if (!ed.commit()) throw IOException("prefs commit failed")
        }

        // Secure：新安装的 Keystore 重新加密
        for ((k, v) in secrets) Secure.putString(ctx, k, v)

        AdminThrottle.lock()
        SyncWorker.schedule(ctx)
        SyncWorker.runNow(ctx)
        if (Prefs.mcpEnabled(ctx)) {
            runCatching { ctx.startForegroundService(Intent(ctx, McpService::class.java)) }
        } else {
            runCatching { ctx.stopService(Intent(ctx, McpService::class.java)) }
        }
        return if (payload.has("locale") && !payload.isNull("locale")) payload.optString("locale", "") else null
    }

    private data class PrefEntry(val key: String, val type: String, val value: Any)

    private fun parsePrefs(prefsJson: JSONObject): List<PrefEntry> {
        val arr = prefsJson.optJSONArray("entries") ?: throw BackupFormatException("missing prefs entries")
        val out = ArrayList<PrefEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: throw BackupFormatException("bad prefs entry")
            val k = e.optString("key", "")
            if (k.isBlank()) throw BackupFormatException("bad prefs key")
            val type = e.optString("type", "")
            val v = e.opt("value")
            val ok = when (type) {
                "s" -> v is String
                "i", "l", "f" -> v is Number
                "b" -> v is Boolean
                else -> false
            }
            if (!ok) throw BackupFormatException("bad prefs value type")
            out.add(PrefEntry(k, type, v!!))
        }
        return out
    }

    private fun parseSecrets(o: JSONObject): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        for (k in SECRET_KEYS) {
            if (!o.has(k) || o.isNull(k)) {
                out[k] = null
            } else {
                val v = o.opt(k) as? String ?: throw BackupFormatException("bad secret type")
                out[k] = v
            }
        }
        return out
    }

    private data class TableData(val columns: List<String>, val rows: List<List<Any?>>)

    private fun schemaOf(db: SQLiteDatabase, table: String): Set<String> {
        val cols = HashSet<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        return cols
    }

    private fun parseTables(db: SQLiteDatabase, tablesJson: JSONObject): Map<String, TableData> {
        val out = LinkedHashMap<String, TableData>()
        for (t in TABLES) {
            val to = tablesJson.optJSONObject(t) ?: throw BackupFormatException("missing table $t")
            val allowed = schemaOf(db, t)
            if (allowed.isEmpty()) throw BackupFormatException("unknown table $t")
            val colsArr = to.optJSONArray("columns") ?: throw BackupFormatException("bad columns $t")
            val cols = ArrayList<String>(colsArr.length())
            for (i in 0 until colsArr.length()) {
                val c = colsArr.optString(i, "")
                if (c !in allowed) throw BackupFormatException("unknown column $c in $t")
                cols.add(c)
            }
            val rowsArr = to.optJSONArray("rows") ?: throw BackupFormatException("bad rows $t")
            val rows = ArrayList<List<Any?>>(rowsArr.length())
            for (i in 0 until rowsArr.length()) {
                val r = rowsArr.optJSONArray(i) ?: throw BackupFormatException("bad row in $t")
                if (r.length() != cols.size) throw BackupFormatException("row width mismatch in $t")
                val row = ArrayList<Any?>(r.length())
                for (j in 0 until r.length()) {
                    val v = r.opt(j)
                    when (v) {
                        null, JSONObject.NULL -> row.add(null)
                        is String, is Number, is Boolean -> row.add(v)
                        else -> throw BackupFormatException("bad cell type in $t")
                    }
                }
                rows.add(row)
            }
            out[t] = TableData(cols, rows)
        }
        return out
    }

    private fun readLimited(input: java.io.InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw BackupFormatException("file too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
