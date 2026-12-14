//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Files encrypted with an AES-256-GCM key of the Android Keystore, which cannot be read back out: what of the profile
 * has to stay in the app's files, its passwords among it, is of no use outside this device. The file is [MAGIC], the
 * 12-byte IV, then the ciphertext with its tag; the file's name is authenticated with it.
 */
object SealedFile {
    private const val ALIAS = "mcx-profile"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private val MAGIC = "MCXSEAL1".toByteArray()

    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
    }

    private fun sealed(bytes: ByteArray) =
        bytes.size > MAGIC.size + IV_BYTES && bytes.copyOf(MAGIC.size).contentEquals(MAGIC)

    /** Writes [text] encrypted; [file] is replaced whole or not at all. */
    fun write(file: File, text: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(file.name.toByteArray()) }
        val body = cipher.doFinal(text.toByteArray())
        val next = File(file.parentFile, "${file.name}.new")
        next.writeBytes(MAGIC + cipher.iv + body)
        if (!next.renameTo(file)) { next.delete(); throw java.io.IOException("cannot write ${file.name}") }
    }

    /** The text of [file]. A plain file, as `lab/androidlab.py` puts it there, is encrypted at its first reading. */
    @Synchronized fun read(file: File): String {
        val bytes = file.readBytes()
        if (!sealed(bytes)) return String(bytes).also { write(file, it) }
        try {
            val iv = GCMParameterSpec(TAG_BITS, bytes, MAGIC.size, IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), iv); updateAAD(file.name.toByteArray()) }
            val start = MAGIC.size + IV_BYTES
            return String(cipher.doFinal(bytes, start, bytes.size - start))
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("${file.name} cannot be decrypted on this device: import the MCX profile again", e)
        }
    }
}
