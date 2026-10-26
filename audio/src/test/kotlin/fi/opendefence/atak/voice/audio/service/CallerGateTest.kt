// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.util.Log
import fi.opendefence.atak.voice.audio.BuildConfig
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Developer ATAK's signer, the SDK's public development key: the debug build's only pin. */
private const val SDK_ATAK = "ccb0994def1e512877a02bf84ef1099ebae3d156dd78e638b77f5c31c9ac7234" // pragma: allowlist secret

/** Play Store ATAK-CIV's signer: the release build's only pin. */
private const val PLAY_ATAK = "94cf4bac08acfd8a90ddfce88f5772215ae0639833d5dd8bfe3fd6819c8961da" // pragma: allowlist secret

private const val OTHER = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff" // pragma: allowlist secret

private const val ATAK_UID = 10_123
private const val SQUATTER_UID = 10_456

/** ATAK-CIV's package: the release build's only allowed package. */
private const val ATAK_PACKAGE = "com.atakmap.app.civ"

/** The instrumented test APK's package, which the debug build allows as well. */
private const val TEST_PACKAGE = "fi.opendefence.atak.voice.audio.test"

/** The CallerGate table of plan §7 S8 and §11.8, on a fake package manager and a manual clock. */
class CallerGateTest {
    private var now = 0L
    private val rejections = RejectionLog { now }

    /** Which digests each UID's package is signed with. */
    private val signers = mutableMapOf(ATAK_UID to setOf(SDK_ATAK), SQUATTER_UID to setOf(OTHER))

    /** Which packages each UID holds, as getPackagesForUid answers: null for a UID it does not know. */
    private val packagesByUid = mutableMapOf(ATAK_UID to arrayOf(ATAK_PACKAGE), SQUATTER_UID to arrayOf(TEST_PACKAGE))

    /**
     * hasSigningCertificate's answer for a digest, as SigningDetails.hasSha256Certificate gives it: true only when the
     * package has exactly one signer and it is that one (rotation history is not modelled here). Both packages are
     * allowed unless [packages] says otherwise, as in debug.
     */
    private fun gate(
        vararg pins: String,
        packages: List<String> = listOf(ATAK_PACKAGE, TEST_PACKAGE),
    ) = CallerGate(
        signedBy = { uid, sha256 -> signers[uid].orEmpty().singleOrNull() == hex(sha256) },
        packagesOf = { uid -> packagesByUid[uid]?.copyOf() },
        pins = CallerGate.pins(arrayOf(*pins)),
        packages = packages,
        rejections = rejections,
    )

    private fun audits() = Log.lines.filter { "AUDIT" in it }

    @BeforeTest
    fun clearLog() = Log.lines.clear()

    @Test
    fun `a pinned signer attaches, then only its UID passes`() {
        val gate = gate(SDK_ATAK)
        assertNotNull(gate.attach(ATAK_UID))
        assertTrue(gate.check(ATAK_UID))
        assertFalse(gate.check(SQUATTER_UID))
        assertEquals(listOf("E/ODVoice: AUDIT caller_attached uid=$ATAK_UID"), audits())
    }

    @Test
    fun `an unknown signer cannot attach, and nothing passes after it tried`() {
        val gate = gate(SDK_ATAK)
        assertNull(gate.attach(SQUATTER_UID))
        assertFalse(gate.check(SQUATTER_UID))
        assertFalse(gate.check(ATAK_UID))
        assertEquals(emptyList(), audits()) // the stub logs the refusal through rejected()
    }

    @Test
    fun `a package with several signers is refused, even when one of them is pinned`() {
        signers[ATAK_UID] = setOf(OTHER, SDK_ATAK)
        assertNull(gate(SDK_ATAK, OTHER).attach(ATAK_UID))
    }

    @Test
    fun `the release pins refuse developer ATAK, and no pins at all refuse everyone`() {
        assertNull(gate(PLAY_ATAK).attach(ATAK_UID), "the release pin, Play ATAK's signer")
        val none = gate()
        assertNull(none.attach(ATAK_UID))
        assertFalse(none.check(ATAK_UID))
        assertEquals(0, none.generation)
    }

    @Test
    fun `this build type pins developer ATAK in debug and Play ATAK in release`() {
        val expected =
            when (BuildConfig.BUILD_TYPE) {
                "debug" -> listOf(SDK_ATAK) to listOf(ATAK_PACKAGE, TEST_PACKAGE)
                "release" -> listOf(PLAY_ATAK) to listOf(ATAK_PACKAGE)
                else -> error("unknown build type ${BuildConfig.BUILD_TYPE}")
            }
        assertEquals(expected, BuildConfig.ATAK_SIGNERS.toList() to BuildConfig.ATAK_PACKAGES.toList())
        CallerGate.pins(BuildConfig.ATAK_SIGNERS) // every pin parses
    }

    @Test
    fun `a pinned signer attaches only from an allowed package`() {
        assertNotNull(gate(SDK_ATAK, packages = listOf(ATAK_PACKAGE)).attach(ATAK_UID), "the right pair")
        packagesByUid[ATAK_UID] = arrayOf("org.example.tpp.plugin") // another app TPP signed with ATAK's key
        assertNull(gate(SDK_ATAK, packages = listOf(ATAK_PACKAGE)).attach(ATAK_UID))
    }

    @Test
    fun `an allowed package with another signer is refused`() {
        signers[ATAK_UID] = setOf(OTHER)
        assertNull(gate(SDK_ATAK, packages = listOf(ATAK_PACKAGE)).attach(ATAK_UID))
    }

    @Test
    fun `a UID that holds an allowed package among others attaches`() {
        packagesByUid[ATAK_UID] = arrayOf("org.example.shared", ATAK_PACKAGE) // a shared UID
        assertNotNull(gate(SDK_ATAK, packages = listOf(ATAK_PACKAGE)).attach(ATAK_UID))
    }

    @Test
    fun `an unreadable package list or no allowed packages refuse the caller`() {
        assertNull(gate(SDK_ATAK, packages = emptyList()).attach(ATAK_UID), "no allowed packages")
        packagesByUid.remove(ATAK_UID) // getPackagesForUid answers null
        val gate = gate(SDK_ATAK)
        assertFalse(gate.mayAttach(ATAK_UID))
        assertNull(gate.attach(ATAK_UID))
        packagesByUid[ATAK_UID] = emptyArray()
        assertNull(gate.attach(ATAK_UID))
        assertEquals(0, gate.generation)
    }

    @Test
    fun `a re-attach checks the package again`() {
        val gate = gate(SDK_ATAK)
        assertNotNull(gate.attach(ATAK_UID))
        packagesByUid[ATAK_UID] = arrayOf("org.example.tpp.plugin") // the UID now holds another package
        assertNull(gate.attach(ATAK_UID))
    }

    @Test
    fun `every call before attach is refused`() {
        val gate = gate(SDK_ATAK)
        assertFalse(gate.check(ATAK_UID))
        assertFalse(gate.detach(gate.generation))
    }

    @Test
    fun `a second UID cannot attach over the first, even with a pinned signer`() {
        signers[SQUATTER_UID] = setOf(SDK_ATAK)
        val gate = gate(SDK_ATAK)
        assertNotNull(gate.attach(ATAK_UID))
        assertNull(gate.attach(SQUATTER_UID))
        assertTrue(gate.check(ATAK_UID))
        assertFalse(gate.check(SQUATTER_UID))
    }

    @Test
    fun `a re-attach from the same UID is allowed and starts a new generation`() {
        val gate = gate(SDK_ATAK)
        assertNotNull(gate.attach(ATAK_UID))
        val first = gate.generation
        assertNotNull(gate.attach(ATAK_UID))
        assertEquals(first + 1, gate.generation)
        assertFalse(gate.detach(first), "a death from the first attach detached the second")
        assertTrue(gate.check(ATAK_UID))
        assertEquals(2, audits().count { "caller_attached" in it })
    }

    @Test
    fun `a re-attach checks the signer again`() {
        val gate = gate(SDK_ATAK)
        assertNotNull(gate.attach(ATAK_UID))
        signers[ATAK_UID] = setOf(OTHER) // reinstalled under another key with the same UID
        assertNull(gate.attach(ATAK_UID))
    }

    @Test
    fun `detach of the current attach lets a pinned caller attach again`() {
        signers[SQUATTER_UID] = setOf(SDK_ATAK)
        val gate = gate(SDK_ATAK)
        assertNotNull(gate.attach(ATAK_UID))
        assertTrue(gate.detach(gate.generation))
        assertFalse(gate.check(ATAK_UID))
        assertNotNull(gate.attach(SQUATTER_UID))
    }

    @Test
    fun `refusals go through the process's shared log, so a new gate does not log a known UID again`() {
        gate(SDK_ATAK).rejected(SQUATTER_UID)
        val recreated = gate(SDK_ATAK) // the service, recreated by another bind
        repeat(3) { recreated.rejected(SQUATTER_UID) }
        assertEquals(listOf("E/ODVoice: AUDIT caller_rejected uid=$SQUATTER_UID"), audits())
        now = REJECT_LOG_EVERY_MS
        recreated.rejected(SQUATTER_UID)
        assertEquals("E/ODVoice: AUDIT caller_rejected uid=$SQUATTER_UID count=4", audits().last())
    }

    @Test
    fun `mayAttach answers as attach would and changes nothing`() {
        signers[SQUATTER_UID] = setOf(SDK_ATAK)
        val gate = gate(SDK_ATAK)
        assertTrue(gate.mayAttach(ATAK_UID))
        assertFalse(gate.check(ATAK_UID))
        assertEquals(0, gate.generation)
        assertEquals(emptyList(), audits())
        assertNotNull(gate.attach(ATAK_UID))
        assertFalse(gate.mayAttach(SQUATTER_UID), "another UID is attached")
        signers[ATAK_UID] = setOf(OTHER)
        assertFalse(gate.mayAttach(ATAK_UID), "the signer is checked again")
    }

    @Test
    fun `attach returns its generation, current until detached or superseded`() {
        val gate = gate(SDK_ATAK)
        val first = assertNotNull(gate.attach(ATAK_UID))
        assertEquals(gate.generation, first)
        assertTrue(gate.isCurrent(first))
        val second = assertNotNull(gate.attach(ATAK_UID))
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
        assertTrue(gate.detach(second))
        assertFalse(gate.isCurrent(second), "detached")
    }

    @Test
    fun `pins parse from apksigner's form and refuse anything else`() {
        assertContentEquals(ByteArray(PIN_BYTES) { 0xcc.toByte() }, CallerGate.pins(arrayOf("cc".repeat(PIN_BYTES))).single())
        listOf("", "cc".repeat(PIN_BYTES - 1), "CC".repeat(PIN_BYTES), "zz".repeat(PIN_BYTES), "cc".repeat(PIN_BYTES) + "0").forEach {
            assertFailsWith<IllegalArgumentException>(it) { CallerGate.pins(arrayOf(it)) }
        }
    }

    @Test
    fun `the gate keeps its own copy of the pins`() {
        val pins = CallerGate.pins(arrayOf(SDK_ATAK))
        val gate =
            CallerGate(
                signedBy = { uid, sha256 -> uid == ATAK_UID && hex(sha256) == SDK_ATAK },
                packagesOf = { arrayOf(ATAK_PACKAGE) },
                pins = pins,
                packages = listOf(ATAK_PACKAGE),
                rejections = rejections,
            )
        pins[0].fill(0)
        assertNotNull(gate.attach(ATAK_UID))
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
