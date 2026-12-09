package com.clonetheapp.core.keys

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.security.interfaces.RSAPublicKey

class BackupFormatTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun exportDeleteImportRestoresSameModulus() {
        val dir = temp.newFolder("identity")
        val handle = CloneKeyStore.loadOrCreate(dir)
        val backup = File(temp.root, "backup.clonekey")
        CloneKeyStore.exportEncrypted(handle, "correct horse".toCharArray(), backup)
        File(dir, "clone-key.p12").delete()
        File(dir, "clone-key.meta").delete()
        val restored = CloneKeyStore.importEncrypted(backup, "correct horse".toCharArray(), dir)
        assertEquals(handle.keyId, restored.keyId)
        assertEquals(
            (handle.certificate.publicKey as RSAPublicKey).modulus,
            (restored.certificate.publicKey as RSAPublicKey).modulus,
        )
        assertEquals(handle.keyId, CloneKeyStore.loadOrCreate(dir).keyId)
    }

    @Test
    fun wrongPassphraseThrowsInputUnreadable() {
        val dir = temp.newFolder("identity")
        val handle = CloneKeyStore.loadOrCreate(dir)
        val backup = File(temp.root, "backup.clonekey")
        CloneKeyStore.exportEncrypted(handle, "right passphrase".toCharArray(), backup)
        try {
            CloneKeyStore.importEncrypted(backup, "wrong passphrase".toCharArray(), temp.newFolder("other"))
            fail("expected CloneException for wrong passphrase")
        } catch (e: CloneException) {
            assertEquals(INPUT_UNREADABLE, e.code)
        }
    }

    @Test
    fun tamperedCiphertextFailsGcmTagAsInputUnreadable() {
        val dir = temp.newFolder("identity")
        val handle = CloneKeyStore.loadOrCreate(dir)
        val backup = File(temp.root, "backup.clonekey")
        CloneKeyStore.exportEncrypted(handle, "pass".toCharArray(), backup)
        val bytes = backup.readBytes()
        val headerBytes = 8 + 1 + CloneKeyStore.SALT_BYTES + CloneKeyStore.NONCE_BYTES
        assertTrue(bytes.size > headerBytes)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x01).toByte()
        backup.writeBytes(bytes)
        try {
            CloneKeyStore.importEncrypted(backup, "pass".toCharArray(), temp.newFolder("other"))
            fail("expected CloneException for tampered backup")
        } catch (e: CloneException) {
            assertEquals(INPUT_UNREADABLE, e.code)
        }
    }

    @Test
    fun oversizedBackupIsRejectedTypedBeforeReading() {
        val backup = File(temp.root, "oversized.clonekey")
        // Sparse multi-MiB file: ample for any real PKCS12 identity plus envelope.
        RandomAccessFile(backup, "rw").use { it.setLength(32L * 1024 * 1024) }
        val e = try {
            CloneKeyStore.importEncrypted(backup, "pass".toCharArray(), temp.newFolder("other"))
            throw AssertionError("expected CloneException for an oversized backup")
        } catch (e: CloneException) {
            e
        }
        assertEquals(INPUT_UNREADABLE, e.code)
        assertEquals(backup.name, e.member)
        assertTrue("must fail on size, not on parsing", e.detail?.contains("maximum size") == true)
    }

    @Test
    fun formatConstantsArePinned() {
        assertEquals(1, CloneKeyStore.FORMAT_VERSION)
        assertEquals(16, CloneKeyStore.SALT_BYTES)
        assertEquals(12, CloneKeyStore.NONCE_BYTES)
        assertEquals(210_000, CloneKeyStore.PBKDF2_ITERATIONS)
        assertEquals(8 * 1024 * 1024, CloneKeyStore.MAX_BACKUP_BYTES)
        val dir = temp.newFolder("identity")
        val backup = File(temp.root, "backup.clonekey")
        CloneKeyStore.exportEncrypted(CloneKeyStore.loadOrCreate(dir), "pass".toCharArray(), backup)
        val bytes = backup.readBytes()
        assertArrayEquals("CLONEKEY".toByteArray(Charsets.US_ASCII), bytes.copyOfRange(0, 8))
        assertEquals(1, bytes[8].toInt())
        val headerBytes = 8 + 1 + 16 + 12
        assertTrue("ciphertext follows a $headerBytes-byte header", bytes.size > headerBytes + 16)
    }
}
