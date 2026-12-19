package fi.opendefence.atak.voice

import android.content.SharedPreferences

/**
 * The user's team colour and role as ATAK reports them in its own position reports, the inputs of
 * `desiredListens`. Read from ATAK's default preferences on start and on every change of [TEAM] or [ROLE].
 *
 * The team key is `locationTeam` ("My Team"). The role key is `atakRoleType`, which ATAK 5.8's My Role writes; the
 * SDK's docs/preferences.txt names only `atakRoleTypeAction`, the preference screen's entry, which is not read. An
 * absent value reads as the default, [DEFAULT_TEAM] or [DEFAULT_ROLE], names from the voice server's lists (the
 * OpenDefence platform's `mumble/src/mumblermapi/channels.py` on `feat/voice-murmur`), so a fresh install follows
 * `Teams/Cyan` and `Roles/Team Member`.
 * A blank or non-text value means none.
 */
internal data class AtakProfile(
    val team: String?,
    val role: String?,
) {
    companion object {
        const val TEAM = "locationTeam"
        const val ROLE = "atakRoleType"
        const val DEFAULT_TEAM = "Cyan"
        const val DEFAULT_ROLE = "Team Member"

        fun read(sp: SharedPreferences): AtakProfile = AtakProfile(read(sp, TEAM, DEFAULT_TEAM), read(sp, ROLE, DEFAULT_ROLE))

        /** True if a change of [key] may change the profile; null is Android's "everything was cleared". */
        fun concerns(key: String?): Boolean = key == null || key == TEAM || key == ROLE

        private fun read(
            sp: SharedPreferences,
            key: String,
            default: String,
        ): String? =
            try {
                sp.getString(key, default)?.takeIf { it.isNotBlank() }
            } catch (_: ClassCastException) {
                null // another type under the key: no net rather than a guess
            }
    }
}
