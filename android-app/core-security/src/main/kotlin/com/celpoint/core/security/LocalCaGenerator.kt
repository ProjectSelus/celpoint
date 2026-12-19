package com.celpoint.core.security

import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.GeneralSubtree
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.NameConstraints
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.X509Certificate
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.Date

data class TlsMaterials(
    val caCertPem: String,
    val caFingerprintSha256: String,
    val caCertificate: X509Certificate,
    val serverKeyStore: KeyStore,
    val serverAlias: String,
    val storePassword: String
)

object LocalCaGenerator {
    private const val CA_ALIAS = "celpoint-ca"
    const val SERVER_ALIAS = "celpoint-server"
    private val ipv4Regex = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    init {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    fun generateOrLoadMaterials(
        storageDir: File,
        lanIp: String,
        hostname: String = "celpoint.local",
        storePassword: String
    ): TlsMaterials {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }

        val caKeyStoreFile = File(storageDir, "ca.p12")
        val caCertFile = File(storageDir, "ca.crt")
        val serverKeyStoreFile = File(storageDir, "server.p12")
        val serverMetaFile = File(storageDir, "server-san.txt")
        val passChars = storePassword.toCharArray()

        val (caPrivateKey, caCert) = if (caKeyStoreFile.exists() && caCertFile.exists()) {
            val ks = KeyStore.getInstance("PKCS12").apply {
                caKeyStoreFile.inputStream().use { load(it, passChars) }
            }
            val key = ks.getKey(CA_ALIAS, passChars) as PrivateKey
            val cert = ks.getCertificate(CA_ALIAS) as X509Certificate
            key to cert
        } else {
            val caPair = generateRsaKeyPair()
            val generatedCaCert = buildCaCertificate(caPair)
            val caStore = KeyStore.getInstance("PKCS12").apply {
                load(null, passChars)
                setKeyEntry(CA_ALIAS, caPair.private, passChars, arrayOf(generatedCaCert))
            }
            writeKeyStoreAtomically(caKeyStoreFile, caStore, passChars)
            writeTextAtomically(caCertFile, toPem(generatedCaCert))
            caPair.private to generatedCaCert
        }

        val desiredMeta = "$lanIp|$hostname"
        val existingMeta = if (serverMetaFile.exists()) serverMetaFile.readText().trim() else ""
        val serverStore = if (serverKeyStoreFile.exists() && existingMeta == desiredMeta) {
            KeyStore.getInstance("PKCS12").apply {
                serverKeyStoreFile.inputStream().use { load(it, passChars) }
            }
        } else {
            val serverPair = generateRsaKeyPair()
            val serverCert = buildServerCertificate(
                serverKeyPair = serverPair,
                caPrivateKey = caPrivateKey,
                caCert = caCert,
                lanIp = lanIp,
                hostname = hostname
            )
            KeyStore.getInstance("PKCS12").apply {
                load(null, passChars)
                setKeyEntry(SERVER_ALIAS, serverPair.private, passChars, arrayOf(serverCert, caCert))
            }.also { ks ->
                writeKeyStoreAtomically(serverKeyStoreFile, ks, passChars)
                writeTextAtomically(serverMetaFile, desiredMeta)
            }
        }

        return TlsMaterials(
            caCertPem = caCertFile.readText(),
            caFingerprintSha256 = sha256Fingerprint(caCert),
            caCertificate = caCert,
            serverKeyStore = serverStore,
            serverAlias = SERVER_ALIAS,
            storePassword = storePassword
        )
    }

    fun sha256Fingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString(":") { "%02X".format(it) }
    }

    private fun generateRsaKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048, SecureRandom())
        return gen.generateKeyPair()
    }

    private fun buildCaCertificate(caKeyPair: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + 10L * 365L * 86_400_000L)
        val subject = X500Name("CN=Celpoint Local CA, O=Celpoint, C=BR")
        val serial = BigInteger(128, SecureRandom())

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            caKeyPair.public
        )
        val extUtils = JcaX509ExtensionUtils()
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign)
        )
        builder.addExtension(
            Extension.subjectKeyIdentifier,
            false,
            extUtils.createSubjectKeyIdentifier(caKeyPair.public)
        )
        // Restrict this Local CA exclusively to local hostnames and private/loopback IPv4 ranges
        val permittedSubtrees = arrayOf(
            GeneralSubtree(GeneralName(GeneralName.dNSName, "celpoint.local")),
            GeneralSubtree(GeneralName(GeneralName.dNSName, "localhost")),
            ipv4CidrSubtree(127, 0, 0, 0, 255, 0, 0, 0),      // 127.0.0.0/8
            ipv4CidrSubtree(10, 0, 0, 0, 255, 0, 0, 0),       // 10.0.0.0/8
            ipv4CidrSubtree(172, 16, 0, 0, 255, 240, 0, 0),   // 172.16.0.0/12
            ipv4CidrSubtree(192, 168, 0, 0, 255, 255, 0, 0)   // 192.168.0.0/16
        )
        builder.addExtension(
            Extension.nameConstraints,
            true,
            NameConstraints(permittedSubtrees, null)
        )

        val signer = JcaContentSignerBuilder("SHA256withRSA").build(caKeyPair.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }

    private fun ipv4CidrSubtree(
        i0: Int, i1: Int, i2: Int, i3: Int,
        m0: Int, m1: Int, m2: Int, m3: Int
    ): GeneralSubtree {
        val bytes = byteArrayOf(
            i0.toByte(), i1.toByte(), i2.toByte(), i3.toByte(),
            m0.toByte(), m1.toByte(), m2.toByte(), m3.toByte()
        )
        return GeneralSubtree(GeneralName(GeneralName.iPAddress, DEROctetString(bytes)))
    }

    private fun writeKeyStoreAtomically(target: File, store: KeyStore, passChars: CharArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.outputStream().use { store.store(it, passChars) }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun writeTextAtomically(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content)
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun buildServerCertificate(
        serverKeyPair: KeyPair,
        caPrivateKey: PrivateKey,
        caCert: X509Certificate,
        lanIp: String,
        hostname: String
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + 2L * 365L * 86_400_000L)
        val issuer = X500Name.getInstance(caCert.subjectX500Principal.encoded)
        val subject = X500Name("CN=$hostname, O=Celpoint, C=BR")
        val serial = BigInteger(128, SecureRandom())

        val builder = JcaX509v3CertificateBuilder(
            issuer,
            serial,
            notBefore,
            notAfter,
            subject,
            serverKeyPair.public
        )
        val extUtils = JcaX509ExtensionUtils()
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment)
        )
        builder.addExtension(
            Extension.extendedKeyUsage,
            false,
            ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth)
        )
        builder.addExtension(
            Extension.authorityKeyIdentifier,
            false,
            extUtils.createAuthorityKeyIdentifier(caCert.publicKey)
        )
        builder.addExtension(
            Extension.subjectKeyIdentifier,
            false,
            extUtils.createSubjectKeyIdentifier(serverKeyPair.public)
        )

        val sanList = mutableListOf(
            GeneralName(GeneralName.dNSName, hostname),
            GeneralName(GeneralName.dNSName, "localhost"),
            GeneralName(GeneralName.iPAddress, "127.0.0.1")
        )
        if (isValidIpv4(lanIp) && lanIp != "127.0.0.1") {
            sanList.add(GeneralName(GeneralName.iPAddress, lanIp))
        }
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            GeneralNames(sanList.toTypedArray())
        )

        val signer = JcaContentSignerBuilder("SHA256withRSA").build(caPrivateKey)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }

    private fun isValidIpv4(ip: String): Boolean {
        val match = ipv4Regex.matchEntire(ip) ?: return false
        return match.groupValues.drop(1).all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }
    }

    private fun toPem(cert: X509Certificate): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }
}
