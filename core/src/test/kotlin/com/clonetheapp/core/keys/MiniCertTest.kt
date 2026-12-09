package com.clonetheapp.core.keys

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.interfaces.RSAPublicKey
import java.util.Date

class MiniCertTest {
    @Test
    fun generatesSelfSignedParsableCertificate() {
        val handle = MiniCert.generate()

        val cert = handle.certificate
        cert.verify(cert.publicKey)
        assertEquals("CN=clonetheapp", cert.subjectX500Principal.name)
        assertEquals("SHA256withRSA", cert.sigAlgName)
        val rsa = cert.publicKey as RSAPublicKey
        assertEquals(2048, rsa.modulus.bitLength())
        assertTrue(cert.notBefore < Date())
        assertTrue(cert.notAfter > Date(System.currentTimeMillis() + 20L * 365 * 24 * 60 * 60 * 1000))
        val reparsed = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(cert.encoded))
        assertEquals(cert, reparsed)
        assertNotNull(handle.privateKey)
        assertTrue(handle.keyId.isNotEmpty())
    }
}
