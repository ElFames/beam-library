package es.fames.beam.core

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

actual class SecureChannel actual constructor(private val sharedSecretRaw: ByteArray) {

    private companion object {
        const val SHARED_SALT = "8Gf9xY3sP8aR5jP3vH11H9qC0yJ6nN8z"
        const val ALGORITHM = "AES/GCM/NoPadding"
        const val TAG_LENGTH = 128
        const val IV_LENGTH = 12
    }

    private val sessionKey: SecretKeySpec = run {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(sharedSecretRaw)
        digest.update(SHARED_SALT.encodeToByteArray())
        SecretKeySpec(digest.digest(), "AES")
    }

    actual val fingerprint: String = BeamCrypto.numericFingerprint(sharedSecretRaw)

    actual fun encrypt(data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(ALGORITHM)
        val iv = ByteArray(IV_LENGTH)
        SecureRandom().nextBytes(iv)
        cipher.init(Cipher.ENCRYPT_MODE, sessionKey, GCMParameterSpec(TAG_LENGTH, iv))
        // Se cifra directamente detrás del IV en vez de `iv + doFinal(data)`: con archivos de varios MB
        // cada copia intermedia cuenta (en Android acabó en OutOfMemoryError).
        val output = ByteArray(IV_LENGTH + cipher.getOutputSize(data.size))
        iv.copyInto(output)
        val written = cipher.doFinal(data, 0, data.size, output, IV_LENGTH)
        return if (IV_LENGTH + written == output.size) output else output.copyOf(IV_LENGTH + written)
    }

    actual fun decrypt(encryptedDataWithIv: ByteArray): ByteArray {
        if (encryptedDataWithIv.size < IV_LENGTH) throw Exception("Datos corruptos")
        val cipher = Cipher.getInstance(ALGORITHM)
        // IV y ciphertext se leen por offset sobre el mismo array, sin sliceArray (ver encrypt).
        cipher.init(Cipher.DECRYPT_MODE, sessionKey, GCMParameterSpec(TAG_LENGTH, encryptedDataWithIv, 0, IV_LENGTH))
        return cipher.doFinal(encryptedDataWithIv, IV_LENGTH, encryptedDataWithIv.size - IV_LENGTH)
    }
}
