package id.harness.hcbridge.logic

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 备份信封格式错误（不是本 app 的备份、版本不支持、参数越界）。 */
class BackupFormatException(message: String) : Exception(message)

/** 备份解密失败（口令错误或密文被改动）；消息不含任何口令/明文。 */
class BackupCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 全量备份的加密封装（纯 JVM，可单测）：
 * PBKDF2WithHmacSHA256(120k 次) → AES-256-GCM；信封 JSON 只含盐/IV/密文，不含明文。
 *
 * 选配参数（iterations/salt）防篡改由 GCM 保证：改任何字段解密都会失败；
 * 解密前仍先校验版本/上限，避免恶意文件用超大迭代数拖死手机。
 */
object BackupCrypto {

    const val FORMAT = "hcb-backup"
    const val VERSION = 1
    const val KDF = "PBKDF2WithHmacSHA256"
    const val DEFAULT_ITERATIONS = 120_000
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 500_000

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128

    private val rng = SecureRandom()
    private val b64e: Base64.Encoder = Base64.getEncoder()
    private val b64d: Base64.Decoder = Base64.getDecoder()

    /** 明文 payload → 加密信封 JSON 字符串。 */
    fun encrypt(payload: String, password: CharArray, iterations: Int = DEFAULT_ITERATIONS): String {
        require(password.isNotEmpty()) { "password must not be empty" }
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            throw BackupFormatException("bad iterations")
        }
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt, iterations), GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("kdf", KDF)
            .put("iterations", iterations)
            .put("salt", b64e.encodeToString(salt))
            .put("iv", b64e.encodeToString(iv))
            .put("data", b64e.encodeToString(ciphertext))
            .toString()
    }

    /** 加密信封 JSON → 明文 payload；版本/格式不对抛 [BackupFormatException]，解密失败抛 [BackupCryptoException]。 */
    fun decrypt(envelope: String, password: CharArray): String {
        val o = try {
            JSONObject(envelope)
        } catch (t: Throwable) {
            throw BackupFormatException("not json")
        }
        if (o.optString("format") != FORMAT) throw BackupFormatException("bad format")
        if (o.optInt("version", -1) != VERSION) throw BackupFormatException("unsupported version")
        if (o.optString("kdf") != KDF) throw BackupFormatException("unsupported kdf")
        val iterations = o.optInt("iterations", -1)
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw BackupFormatException("bad iterations")
        if (password.isEmpty()) throw BackupCryptoException("empty password")
        val salt = decodePart(o, "salt", SALT_BYTES)
        val iv = decodePart(o, "iv", IV_BYTES)
        val data = try {
            b64d.decode(o.optString("data", ""))
        } catch (t: Throwable) {
            throw BackupFormatException("bad data")
        }
        if (data.isEmpty()) throw BackupFormatException("empty data")
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(password, salt, iterations), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (t: Throwable) {
            throw BackupCryptoException("decrypt failed", t)
        }
    }

    private fun decodePart(o: JSONObject, name: String, expectedBytes: Int): ByteArray {
        val b = try {
            b64d.decode(o.optString(name, ""))
        } catch (t: Throwable) {
            throw BackupFormatException("bad $name")
        }
        if (b.size != expectedBytes) throw BackupFormatException("bad $name")
        return b
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        return try {
            val key = SecretKeyFactory.getInstance(KDF).generateSecret(spec).encoded
            SecretKeySpec(key, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
