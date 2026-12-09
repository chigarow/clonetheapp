package com.clonetheapp.core.keys

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CloneKeyStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun createThenLoadReturnsSameModulusAndKeyId() {
        val dir = temp.newFolder("identity")
        val created = CloneKeyStore.loadOrCreate(dir)
        val loaded = CloneKeyStore.loadOrCreate(dir)
        assertEquals(created.keyId, loaded.keyId)
        assertEquals(
            (created.certificate.publicKey as RSAPublicKey).modulus,
            (loaded.certificate.publicKey as RSAPublicKey).modulus,
        )
    }

    @Test
    fun corruptKeystoreThrowsInputUnreadableAndNeverRegenerates() {
        val dir = temp.newFolder("identity")
        CloneKeyStore.loadOrCreate(dir)
        val p12 = File(dir, "clone-key.p12")
        val corrupt = ByteArray(64) { 'x'.code.toByte() }
        p12.writeBytes(corrupt)
        repeat(2) {
            try {
                CloneKeyStore.loadOrCreate(dir)
                fail("expected CloneException for corrupt keystore")
            } catch (e: CloneException) {
                assertEquals(INPUT_UNREADABLE, e.code)
            }
        }
        assertEquals(corrupt.toList(), p12.readBytes().toList())
    }

    @Test
    fun keystoreWithoutMetaThrowsInputUnreadable() {
        val dir = temp.newFolder("identity")
        CloneKeyStore.loadOrCreate(dir)
        File(dir, "clone-key.meta").delete()
        try {
            CloneKeyStore.loadOrCreate(dir)
            fail("expected CloneException for partial identity")
        } catch (e: CloneException) {
            assertEquals(INPUT_UNREADABLE, e.code)
        }
    }

    @Test
    fun keystoreWithoutMetaFilePresentThrowsInputUnreadable() {
        val dir = temp.newFolder("identity")
        File(dir, "clone-key.meta").writeText("deadbeef")
        try {
            CloneKeyStore.loadOrCreate(dir)
            fail("expected CloneException for partial identity")
        } catch (e: CloneException) {
            assertEquals(INPUT_UNREADABLE, e.code)
        }
    }

    @Test
    fun metaKeyIdMismatchThrowsInputUnreadable() {
        val dir = temp.newFolder("identity")
        CloneKeyStore.loadOrCreate(dir)
        File(dir, "clone-key.meta").writeText("deadbeef")
        try {
            CloneKeyStore.loadOrCreate(dir)
            fail("expected CloneException for tampered meta")
        } catch (e: CloneException) {
            assertEquals(INPUT_UNREADABLE, e.code)
        }
    }

    @Test
    fun concurrentCreatesPublishOneCompleteIdentity() {
        // Two first-use loads race the same empty directory. Both must succeed and
        // the published key/meta pair must come from one writer: a key from A with
        // meta from B is a mixed identity (or a thrown partial-storage failure).
        repeat(8) { round ->
            val dir = temp.newFolder("race-$round")
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val futures = (1..2).map {
                    pool.submit(Callable {
                        start.await()
                        CloneKeyStore.loadOrCreate(dir)
                    })
                }
                start.countDown()
                val written = futures.map { it.get(60, TimeUnit.SECONDS).keyId }.toSet()
                val final = CloneKeyStore.loadOrCreate(dir)
                assertTrue("final identity must be one of the concurrent writes", final.keyId in written)
            } finally {
                pool.shutdownNow()
            }
        }
    }
}
