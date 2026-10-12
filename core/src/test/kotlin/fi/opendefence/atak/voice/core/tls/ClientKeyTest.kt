// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.core.tls

import fi.opendefence.atak.voice.core.fixtures.TestCa
import fi.opendefence.atak.voice.core.fixtures.TestCa.Companion.hoursFromNow
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ClientKeyTest {
    private val ca = TestCa.root()
    private val password = TestCa.password()

    private fun p12(
        keys: Map<String, KeyStore.PrivateKeyEntry>,
        certificates: Map<String, java.security.cert.X509Certificate> = emptyMap(),
    ) = TestCa.pkcs12(password, keys, certificates)

    private fun KeyStore.PrivateKeyEntry.serial() = (certificate as java.security.cert.X509Certificate).serialNumber

    @Test
    fun `the newest notBefore wins among valid keys`() {
        val old = ca.client("Alpha", notBefore = hoursFromNow(-48))
        val new = ca.client("Alpha", notBefore = hoursFromNow(-2))
        val older = ca.client("Alpha", notBefore = hoursFromNow(-72))
        val picked = ClientKey.select(p12(mapOf("b" to old, "a" to new, "c" to older)), password.copyOf())
        assertEquals(new.serial(), picked.serial())
        assertEquals(new.privateKey.encoded.toList(), picked.privateKey.encoded.toList())
    }

    @Test
    fun `an expired key is skipped even when its notBefore is the latest`() {
        val expired = ca.client("Alpha", notBefore = hoursFromNow(-10), notAfter = hoursFromNow(-1))
        val valid = ca.client("Alpha", notBefore = hoursFromNow(-20))
        val picked = ClientKey.select(p12(mapOf("expired" to expired, "valid" to valid)), password.copyOf())
        assertEquals(valid.serial(), picked.serial())
    }

    @Test
    fun `a key that is not yet valid is skipped`() {
        val future = ca.client("Alpha", notBefore = hoursFromNow(2), notAfter = hoursFromNow(48))
        val valid = ca.client("Alpha", notBefore = hoursFromNow(-20))
        val picked = ClientKey.select(p12(mapOf("future" to future, "valid" to valid)), password.copyOf())
        assertEquals(valid.serial(), picked.serial())
    }

    @Test
    fun `validity is judged at the given time`() {
        val key = ca.client("Alpha", notBefore = hoursFromNow(-1), notAfter = hoursFromNow(1))
        assertFailsWith<GeneralSecurityException> {
            ClientKey.select(p12(mapOf("k" to key)), password.copyOf(), now = hoursFromNow(2))
        }
    }

    @Test
    fun `no valid key throws, and certificate-only entries never count`() {
        val expired = ca.client("Alpha", notBefore = hoursFromNow(-10), notAfter = hoursFromNow(-1))
        val e =
            assertFailsWith<GeneralSecurityException> {
                ClientKey.select(p12(mapOf("expired" to expired), mapOf("ca" to ca.cert)), password.copyOf())
            }
        assertEquals("no client key valid now", e.message)
    }

    @Test
    fun `the p12 bytes and the password are zeroed after loading`() {
        val bytes = p12(mapOf("k" to ca.client("Alpha")))
        val pw = password.copyOf()
        ClientKey.select(bytes, pw)
        assertTrue(bytes.all { it == 0.toByte() }, "p12 bytes left in memory")
        assertTrue(pw.all { it == '\u0000' }, "password left in memory")
    }

    @Test
    fun `they are zeroed when loading fails too`() {
        val bytes = p12(mapOf("k" to ca.client("Alpha")))
        val wrong = TestCa.password()
        assertFailsWith<IOException> { ClientKey.select(bytes, wrong) }
        assertTrue(bytes.all { it == 0.toByte() }, "p12 bytes left in memory")
        assertTrue(wrong.all { it == '\u0000' }, "password left in memory")
    }
}
