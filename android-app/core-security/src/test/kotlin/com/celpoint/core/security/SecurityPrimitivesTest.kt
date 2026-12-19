package com.celpoint.core.security

import org.bouncycastle.asn1.x509.Extension
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate

class SecurityPrimitivesTest {

    @Test
    fun passwordHasherVerifiesValidAndRejectsInvalid() {
        val hash = PasswordHasher.hash("Celpoint#2026", iterations = 10_000)
        assertTrue(PasswordHasher.verify("Celpoint#2026", hash))
        assertFalse(PasswordHasher.verify("wrong-pass", hash))
        assertFalse(PasswordHasher.verify("Celpoint#2026", "invalid-format"))
    }

    @Test
    fun tokenManagerIssuesVerifiesAndRejectsTamperedOrExpired() {
        var clock = 1_700_000_000L
        val mgr = TokenManager(TokenManager.generateSecretKey(), ttlSeconds = 60L, nowProvider = { clock })

        val token = mgr.issue("admin")
        val claims = mgr.verify(token)
        assertNotNull(claims)
        assertEquals("admin", claims?.sub)

        // Tamper signature
        val tampered = token.dropLast(1) + if (token.last() == 'a') 'b' else 'a'
        assertNull(mgr.verify(tampered))

        // Scoped ticket isolation & epoch revocation
        val fileTicket = mgr.issueScopedTicket(TokenManager.fileScope("docs/a.txt"), ttlSeconds = 30L)
        assertNotNull(mgr.verify(fileTicket, TokenManager.fileScope("docs/a.txt")))
        assertNull(mgr.verify(fileTicket, TokenManager.fileScope("docs/b.txt")))
        assertNull(mgr.verify(fileTicket, TokenManager.SCOPE_ADMIN))

        mgr.revokeAll()
        assertNull(mgr.verify(token))
        assertNull(mgr.verify(fileTicket, TokenManager.fileScope("docs/a.txt")))

        // Expire token
        val freshToken = mgr.issue("admin")
        clock += 61L
        assertNull(mgr.verify(freshToken))
    }

    @Test
    fun localCaGeneratorCreatesValidCaAndServerCertWithSans() {
        val tempDir = Files.createTempDirectory("celpoint-ca-test").toFile()
        try {
            val materials = LocalCaGenerator.generateOrLoadMaterials(
                storageDir = tempDir,
                lanIp = "192.168.1.55",
                hostname = "celpoint.local",
                storePassword = "test-store-password"
            )

            assertTrue(materials.caCertPem.contains("BEGIN CERTIFICATE"))
            assertTrue(materials.caFingerprintSha256.matches(Regex("^([0-9A-F]{2}:){31}[0-9A-F]{2}$")))
            assertTrue(materials.caCertificate.criticalExtensionOIDs.contains(Extension.nameConstraints.id))

            val serverCert = materials.serverKeyStore.getCertificate(materials.serverAlias) as X509Certificate
            serverCert.verify(materials.caCertificate.publicKey)

            // Validate full PKIX chain with NameConstraints enforced
            val certPath = CertificateFactory.getInstance("X.509").generateCertPath(listOf(serverCert))
            val pkix = PKIXParameters(setOf(TrustAnchor(materials.caCertificate, null))).apply {
                isRevocationEnabled = false
            }
            CertPathValidator.getInstance("PKIX").validate(certPath, pkix)

            val sanValues = serverCert.subjectAlternativeNames.map { it[1].toString() }
            assertTrue(sanValues.contains("celpoint.local"))
            assertTrue(sanValues.contains("localhost"))
            assertTrue(sanValues.contains("127.0.0.1"))
            assertTrue(sanValues.contains("192.168.1.55"))

            // Re-loading with same IP keeps same CA certificate
            val reloaded = LocalCaGenerator.generateOrLoadMaterials(
                storageDir = tempDir,
                lanIp = "192.168.1.55",
                hostname = "celpoint.local",
                storePassword = "test-store-password"
            )
            assertEquals(materials.caCertPem, reloaded.caCertPem)
            assertEquals(materials.caCertificate.serialNumber, reloaded.caCertificate.serialNumber)

            // Changing IP re-issues server cert under same CA
            val updatedIp = LocalCaGenerator.generateOrLoadMaterials(
                storageDir = tempDir,
                lanIp = "192.168.1.99",
                hostname = "celpoint.local",
                storePassword = "test-store-password"
            )
            assertEquals(materials.caCertificate.serialNumber, updatedIp.caCertificate.serialNumber)
            val updatedServerCert = updatedIp.serverKeyStore.getCertificate(updatedIp.serverAlias) as X509Certificate
            val updatedSans = updatedServerCert.subjectAlternativeNames.map { it[1].toString() }
            assertTrue(updatedSans.contains("192.168.1.99"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
