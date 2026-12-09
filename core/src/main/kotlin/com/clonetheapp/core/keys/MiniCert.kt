package com.clonetheapp.core.keys

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Minimal self-signed X.509v3 certificate encoder (no BouncyCastle): RSA 2048,
 * SHA256withRSA, CN=clonetheapp, validity one hour in the past through 25 years.
 * Spec §5 stop gate: if this owned encoder fails a host or Android provider gate,
 * the implementation path halts and the dependency question returns to council.
 */
object MiniCert {
    private const val CN = "clonetheapp"
    private const val VALIDITY_YEARS = 25L
    private val UTC_FORMAT = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'")
    private val GENERALIZED_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'")

    fun generate(): CloneKeyHandle {
        val pair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048, SecureRandom())
        }.generateKeyPair()
        val now = System.currentTimeMillis()
        val notBefore = now - 3_600_000L
        val notAfter = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneOffset.UTC)
            .plusYears(VALIDITY_YEARS).toInstant().toEpochMilli()
        val algorithm = sequence(oid("1.2.840.113549.1.1.11") + nullParams())
        val tbs = tbsCertificate(pair, algorithm, notBefore, notAfter)
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(pair.private)
            update(tbs)
        }.sign()
        val certificate = sequence(tbs + algorithm + bitString(signature))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certificate)) as X509Certificate
        return CloneKeyHandle(pair.private, cert, CloneKeyHandle.keyId(cert))
    }

    private fun tbsCertificate(pair: KeyPair, algorithm: ByteArray, notBefore: Long, notAfter: Long): ByteArray {
        val name = distinguishedName()
        return sequence(
            explicit(integer(BigInteger.TWO)) +                        // v3
                integer(BigInteger(63, SecureRandom())) +              // serial
                algorithm + name + sequence(utcTime(notBefore) + utcTime(notAfter)) +
                name + subjectPublicKeyInfo(pair.public as RSAPublicKey)
        )
    }

    private fun subjectPublicKeyInfo(key: RSAPublicKey): ByteArray {
        val rsaAlgorithm = sequence(oid("1.2.840.113549.1.1.1") + nullParams())
        val rsaKey = sequence(integer(key.modulus) + integer(key.publicExponent))
        return sequence(rsaAlgorithm + bitString(rsaKey))
    }

    private fun distinguishedName(): ByteArray {
        val attribute = sequence(oid("2.5.4.3") + tlv(0x0C, CN.toByteArray(Charsets.UTF_8)))
        return sequence(set(attribute))
    }

    private fun utcTime(millis: Long): ByteArray {
        val time = ZonedDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC)
        // UTCTime only spans 1950-2049; later dates must use GeneralizedTime.
        val format = if (time.year >= 2050) GENERALIZED_FORMAT else UTC_FORMAT
        val tag = if (time.year >= 2050) 0x18 else 0x17
        return tlv(tag, time.format(format).toByteArray(Charsets.US_ASCII))
    }

    private fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map(String::toInt)
        val body = ByteArrayOutputStream()
        body.write(parts[0] * 40 + parts[1])
        for (part in parts.drop(2)) {
            var value = part
            var encoded = 0
            do {
                encoded++
                value = value ushr 7
            } while (value > 0)
            for (shift in (encoded - 1) * 7 downTo 0 step 7) {
                val byte = (part ushr shift) and 0x7F
                body.write(if (shift == 0) byte else byte or 0x80)
            }
        }
        return tlv(0x06, body.toByteArray())
    }

    private fun integer(value: BigInteger): ByteArray = tlv(0x02, value.toByteArray())

    private fun bitString(content: ByteArray): ByteArray = tlv(0x03, byteArrayOf(0) + content)

    private fun sequence(content: ByteArray): ByteArray = tlv(0x30, content)

    private fun set(content: ByteArray): ByteArray = tlv(0x31, content)

    private fun explicit(content: ByteArray): ByteArray = tlv(0xA0, content)

    private fun nullParams(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val length = content.size
        if (length < 0x80) {
            out.write(length)
        } else {
            var bytes = 0
            var value = length
            while (value > 0) {
                bytes++
                value = value ushr 8
            }
            out.write(0x80 or bytes)
            for (shift in (bytes - 1) * 8 downTo 0 step 8) out.write((length ushr shift) and 0xFF)
        }
        out.write(content)
        return out.toByteArray()
    }
}
