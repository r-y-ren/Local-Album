package com.renyxin.localalbum.core.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores SMB credentials wrapped by an Android Keystore AES-GCM key inside app-private files.
 * Plaintext SMB passwords are never persisted in Room or DataStore.
 */
class SmbCredentialStore(
    private val storageDir: File,
    private val cipherDelegate: AeadCipherDelegate = AndroidKeyStoreAeadCipherDelegate(),
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) {
    constructor(context: Context) : this(
        storageDir = File(context.filesDir, CREDENTIALS_DIR_NAME),
    )

    interface AeadCipherDelegate {
        fun encrypt(keyAlias: String, plaintext: ByteArray): ByteArray
        fun decrypt(keyAlias: String, payload: ByteArray): ByteArray
        fun deleteKey(keyAlias: String)
    }

    private val lock = Any()

    fun putSecret(credentialKey: String, password: CharArray) {
        val safeName = safeFileName(credentialKey)
        synchronized(lock) {
            if (!storageDir.exists() && !storageDir.mkdirs() && !storageDir.isDirectory) {
                throw IOException("Unable to create SMB credential store directory")
            }
            val plainBytes = charsToUtf8Bytes(password)
            val encrypted = try {
                cipherDelegate.encrypt(keyAlias, plainBytes)
            } finally {
                Arrays.fill(plainBytes, 0.toByte())
            }
            val target = File(storageDir, safeName)
            val tmp = File(storageDir, ".tmp_${UUID.randomUUID()}_$safeName")
            var moved = false
            try {
                tmp.writeBytes(encrypted)
                try {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: IOException) {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                moved = true
            } finally {
                if (!moved) {
                    tmp.delete()
                }
            }
        }
    }

    fun putSecret(credentialKey: String, password: String) {
        val chars = password.toCharArray()
        try {
            putSecret(credentialKey, chars)
        } finally {
            Arrays.fill(chars, '\u0000')
        }
    }

    fun getSecret(credentialKey: String): CharArray? {
        if (credentialKey.isBlank()) return null
        val safeName = safeFileName(credentialKey)
        synchronized(lock) {
            val target = File(storageDir, safeName)
            if (!target.exists() || !target.isFile) return null
            val payload = target.readBytes()
            val plainBytes = cipherDelegate.decrypt(keyAlias, payload)
            return try {
                utf8BytesToChars(plainBytes)
            } finally {
                Arrays.fill(plainBytes, 0.toByte())
            }
        }
    }

    fun deleteSecret(credentialKey: String): Boolean {
        if (credentialKey.isBlank()) return false
        val safeName = safeFileName(credentialKey)
        synchronized(lock) {
            val target = File(storageDir, safeName)
            return if (target.exists()) target.delete() else false
        }
    }

    fun hasSecret(credentialKey: String): Boolean {
        if (credentialKey.isBlank()) return false
        val safeName = safeFileName(credentialKey)
        synchronized(lock) {
            val target = File(storageDir, safeName)
            return target.exists() && target.isFile
        }
    }

    private fun safeFileName(credentialKey: String): String {
        require(credentialKey.isNotBlank() && '\u0000' !in credentialKey) {
            "credentialKey must be non-blank"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(credentialKey.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "$hex.enc"
    }

    private fun charsToUtf8Bytes(chars: CharArray): ByteArray {
        val byteBuf = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
        val bytes = ByteArray(byteBuf.remaining())
        byteBuf.get(bytes)
        if (byteBuf.hasArray()) {
            Arrays.fill(byteBuf.array(), 0.toByte())
        }
        return bytes
    }

    private fun utf8BytesToChars(bytes: ByteArray): CharArray {
        val charBuf = Charsets.UTF_8.decode(ByteBuffer.wrap(bytes))
        val chars = CharArray(charBuf.remaining())
        charBuf.get(chars)
        if (charBuf.hasArray()) {
            Arrays.fill(charBuf.array(), '\u0000')
        }
        return chars
    }

    class AndroidKeyStoreAeadCipherDelegate : AeadCipherDelegate {
        override fun encrypt(keyAlias: String, plaintext: ByteArray): ByteArray {
            val key = getOrCreateKey(keyAlias)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            require(iv.size == IV_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
            val ciphertext = cipher.doFinal(plaintext)
            return ByteArray(IV_BYTES + ciphertext.size).apply {
                System.arraycopy(iv, 0, this, 0, IV_BYTES)
                System.arraycopy(ciphertext, 0, this, IV_BYTES, ciphertext.size)
            }
        }

        override fun decrypt(keyAlias: String, payload: ByteArray): ByteArray {
            require(payload.size > IV_BYTES) { "Corrupt encrypted credential payload" }
            val key = getOrCreateKey(keyAlias)
            val iv = payload.copyOfRange(0, IV_BYTES)
            val ciphertext = payload.copyOfRange(IV_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }

        override fun deleteKey(keyAlias: String) {
            val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            if (keyStore.containsAlias(keyAlias)) {
                keyStore.deleteEntry(keyAlias)
            }
        }

        private fun getOrCreateKey(keyAlias: String): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            val existing = keyStore.getKey(keyAlias, null) as? SecretKey
            if (existing != null) return existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generator.init(spec)
            return generator.generateKey()
        }
    }

    /**
     * Pure-JVM AES/GCM/NoPadding delegate for unit testing without AndroidKeyStore.
     */
    class InMemoryAeadCipherDelegate(
        private val keyBytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) },
    ) : AeadCipherDelegate {
        private val random = SecureRandom()
        private val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")

        override fun encrypt(keyAlias: String, plaintext: ByteArray): ByteArray {
            val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val ciphertext = cipher.doFinal(plaintext)
            return ByteArray(IV_BYTES + ciphertext.size).apply {
                System.arraycopy(iv, 0, this, 0, IV_BYTES)
                System.arraycopy(ciphertext, 0, this, IV_BYTES, ciphertext.size)
            }
        }

        override fun decrypt(keyAlias: String, payload: ByteArray): ByteArray {
            require(payload.size > IV_BYTES) { "Corrupt encrypted credential payload" }
            val iv = payload.copyOfRange(0, IV_BYTES)
            val ciphertext = payload.copyOfRange(IV_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }

        override fun deleteKey(keyAlias: String) = Unit
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "localalbum_smb_master_v1"
        const val CREDENTIALS_DIR_NAME = "smb_credentials"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}
