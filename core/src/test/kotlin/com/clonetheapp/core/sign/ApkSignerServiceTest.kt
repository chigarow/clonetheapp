package com.clonetheapp.core.sign

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INVALID_APK
import com.clonetheapp.core.error.ErrorCode.SIGNATURE_VERIFICATION_FAILED
import com.clonetheapp.core.keys.CloneKeyHandle
import com.clonetheapp.core.keys.MiniCert
import com.clonetheapp.core.records
import com.clonetheapp.core.zip.ApkRebuilder
import com.clonetheapp.core.zip.buildApk
import com.clonetheapp.core.zip.deflated
import com.clonetheapp.core.zip.noisy
import com.clonetheapp.core.zip.stored
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ApkSignerServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private val service = ApkSignerService()

    /** T5 fixture: rebuilt archive with resources.arsc forced stored and .so 16k aligned. */
    private fun rebuiltFixture(name: String): File {
        val unsigned = File(temp.root, "$name-unsigned.apk")
        buildApk(
            unsigned, listOf(
                deflated("AndroidManifest.xml", "synthetic manifest bytes".toByteArray()),
                deflated("classes.dex", noisy(2048)),
                stored("resources.arsc", noisy(300)),
                stored("lib/arm64-v8a/libnative.so", noisy(4096)),
            )
        )
        val rebuilt = File(temp.root, "$name-rebuilt.apk")
        ApkRebuilder().rebuild(unsigned, rebuilt)
        return rebuilt
    }

    @Test
    fun signV2V3VerifiesWithMatchingSigner() {
        val key = MiniCert.generate()
        val signed = File(temp.root, "signed-v23.apk")
        service.sign(rebuiltFixture("v23"), signed, key, includeV1 = false)
        val verified = service.verify(signed)
        assertEquals(setOf(2, 3), verified.schemes)
        assertEquals(CloneKeyHandle.keyId(key.certificate), verified.signerCertSha256)
    }

    @Test
    fun includeV1SignsAllThreeSchemes() {
        val key = MiniCert.generate()
        val signed = File(temp.root, "signed-v123.apk")
        service.sign(rebuiltFixture("v123"), signed, key, includeV1 = true)
        assertEquals(setOf(1, 2, 3), service.verify(signed).schemes)
    }

    @Test
    fun flippedSignedByteFailsVerification() {
        val key = MiniCert.generate()
        val signed = File(temp.root, "signed-tampered.apk")
        service.sign(rebuiltFixture("tamper"), signed, key, includeV1 = false)
        val bytes = signed.readBytes()
        val dataOffset = records(signed).first { it.name == "lib/arm64-v8a/libnative.so" }.offset
        bytes[dataOffset.toInt() + 8] = (bytes[dataOffset.toInt() + 8].toInt() xor 0x01).toByte()
        signed.writeBytes(bytes)
        try {
            service.verify(signed, "base.apk")
            fail("expected SIGNATURE_VERIFICATION_FAILED")
        } catch (e: CloneException) {
            assertEquals(SIGNATURE_VERIFICATION_FAILED, e.code)
            assertEquals("failure must name the source member", "base.apk", e.member)
        }
    }

    @Test
    fun signFailureNamesTheGivenMember() {
        val key = MiniCert.generate()
        val missing = File(temp.root, "rebuilt-0.apk")
        try {
            service.sign(missing, File(temp.root, "signed-0.apk"), key, includeV1 = false, member = "base.apk")
            fail("expected INVALID_APK for a missing input")
        } catch (e: CloneException) {
            assertEquals(INVALID_APK, e.code)
            assertEquals("failure must name the source member", "base.apk", e.member)
        }
    }

    @Test
    fun signerMatchesComparesCertificates() {
        val a = MiniCert.generate()
        val b = MiniCert.generate()
        assertTrue(service.signerMatches(a, a))
        assertFalse(service.signerMatches(a, b))
    }

    @Test
    fun v1PolicyTreatsUnknownMinSdkAsV1Required() {
        assertTrue(service.requiresV1(null))
        assertTrue(service.requiresV1(21))
        assertFalse(service.requiresV1(24))
        assertFalse(service.requiresV1(30))
    }

    @Test
    fun membersWithoutUsesSdkAllSignedV1WithAlignmentPreserved() {
        val key = MiniCert.generate()
        // Two-member set, neither manifest declares uses-sdk (minSdk unknown): policy
        // applies v1 to ALL members; verification records the scheme set per member.
        val signed = listOf("base", "split").mapIndexed { index, name ->
            val out = File(temp.root, "member$index-signed.apk")
            service.sign(rebuiltFixture(name), out, key, includeV1 = service.requiresV1(minSdk = null))
            out
        }
        for (member in signed) {
            assertEquals(setOf(1, 2, 3), service.verify(member).schemes)
            val entries = records(member)
            assertEquals(0, entries.first { it.name == "resources.arsc" }.offset % 4)
            assertEquals(0, entries.first { it.name == "lib/arm64-v8a/libnative.so" }.offset % 16384)
        }
    }
}
