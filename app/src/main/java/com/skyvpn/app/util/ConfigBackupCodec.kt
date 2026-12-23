package com.skyvpn.app.util

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Backup config terenkripsi AES-GCM dengan password (setara ConfigBackupCodec 1FTunnel). */
object ConfigBackupCodec {
    private const val PREFIX = "SKYNET-BACKUP-V1:"
    fun encrypt(plain: String, password: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        val body = salt + iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(body, Base64.NO_WRAP)
    }
    fun decrypt(payload: String, password: String): String? = runCatching {
        val body = Base64.decode(payload.removePrefix(PREFIX).trim(), Base64.DEFAULT)
        val salt = body.copyOfRange(0, 16); val iv = body.copyOfRange(16, 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        String(cipher.doFinal(body.copyOfRange(28, body.size)), Charsets.UTF_8)
    }.getOrNull()
    fun isBackup(payload: String) = payload.trim().startsWith(PREFIX)
    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }
}
