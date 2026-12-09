package com.clonetheapp.core.keys

import com.clonetheapp.core.container.readBounded
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

/**
 * Local key identity storage. Load-or-create is atomic and fail-closed: corrupt or
 * partial storage throws INPUT_UNREADABLE and NEVER regenerates a replacement identity
 * (silent key rotation is a spec §5 violation).
 *
 * Concurrency contract: [loadOrCreate] and [store] share one in-process monitor, so a
 * load never observes a half-published pair and two first-use loads (or an import
 * racing a pipeline load) cannot interleave their key/meta publishes. Every store
 * writes uniquely named temp files before the two ATOMIC_MOVE publishes; the pair is
 * still two files, so a writer in another process can interleave a mismatched pair,
 * which [load] refuses typed (INPUT_UNREADABLE) instead of trusting it.
 *
 * Encrypted backup format: magic | version | salt(16B) | nonce(12B) | ciphertext,
 * PBKDF2WithHmacSHA256 (pinned iteration count), AES-256-GCM, header authenticated as AAD.
 */
object CloneKeyStore {
    const val FORMAT_VERSION = 1
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val PBKDF2_ITERATIONS = 210_000

    /**
     * Envelope header plus a PKCS12 identity is kilobytes; a few MiB is ample headroom.
     * Public so a caller's import staging cap can share it.
     */
    const val MAX_BACKUP_BYTES = 8 * 1024 * 1024

    private const val GCM_TAG_BITS = 128
    private const val KEY_BITS = 256
    private val MAGIC = "CLONEKEY".toByteArray(Charsets.US_ASCII)
    private val HEADER_BYTES = MAGIC.size + 1 + SALT_BYTES + NONCE_BYTES
    private val secureRandom = SecureRandom()

    private const val KEY_FILE = "clone-key.p12"
    private const val META_FILE = "clone-key.meta"
    private const val ALIAS = "clone"

    // Pin local-storage password: this protects the at-rest keystore AND the inner
    // PKCS12 payload stored inside the user-passphrase backup envelope (the outer
    // AES-GCM layer is keyed by the user's passphrase, not by this constant).
    private const val LOCAL_PASSWORD = "clonetheapp-local-storage"

    @Synchronized
    fun loadOrCreate(dir: File): CloneKeyHandle {
        val keystore = File(dir, KEY_FILE)
        val meta = File(dir, META_FILE)
        if (!keystore.isFile && !meta.isFile) return generate(dir)
        if (!keystore.isFile || !meta.isFile)
            throw CloneException(INPUT_UNREADABLE, META_FILE, "partial key identity storage")
        return load(keystore, meta)
    }

    fun exportEncrypted(handle: CloneKeyHandle, passphrase: CharArray, out: File) {
        try {
            val p12 = ByteArrayOutputStream()
            keystoreOf(handle).store(p12, LOCAL_PASSWORD.toCharArray())
            val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
            val nonce = ByteArray(NONCE_BYTES).also(secureRandom::nextBytes)
            val header = MAGIC + byteArrayOf(FORMAT_VERSION.toByte()) + salt + nonce
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            out.writeBytes(header + cipher.doFinal(p12.toByteArray()))
        } catch (e: CloneException) {
            throw e
        } catch (e: Exception) {
            throw CloneException(INPUT_UNREADABLE, out.name, "cannot export key backup: ${e.message}")
        }
    }

    fun importEncrypted(file: File, passphrase: CharArray, dir: File): CloneKeyHandle {
        try {
            // Bounded before anything is parsed: an oversized pick is typed, never an OOM.
            if (file.length() > MAX_BACKUP_BYTES)
                throw CloneException(INPUT_UNREADABLE, file.name, "backup exceeds maximum size")
            // The bounded read also closes growth between the length check and the read.
            val bytes = file.inputStream().use { readBounded(it, MAX_BACKUP_BYTES, file.name, INPUT_UNREADABLE) }
            if (bytes.size <= HEADER_BYTES)
                throw IllegalArgumentException("backup is shorter than the format header")
            val header = bytes.copyOfRange(0, HEADER_BYTES)
            if (!header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC))
                throw IllegalArgumentException("unrecognized backup magic")
            if (header[MAGIC.size].toInt() != FORMAT_VERSION)
                throw IllegalArgumentException("unsupported backup version")
            val salt = header.copyOfRange(MAGIC.size + 1, MAGIC.size + 1 + SALT_BYTES)
            val nonce = header.copyOfRange(HEADER_BYTES - NONCE_BYTES, HEADER_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            val p12 = cipher.doFinal(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES)
            val store = KeyStore.getInstance("PKCS12")
            store.load(ByteArrayInputStream(p12), LOCAL_PASSWORD.toCharArray())
            val key = store.getKey(ALIAS, LOCAL_PASSWORD.toCharArray()) as? PrivateKey
                ?: throw IllegalArgumentException("backup holds no private key")
            val certificate = store.getCertificate(ALIAS) as? X509Certificate
                ?: throw IllegalArgumentException("backup holds no certificate")
            val handle = CloneKeyHandle(key, certificate, CloneKeyHandle.keyId(certificate))
            store(dir, handle)
            return handle
        } catch (e: CloneException) {
            throw e
        } catch (e: Exception) {
            throw CloneException(INPUT_UNREADABLE, file.name, "cannot import key backup: ${e.message}")
        }
    }

    private fun keystoreOf(handle: CloneKeyHandle): KeyStore = KeyStore.getInstance("PKCS12").apply {
        load(null, null)
        setKeyEntry(ALIAS, handle.privateKey, LOCAL_PASSWORD.toCharArray(), arrayOf(handle.certificate))
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): SecretKey {
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(
            PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, KEY_BITS)
        )
        // Some JDK PBKDF2 providers report a non-AES algorithm name; AES needs the name.
        return javax.crypto.spec.SecretKeySpec(derived.encoded, "AES")
    }

    private fun generate(dir: File): CloneKeyHandle {
        val handle = MiniCert.generate()
        store(dir, handle)
        return handle
    }

    @Synchronized
    private fun store(dir: File, handle: CloneKeyHandle) {
        val keystore = File(dir, KEY_FILE)
        val meta = File(dir, META_FILE)
        try {
            dir.mkdirs()
            // Unique per call: a concurrent or crashed writer can never collide with
            // (or delete) another writer's temp files.
            val tmpKey = File(dir, "$KEY_FILE.${UUID.randomUUID()}.tmp")
            val tmpMeta = File(dir, "$META_FILE.${UUID.randomUUID()}.tmp")
            try {
                keystoreOf(handle).store(tmpKey.outputStream(), LOCAL_PASSWORD.toCharArray())
                tmpMeta.writeText(handle.keyId)
                // Publish both files only after they are fully written: a crash mid-publish
                // leaves a partial identity that loadOrCreate refuses to touch, never replaces.
                Files.move(tmpKey.toPath(), keystore.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                Files.move(tmpMeta.toPath(), meta.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmpKey.delete()
                tmpMeta.delete()
            }
        } catch (e: CloneException) {
            throw e
        } catch (e: Exception) {
            throw CloneException(INPUT_UNREADABLE, keystore.name, "cannot store key identity: ${e.message}")
        }
    }

    private fun load(keystore: File, meta: File): CloneKeyHandle {
        try {
            val store = KeyStore.getInstance("PKCS12")
            keystore.inputStream().use { store.load(it, LOCAL_PASSWORD.toCharArray()) }
            val key = store.getKey(ALIAS, LOCAL_PASSWORD.toCharArray()) as? PrivateKey
                ?: throw IllegalStateException("no private key under alias $ALIAS")
            val certificate = store.getCertificate(ALIAS) as? X509Certificate
                ?: throw IllegalStateException("no certificate under alias $ALIAS")
            val handle = CloneKeyHandle(key, certificate, CloneKeyHandle.keyId(certificate))
            if (meta.readText().trim() != handle.keyId)
                throw IllegalStateException("stored key id does not match keystore certificate")
            return handle
        } catch (e: CloneException) {
            throw e
        } catch (e: Exception) {
            throw CloneException(INPUT_UNREADABLE, keystore.name, "cannot load key identity: ${e.message}")
        }
    }
}
