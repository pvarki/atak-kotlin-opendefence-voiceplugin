// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.service

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import fi.opendefence.atak.voice.audio.TAG

/** Bytes of a SHA-256 certificate digest. */
internal const val PIN_BYTES = 32

private const val NO_UID = -1

/**
 * Who may drive the voice binder (crown jewel J2, plan §4.2): the caller of `attach` must be signed with one of
 * [pins], the SHA-256 digests of the ATAK signing certificates for this build type, and its UID must hold one of
 * [packages], the ATAK package names for this build type; every later call must come from the UID that attached.
 * The package check matters because TAK.gov's Third-Party Pipeline is believed to sign partners' plugins with
 * ATAK's key: the signer alone would admit any TPP-signed app with its own process. [signedBy] answers whether a
 * UID's package is signed with a certificate of that digest, and [packagesOf] lists the UID's packages, null when
 * they cannot be read (production: [create]). An empty [pins] or [packages], or an unreadable package list, refuses
 * the caller: the gate fails closed.
 *
 * Runs on binder threads; [check], [mayAttach] and [isCurrent] are lock-free, the rest is synchronized and never
 * waits on other work. Each successful attach starts a new [generation], so a death or unbind that belongs to an
 * older attach detaches nothing (plan §11.3).
 *
 * AUDIT lines (plan §11.6): `caller_attached uid=<n>` for every attach, and `caller_rejected uid=<n>` through
 * [rejections], which every gate of the process shares, so that a recreated service does not start it afresh.
 */
internal class CallerGate(
    private val signedBy: (uid: Int, sha256: ByteArray) -> Boolean,
    private val packagesOf: (uid: Int) -> Array<String>?,
    pins: List<ByteArray>,
    packages: Collection<String>,
    private val rejections: RejectionLog,
) {
    private val pins = pins.map { it.copyOf() }
    private val packages = packages.toSet()

    @Volatile private var attachedUid = NO_UID

    /** The attach that the current UID came from; 0 before the first. */
    @Volatile var generation = 0
        private set

    /**
     * Whether [uid] may attach, changing nothing: it holds an allowed package, its signer is pinned and no other UID
     * is attached. GatedStub asks this before the call's arguments are read; only [attach], after a successful read,
     * commits.
     */
    fun mayAttach(uid: Int): Boolean {
        val current = attachedUid
        if (current != NO_UID && current != uid) return false
        // Package manager calls: never under the lock.
        if (packagesOf(uid)?.any { it in packages } != true) return false
        return pins.any { signedBy(uid, it) }
    }

    /**
     * An `attach` from [uid]: its new generation when [mayAttach] holds, otherwise null. A re-attach is allowed from
     * the attached UID only, and checks the package and the signer again.
     */
    fun attach(uid: Int): Int? {
        if (!mayAttach(uid)) return null
        val started =
            synchronized(this) {
                if (attachedUid != NO_UID && attachedUid != uid) return null // another UID won meanwhile
                attachedUid = uid
                ++generation
            }
        Log.e(TAG, "AUDIT caller_attached uid=$uid")
        return started
    }

    /** Any call but `attach`: only the attached UID passes, and nobody before an attach. */
    fun check(uid: Int): Boolean {
        val current = attachedUid
        return current != NO_UID && current == uid
    }

    /** True while [generation] is the attach in force: the latest, and not detached. */
    fun isCurrent(generation: Int): Boolean = generation == this.generation && attachedUid != NO_UID

    /** Unbind or the attached caller's death: clears the UID if [generation] is still the current attach. */
    @Synchronized
    fun detach(generation: Int): Boolean {
        if (generation != this.generation || attachedUid == NO_UID) return false
        attachedUid = NO_UID
        return true
    }

    /** A call from [uid] was refused: AUDIT, rate-limited by [rejections]. */
    fun rejected(uid: Int) = rejections.rejected(uid)

    companion object {
        /**
         * The gate on the platform's package manager: a UID passes when it holds one of [packages] (getPackagesForUid,
         * null for an unknown UID) and a package of it is signed with a pinned certificate (current signer or one in
         * its rotation history), checked by digest with no reflection. A package signed by several certificates never
         * passes: SigningDetails.hasSha256Certificate answers only for a single signer.
         */
        fun create(
            context: Context,
            pins: List<ByteArray>,
            packages: Array<String>,
            rejections: RejectionLog,
        ): CallerGate {
            val pm = context.packageManager
            return CallerGate(
                signedBy = { uid, sha256 -> pm.hasSigningCertificate(uid, sha256, PackageManager.CERT_INPUT_SHA256) },
                packagesOf = pm::getPackagesForUid,
                pins = pins,
                packages = packages.toList(),
                rejections = rejections,
            )
        }

        /** Parses the build's pins: each is 64 lowercase hex digits, the form apksigner prints. */
        fun pins(hex: Array<String>): List<ByteArray> =
            hex.map { pin ->
                require(pin.length == PIN_BYTES * 2 && pin.all { it in '0'..'9' || it in 'a'..'f' }) { "a malformed signer pin" }
                ByteArray(PIN_BYTES) { pin.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }
    }
}
