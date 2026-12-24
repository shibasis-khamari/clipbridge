package com.clipbridge.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.PairingPayload
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Abstraction for encrypting values stored in [SecurePrefs], allowing pure unit tests
 * while production uses Android Keystore AES/GCM/NoPadding.
 */
interface ValueCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String
}

/**
 * Android Keystore-backed AES-256-GCM cipher (avoids deprecated EncryptedSharedPreferences on API 36).
 */
class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : ValueCipher {

    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        require(iv.size in 1..255) { "Unexpected GCM IV length: ${iv.size}" }
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        val packed = ByteArray(1 + iv.size + encrypted.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(encrypted, 0, packed, 1 + iv.size, encrypted.size)
        return Base64.getEncoder().encodeToString(packed)
    }

    override fun decrypt(ciphertext: String): String {
        val packed = Base64.getDecoder().decode(ciphertext)
        require(packed.size > 1) { "Ciphertext is too short." }
        val ivLength = packed[0].toInt() and 0xFF
        require(ivLength > 0 && packed.size > 1 + ivLength) { "Invalid IV length in ciphertext." }

        val iv = packed.copyOfRange(1, 1 + ivLength)
        val encrypted = packed.copyOfRange(1 + ivLength, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        val plaintext = cipher.doFinal(encrypted)
        return String(plaintext, Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) {
            return existing
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "clipbridge_secure_prefs_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

/**
 * Encrypted preference store persisting pairing credentials, device ID, pause flag, and onboarding flag.
 */
class SecurePrefs(
    context: Context,
    private val cipher: ValueCipher = AndroidKeystoreAesGcmCipher(),
    prefsName: String = DEFAULT_PREFS_NAME
) {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    fun getPairingPayload(): PairingPayload? {
        val raw = getDecrypted(KEY_PAIRING_PAYLOAD) ?: return null
        return PairingAuth.tryParsePairingPayload(raw)
    }

    fun setPairingPayload(payload: PairingPayload?) {
        if (payload == null) {
            prefs.edit().remove(KEY_PAIRING_PAYLOAD).apply()
            return
        }
        val json = PairingAuth.serializePairingPayload(payload)
        putEncrypted(KEY_PAIRING_PAYLOAD, json)
    }

    fun getPhoneDeviceId(): String? = getDecrypted(KEY_PHONE_DEVICE_ID)

    fun setPhoneDeviceId(deviceId: String) {
        require(deviceId.isNotBlank()) { "deviceId must not be blank." }
        putEncrypted(KEY_PHONE_DEVICE_ID, deviceId)
    }

    fun getOrCreatePhoneDeviceId(): String {
        getPhoneDeviceId()?.takeIf { it.isNotBlank() }?.let { return it }
        val created = UUID.randomUUID().toString()
        setPhoneDeviceId(created)
        return created
    }

    var isPaused: Boolean
        get() = prefs.getBoolean(KEY_IS_PAUSED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_IS_PAUSED, value).apply()
        }

    var isOnboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()
        }

    var autoSendScreenshots: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEND_SCREENSHOTS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_SEND_SCREENSHOTS, value).apply()
        }

    private fun putEncrypted(key: String, plaintext: String) {
        val encoded = cipher.encrypt(plaintext)
        prefs.edit().putString(key, encoded).apply()
    }

    private fun getDecrypted(key: String): String? {
        val encoded = prefs.getString(key, null) ?: return null
        return try {
            cipher.decrypt(encoded)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val DEFAULT_PREFS_NAME = "clipbridge_secure_prefs"
        private const val KEY_PAIRING_PAYLOAD = "pairing_payload"
        private const val KEY_PHONE_DEVICE_ID = "phone_device_id"
        private const val KEY_IS_PAUSED = "is_paused"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_AUTO_SEND_SCREENSHOTS = "auto_send_screenshots"
    }
}
