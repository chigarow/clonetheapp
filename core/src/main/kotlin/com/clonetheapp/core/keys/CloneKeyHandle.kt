package com.clonetheapp.core.keys

import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate

/** One cloned app's signing identity: private key, certificate, stable id. */
data class CloneKeyHandle(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val keyId: String,
) {
    companion object {
        /** SHA-256 fingerprint of the certificate's DER encoding. */
        fun keyId(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
