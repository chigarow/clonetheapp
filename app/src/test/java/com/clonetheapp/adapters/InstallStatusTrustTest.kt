package com.clonetheapp.adapters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B3 (bug hunt): the app-local status broadcast can be spoofed (predictable
 * session ids), so its EXTRA_INTENT is untrusted. Only a confirmation component
 * held by an installer-privileged package may be wrapped and launched.
 */
class InstallStatusTrustTest {

    @Test
    fun `installer-held confirm component is trusted`() {
        assertEquals(
            "com.android.packageinstaller",
            trustedConfirmTarget("com.android.packageinstaller") { it == "com.android.packageinstaller" },
        )
    }

    @Test
    fun `foreign confirm component is dropped`() {
        assertNull(trustedConfirmTarget("com.evil.app") { false })
    }

    @Test
    fun `componentless confirm intent is dropped`() {
        assertNull(trustedConfirmTarget(null) { true })
    }
}
