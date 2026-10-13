// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.ipc

import android.content.Intent
import fi.opendefence.atak.voice.audio.service.PermissionRequestActivity
import fi.opendefence.atak.voice.audio.service.VoiceService

/**
 * The voice service's class, for the plugin's explicit bind. :app names the service only through this and
 * [PLANT_ACTION], so it holds no string of :audio's package for the single-audio-owner fence to match.
 */
val PLANT_SERVICE: String = VoiceService::class.java.name

/** The action of the plugin's bind intent. */
const val PLANT_ACTION = "fi.opendefence.atak.voice.audio.PLANT"

/**
 * The one intent the plugin binds the service in [pkg] with, exactly this: the service hands out its binder, and
 * ends the attach on an unbind, only for an intent filter-equal to it. The platform keeps one bind record, and calls
 * onBind and onUnbind once, per filter-equal intent, so another intent would get a record, and an unbind, of its own.
 */
fun plantIntent(pkg: String): Intent = Intent(PLANT_ACTION).setClassName(pkg, PLANT_SERVICE)

/**
 * The intent the plugin starts the permission activity in [pkg] with, for its "Allow microphone" (plan §11.6). It
 * names the class here for the same reason as [PLANT_SERVICE]. The activity reads nothing from it.
 */
fun permissionIntent(pkg: String): Intent = Intent().setClassName(pkg, PermissionRequestActivity::class.java.name)
