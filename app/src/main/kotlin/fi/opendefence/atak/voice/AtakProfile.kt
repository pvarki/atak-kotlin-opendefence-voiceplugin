package fi.opendefence.atak.voice

import android.content.SharedPreferences

/**
 * The user's team colour and role as ATAK reports them in its own position reports (plan §5.4), the inputs of
 * `desiredListens`. Read from ATAK's default preferences on start and on every change of [TEAM] or [ROLE].
 *
 * N17: the SDK's docs/preferences.txt names the team key, `locationTeam` ("My Team"), but for the role only
 * `atakRoleTypeAction` ("My Role"), the preference screen's entry. The role is read from `atakRoleType`, the name
 * the SDK's helloworld sample reads a marker's role from. The keys are confirmed on a device: ATAK 5.8's My Team and
 * My Role write `locationTeam` and `atakRoleType`, and the `Teams/` and `Roles/` nets follow at once. Still open:
 * the defaults, [DEFAULT_TEAM] and [DEFAULT_ROLE], are names from the voice server's lists (PV
 * `mumble/src/mumblermapi/channels.py` at 841f2da); that ATAK uses them for a user who never set a team or role is
 * not confirmed, so a fresh install following `Teams/Cyan` and `Roles/Team Member` is provisional. An absent value
 * means the provisional default; a blank or non-text value means none.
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
