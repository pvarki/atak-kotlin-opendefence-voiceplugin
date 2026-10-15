// SPDX-License-Identifier: Apache-2.0
package android.util

/**
 * A JVM stand-in for logcat. AGP's unit-test android.jar throws from every method, and the tests never set
 * unitTests.isReturnDefaultValues, which would make every Android call silently return zero. Test classes come
 * first on the unit-test classpath, so production code that logs runs unchanged and its lines land in [lines].
 * The unit tests of :audio and :app share this one copy.
 */
object Log {
    val lines: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** Called with each line once it is in [lines], on the thread that logs it: a test's way in between two steps. */
    @Volatile var onLine: (String) -> Unit = {}

    private fun add(
        level: String,
        tag: String?,
        msg: String?,
    ): Int {
        val line = "$level/$tag: $msg"
        lines += line
        onLine(line)
        return 0
    }

    /** What [isLoggable] answers for every tag and level: true, as with `log.tag.ODVoice` set to DEBUG. */
    @Volatile var loggable = true

    @JvmStatic fun isLoggable(
        tag: String?,
        level: Int,
    ): Boolean = loggable

    @JvmStatic fun d(
        tag: String?,
        msg: String,
    ): Int = add("D", tag, msg)

    @JvmStatic fun i(
        tag: String?,
        msg: String,
    ): Int = add("I", tag, msg)

    @JvmStatic fun w(
        tag: String?,
        msg: String,
    ): Int = add("W", tag, msg)

    @JvmStatic fun w(
        tag: String?,
        msg: String?,
        tr: Throwable?,
    ): Int = add("W", tag, "$msg: $tr")

    @JvmStatic fun e(
        tag: String?,
        msg: String,
    ): Int = add("E", tag, msg)

    @JvmStatic fun e(
        tag: String?,
        msg: String?,
        tr: Throwable?,
    ): Int = add("E", tag, "$msg: $tr")
}
