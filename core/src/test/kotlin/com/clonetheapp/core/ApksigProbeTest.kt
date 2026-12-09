package com.clonetheapp.core

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

class ApksigProbeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun signingPreservesOffsetsMethodsOrderAndBytesWithAndWithoutV1() {
        val input = File(temp.root, "unsigned.apk")
        fixture(input)
        val keystore = File(temp.root, "probe.p12")
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").path,
            "-genkeypair", "-alias", "probe", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=Offline probe", "-validity", "3650", "-storetype", "PKCS12",
            "-keystore", keystore.path, "-storepass", "probe-password", "-keypass", "probe-password", "-noprompt"
        ).redirectErrorStream(true).start()
        val keytoolOutput = process.inputStream.bufferedReader().readText()
        assertEquals(keytoolOutput, 0, process.waitFor())
        val store = KeyStore.getInstance("PKCS12").apply {
            keystore.inputStream().use { load(it, "probe-password".toCharArray()) }
        }
        val signer = ApkSigner.SignerConfig.Builder(
            "PROBE", store.getKey("probe", "probe-password".toCharArray()) as PrivateKey,
            listOf(store.getCertificate("probe") as X509Certificate)
        ).build()
        val before = records(input)
        for (v1 in listOf(false, true)) {
            val output = File(temp.root, "signed-v1-$v1.apk")
            ApkSigner.Builder(listOf(signer))
                .setInputApk(input).setOutputApk(output).setMinSdkVersion(26)
                .setV1SigningEnabled(v1).setV2SigningEnabled(true)
                .setV3SigningEnabled(false).setV4SigningEnabled(false)
                .setAlignmentPreserved(true).setLibraryPageAlignmentBytes(16384)
                .build().sign()
            val after = records(output)
            val originals = after.filter { a -> before.any { it.name == a.name } }
            assertEquals("v1=$v1: original entry offsets, order, compression and bytes", before, originals)
            if (v1) {
                assertTrue(after.any { it.name.startsWith("META-INF/") && it.name.endsWith(".SF") })
                java.util.jar.JarFile(output, true).use { jar ->
                    for (entry in before) {
                        val signedEntry = jar.getJarEntry(entry.name)
                        jar.getInputStream(signedEntry).use { it.readBytes() }
                        assertNotNull("v1 certificate: ${entry.name}", signedEntry.certificates)
                    }
                }
            }
            // Synthetic manifest is intentionally not binary AXML: avoid manifest inference.
            val verified = ApkVerifier.Builder(output).setMinCheckedPlatformVersion(26)
                .setMaxCheckedPlatformVersion(26).build().verify()
            assertTrue(verified.errors.toString(), verified.isVerified)
            assertTrue(verified.isVerifiedUsingV2Scheme)
            println("APKSIG v1=$v1 preserved: " + originals.map { "${it.name}:${it.method}@${it.offset}" })
        }
    }
}
