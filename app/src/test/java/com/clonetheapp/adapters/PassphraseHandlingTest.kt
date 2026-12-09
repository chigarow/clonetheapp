package com.clonetheapp.adapters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A13 (round 2): the manager seam owns the passphrase for exactly one crypto
 * call and zeroes the caller's CharArray afterwards, on success and on failure.
 * Zeroing is observable via the array contents, never through a String copy.
 */
class PassphraseHandlingTest {

    @Test
    fun `passphrase is zeroed after a successful crypto call`() {
        val passphrase = "hunter2".toCharArray()
        val seen = withPassphraseZeroed(passphrase) { it.copyOf() }

        assertEquals("the crypto call sees the real passphrase", "hunter2", String(seen.getOrThrow()))
        assertTrue("the caller's array must be zeroed", passphrase.all { it == '\u0000' })
    }

    @Test
    fun `passphrase is zeroed when the crypto call throws`() {
        val passphrase = "hunter2".toCharArray()
        val result = withPassphraseZeroed(passphrase) { throw IllegalStateException("bad key") }

        assertTrue("the failure is returned, never rethrown past the seam", result.isFailure)
        assertTrue("a failed crypto call must still zero the passphrase", passphrase.all { it == '\u0000' })
    }

    @Test
    fun `the same array instance is passed to crypto and zeroed`() {
        val passphrase = "secret".toCharArray()
        var identity: CharArray? = null
        withPassphraseZeroed(passphrase) { identity = it }
        assertTrue("no defensive copy may outlive the call", identity === passphrase)
        assertTrue(passphrase.all { it == '\u0000' })
    }
}
