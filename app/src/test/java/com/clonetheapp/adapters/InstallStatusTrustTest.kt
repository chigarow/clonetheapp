package com.clonetheapp.adapters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B3 (bug hunt): the app-local status broadcast can be spoofed (predictable
 * session ids), so its EXTRA_INTENT is untrusted. Only a confirmation target
 * held by an installer-privileged package, or a system/privileged app (the
 * permissioncontroller/packageinstaller confirm UI does not itself hold
 * INSTALL_PACKAGES; the system server performs the install), may be wrapped and
 * launched.
 *
 * The platform's pending-action confirm intent is package-scoped and has NO
 * component (AOSP PackageInstallerSession.sendPendingUserActionIntent), so the
 * trust target falls back to the intent package when the component is absent.
 *
 * A5 (round 2): below API 33 ContextCompat RECEIVER_NOT_EXPORTED is ignored, so
 * the status receiver is registered with a signature-protected custom permission
 * there instead. The registration seam pins which guard each API uses.
 */
class InstallStatusTrustTest {

    private fun systemOnly(pkg: String, system: Boolean) = trustedConfirmTarget(pkg, isInstaller = { false }, isSystem = { system })

    @Test
    fun `installer-held confirm component is trusted`() {
        assertEquals(
            "com.android.packageinstaller",
            trustedConfirmTarget("com.android.packageinstaller", isInstaller = { true }, isSystem = { false }),
        )
    }

    @Test
    fun `system packageinstaller without INSTALL_PACKAGES is trusted`() {
        assertEquals(
            "com.google.android.packageinstaller",
            systemOnly("com.google.android.packageinstaller", system = true),
        )
    }

    @Test
    fun `privileged permissioncontroller confirm component is trusted`() {
        assertEquals(
            "com.android.permissioncontroller",
            systemOnly("com.android.permissioncontroller", system = true),
        )
    }

    @Test
    fun `foreign non-installer confirm component is dropped`() {
        assertNull("A5: a sideloaded app with no INSTALL_PACKAGES must never be launched", systemOnly("com.evil.app", system = false))
    }

    @Test
    fun `componentless confirm intent is dropped when it has no package either`() {
        assertNull(trustedConfirmTarget(null, null, isInstaller = { true }, isSystem = { true }))
    }

    // --- platform pending-action shape (AOSP sendPendingUserActionIntent): package, no component ---

    private val platformIsSystem: (String) -> Boolean = { it == "com.google.android.packageinstaller" }

    @Test
    fun `componentless platform confirm intent package is trusted when system`() {
        assertEquals(
            "com.google.android.packageinstaller",
            trustedConfirmTarget(
                componentPackage = null,
                intentPackage = "com.google.android.packageinstaller",
                isInstaller = { false },
                isSystem = platformIsSystem,
            ),
        )
    }

    @Test
    fun `componentless confirm intent with a foreign package is dropped`() {
        assertNull(
            trustedConfirmTarget(
                componentPackage = null,
                intentPackage = "com.evil.app",
                isInstaller = { false },
                isSystem = platformIsSystem,
            ),
        )
    }

    @Test
    fun `componented confirm stays authoritative over a trusted intent package`() {
        assertNull(
            "a supplied foreign component must never be launched, even when the intent package is trusted",
            trustedConfirmTarget(
                componentPackage = "com.evil.app",
                intentPackage = "com.google.android.packageinstaller",
                isInstaller = { false },
                isSystem = platformIsSystem,
            ),
        )
    }

    // --- registration guard seam: API 26-32 permission vs 33+ flag ---

    @Test
    fun `api 26 to 32 register with the signature permission`() {
        for (api in listOf(26, 32)) {
            val plan = statusReceiverRegistration(api)
            assertEquals("API $api must guard the receiver with the custom signature permission", STATUS_RECEIVER_PERMISSION, plan.permission)
            assertEquals("the not-exported flag does not exist below 33 and is not passed", 0, plan.flags)
        }
    }

    @Test
    fun `api 33 and above register not exported`() {
        for (api in listOf(33, 36)) {
            val plan = statusReceiverRegistration(api)
            assertNull("no custom permission is needed at API $api", plan.permission)
            assertEquals(android.content.Context.RECEIVER_NOT_EXPORTED, plan.flags)
        }
    }
}
