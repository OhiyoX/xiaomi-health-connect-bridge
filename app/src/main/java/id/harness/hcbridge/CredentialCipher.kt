package id.harness.hcbridge

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object CredentialCipher {
    private const val MODE = "AES/GCM/NoPadding"

    fun seal(key: SecretKey, pair: Pair<String, String>): String {
        require(pair.first.isNotBlank() && pair.second.isNotBlank())
        val data = ByteArrayOutputStream()
        DataOutputStream(data).use { it.writeUTF(pair.first); it.writeUTF(pair.second) }
        val cipher = Cipher.getInstance(MODE)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == 12)
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(data.toByteArray()))
    }

    fun open(key: SecretKey, value: String): Pair<String, String> {
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size > 28)
        val cipher = Cipher.getInstance(MODE)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        val data = cipher.doFinal(bytes, 12, bytes.size - 12)
        return DataInputStream(ByteArrayInputStream(data)).use { it.readUTF() to it.readUTF() }
    }
}
