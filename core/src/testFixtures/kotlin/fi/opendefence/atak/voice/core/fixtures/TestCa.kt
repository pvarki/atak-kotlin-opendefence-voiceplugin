// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.fixtures

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date

/**
 * A certificate authority generated in memory for tests: no key or certificate is ever committed. Keys are
 * P-256 and certificates SHA256withECDSA, signed through the JDK's own providers; bcpkix only assembles the
 * certificates. Every type it hands out is a JDK type, so callers need no BouncyCastle on their classpath.
 */
class TestCa private constructor(
    private val keys: KeyPair,
    /** This CA's certificate. */
    val cert: X509Certificate,
    private val parents: List<X509Certificate>,
) {
    /** This CA's certificate, then its issuers up to the root. */
    val chain: List<X509Certificate> get() = listOf(cert) + parents

    /** A CA certificate issued by this one. */
    fun intermediate(
        name: String = "Test Intermediate CA",
        notBefore: Date = hoursFromNow(-1),
        notAfter: Date = hoursFromNow(DAY),
    ): TestCa {
        val pair = newKeyPair()
        return TestCa(pair, issue(name, pair, notBefore, notAfter, Role.CA), chain)
    }

    /**
     * A TLS server identity for [host] (a dNSName SAN, or an iPAddress SAN for an IP literal; serverAuth), with
     * this CA's chain behind its leaf.
     */
    fun server(
        host: String,
        notBefore: Date = hoursFromNow(-1),
        notAfter: Date = hoursFromNow(DAY),
    ): KeyStore.PrivateKeyEntry = leaf(host, notBefore, notAfter, Role.Server(host))

    /** A client identity like the platform's: CN=[cn], clientAuth only, no SAN. */
    fun client(
        cn: String,
        notBefore: Date = hoursFromNow(-1),
        notAfter: Date = hoursFromNow(DAY),
    ): KeyStore.PrivateKeyEntry = leaf(cn, notBefore, notAfter, Role.Client)

    private fun leaf(
        cn: String,
        notBefore: Date,
        notAfter: Date,
        role: Role,
    ): KeyStore.PrivateKeyEntry {
        val pair = newKeyPair()
        val leaf = issue(cn, pair, notBefore, notAfter, role)
        return KeyStore.PrivateKeyEntry(pair.private, (listOf(leaf) + chain).toTypedArray())
    }

    private fun issue(
        cn: String,
        subject: KeyPair,
        notBefore: Date,
        notAfter: Date,
        role: Role,
    ): X509Certificate =
        sign(X500Name("CN=$cn"), subject, X500Name.getInstance(cert.subjectX500Principal.encoded), keys, cert, notBefore, notAfter, role)

    private sealed class Role {
        object CA : Role()

        object Client : Role()

        class Server(
            val host: String,
        ) : Role() {
            fun sanType(): Int = if (':' in host || host.all { it.isDigit() || it == '.' }) GeneralName.iPAddress else GeneralName.dNSName
        }
    }

    companion object {
        private const val DAY = 24
        private val random = SecureRandom()

        /** A self-signed root CA. */
        fun root(
            name: String = "Test Root CA",
            notBefore: Date = hoursFromNow(-1),
            notAfter: Date = hoursFromNow(DAY),
        ): TestCa {
            val pair = newKeyPair()
            val subject = X500Name("CN=$name")
            return TestCa(pair, sign(subject, pair, subject, pair, null, notBefore, notAfter, Role.CA), emptyList())
        }

        /** A date [hours] from now; negative for the past. */
        fun hoursFromNow(hours: Int): Date = Date(System.currentTimeMillis() + hours * 3_600_000L)

        /** A fresh random password, so no test carries a password literal. */
        fun password(): CharArray = CharArray(16) { 'a' + random.nextInt(26) }

        /** A PKCS#12 file holding [keys] and [certificates] under their aliases, protected by [password]. */
        fun pkcs12(
            password: CharArray,
            keys: Map<String, KeyStore.PrivateKeyEntry>,
            certificates: Map<String, X509Certificate> = emptyMap(),
        ): ByteArray {
            val store = KeyStore.getInstance("PKCS12")
            store.load(null, null)
            keys.forEach { (alias, entry) -> store.setEntry(alias, entry, KeyStore.PasswordProtection(password)) }
            certificates.forEach { (alias, cert) -> store.setCertificateEntry(alias, cert) }
            return ByteArrayOutputStream().also { store.store(it, password) }.toByteArray()
        }

        private fun newKeyPair(): KeyPair {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            return generator.generateKeyPair()
        }

        private fun sign(
            subject: X500Name,
            subjectKeys: KeyPair,
            issuer: X500Name,
            issuerKeys: KeyPair,
            issuerCert: X509Certificate?,
            notBefore: Date,
            notAfter: Date,
            role: Role,
        ): X509Certificate {
            val ext = JcaX509ExtensionUtils()
            val builder =
                JcaX509v3CertificateBuilder(issuer, BigInteger(63, random).inc(), notBefore, notAfter, subject, subjectKeys.public)
                    .addExtension(Extension.subjectKeyIdentifier, false, ext.createSubjectKeyIdentifier(subjectKeys.public))
                    .addExtension(
                        Extension.authorityKeyIdentifier,
                        false,
                        if (issuerCert == null) {
                            ext.createAuthorityKeyIdentifier(subjectKeys.public)
                        } else {
                            ext.createAuthorityKeyIdentifier(issuerCert)
                        },
                    )
            when (role) {
                Role.CA -> {
                    builder
                        .addExtension(Extension.basicConstraints, true, BasicConstraints(true))
                        .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
                }

                Role.Client -> {
                    builder
                        .addExtension(Extension.basicConstraints, true, BasicConstraints(false))
                        .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
                        .addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth))
                }

                is Role.Server -> {
                    builder
                        .addExtension(Extension.basicConstraints, true, BasicConstraints(false))
                        .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
                        .addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
                        .addExtension(
                            Extension.subjectAlternativeName,
                            false,
                            GeneralNames(GeneralName(role.sanType(), role.host)),
                        )
                }
            }
            val signer = JcaContentSignerBuilder("SHA256withECDSA").build(issuerKeys.private)
            return JcaX509CertificateConverter().getCertificate(builder.build(signer))
        }
    }
}
