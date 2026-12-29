package dev.ferroustv.app.bridge

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import dev.ferroustv.app.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AES-256-GCM key wrapper using AndroidKeyStore directly
 * (no androidx.security:security-crypto dependency).
 *
 * Persists the wrapped 32-byte database key to `filesDir/key.blob` using the
 * exact binary layout: `12B IV || 32B ciphertext || 16B GCM tag` (60 bytes).
 *
 * Fails closed on corruption, tampering, or keystore errors instead of
 * silently regenerating a key and orphaning encrypted user data.
 */
class KeystoreBridge(private val context: Context) {

    private val keyLock = Any()

    private val blobFile: File
        get() = File(context.filesDir, BLOB_FILE_NAME)

    /**
     * Loads and unwraps the existing database key from `key.blob`, or generates
     * and wraps a fresh 32-byte key on first launch.
     *
     * Caller MUST zeroize the returned array after use.
     */
    @Throws(SecurityException::class)
    fun loadOrCreateDatabaseKey(): ByteArray = synchronized(keyLock) {
        val masterKey = getOrCreateMasterKey()
        if (BuildConfig.DEBUG) {
            logSecurityLevel(masterKey)
        }

        return if (blobFile.exists()) {
            unwrapKey(masterKey, blobFile)
        } else {
            val newKey = ByteArray(DB_KEY_SIZE_BYTES)
            try {
                SecureRandom().nextBytes(newKey)
                wrapAndWriteKey(masterKey, newKey, blobFile)
                newKey.copyOf()
            } finally {
                newKey.fill(0)
            }
        }
    }

    /** Deletes the wrapped key blob and the AndroidKeyStore master key. */
    fun deleteKeyMaterial() = synchronized(keyLock) {
        val tmpFile = File(context.filesDir, "$BLOB_FILE_NAME.tmp")
        if (tmpFile.exists()) {
            tmpFile.delete()
        }
        if (blobFile.exists()) {
            blobFile.delete()
        }
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) {
            keyStore.deleteEntry(KEY_ALIAS)
        }
    }

    private fun getOrCreateMasterKey(): SecretKey {
        return try {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()

            generator.init(spec)
            generator.generateKey()
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            throw SecurityException("Failed to get or create AndroidKeyStore master key", e)
        }
    }

    private fun wrapAndWriteKey(masterKey: SecretKey, plainKey: ByteArray, destination: File) {
        val blob = ByteArray(BLOB_SIZE_BYTES)
        var ctAndTag: ByteArray? = null
        val tmpFile = File(destination.parentFile, "$BLOB_FILE_NAME.tmp")
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, masterKey)

            val iv = cipher.iv
            if (iv.size != IV_SIZE_BYTES) {
                throw SecurityException("Unexpected GCM IV length: ${iv.size}")
            }

            val encrypted = cipher.doFinal(plainKey)
            ctAndTag = encrypted
            if (encrypted.size != DB_KEY_SIZE_BYTES + TAG_SIZE_BYTES) {
                throw SecurityException("Unexpected wrapped key length: ${encrypted.size}")
            }

            System.arraycopy(iv, 0, blob, 0, IV_SIZE_BYTES)
            System.arraycopy(encrypted, 0, blob, IV_SIZE_BYTES, encrypted.size)

            FileOutputStream(tmpFile).use { fos ->
                fos.write(blob)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(destination)) {
                tmpFile.delete()
                throw SecurityException("Failed to atomically commit $BLOB_FILE_NAME")
            }
        } catch (e: SecurityException) {
            if (tmpFile.exists()) tmpFile.delete()
            throw e
        } catch (e: Exception) {
            if (tmpFile.exists()) tmpFile.delete()
            throw SecurityException("Failed to wrap and persist database key", e)
        } finally {
            blob.fill(0)
            ctAndTag?.fill(0)
        }
    }

    private fun unwrapKey(masterKey: SecretKey, source: File): ByteArray {
        val blob = try {
            source.readBytes()
        } catch (e: Exception) {
            throw SecurityException("Failed to read key.blob", e)
        }
        if (blob.size != BLOB_SIZE_BYTES) {
            blob.fill(0)
            throw SecurityException("Corrupted key.blob size: expected $BLOB_SIZE_BYTES, got ${blob.size}")
        }

        val iv = blob.copyOfRange(0, IV_SIZE_BYTES)
        val ctAndTag = blob.copyOfRange(IV_SIZE_BYTES, BLOB_SIZE_BYTES)
        blob.fill(0)

        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(TAG_SIZE_BITS, iv))
            val plainKey = cipher.doFinal(ctAndTag)
            if (plainKey.size != DB_KEY_SIZE_BYTES) {
                plainKey.fill(0)
                throw SecurityException("Unwrapped key has invalid size: ${plainKey.size}")
            }
            plainKey
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            throw SecurityException("Failed to unwrap database key from key.blob", e)
        } finally {
            iv.fill(0)
            ctAndTag.fill(0)
        }
    }

    private fun logSecurityLevel(secretKey: SecretKey) {
        try {
            val factory = SecretKeyFactory.getInstance(secretKey.algorithm, KEYSTORE_PROVIDER)
            val keyInfo = factory.getKeySpec(secretKey, KeyInfo::class.java) as KeyInfo
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val level = when (keyInfo.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> "STRONGBOX"
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> "SOFTWARE"
                    KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> "UNKNOWN_SECURE"
                    else -> "UNKNOWN(${keyInfo.securityLevel})"
                }
                Log.i(TAG, "Keystore master key security level: $level")
            } else {
                @Suppress("DEPRECATION")
                val hw = keyInfo.isInsideSecureHardware
                Log.i(TAG, "Keystore master key insideSecureHardware=$hw")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to inspect KeyInfo security level", e)
        }
    }

    companion object {
        private const val TAG = "KeystoreBridge"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "ferroustv_db_master_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val BLOB_FILE_NAME = "key.blob"

        private const val IV_SIZE_BYTES = 12
        private const val DB_KEY_SIZE_BYTES = 32
        private const val TAG_SIZE_BYTES = 16
        private const val TAG_SIZE_BITS = TAG_SIZE_BYTES * 8
        private const val BLOB_SIZE_BYTES = IV_SIZE_BYTES + DB_KEY_SIZE_BYTES + TAG_SIZE_BYTES
    }
}
