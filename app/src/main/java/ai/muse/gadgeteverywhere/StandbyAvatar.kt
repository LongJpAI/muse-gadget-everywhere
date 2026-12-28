package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Muse's picture on the standby screen, kept apart from the latest card so a notification card's picture
 * does not replace it. One picture per status (`idle`, `working`, ...): each is registered once with
 * `standby.avatar.set`, then `standby.status.set` switches between them on the device, with no download.
 * The bytes live in app-private storage, so they survive restarts and the source URL expiring.
 * A status with no picture falls back to `idle`. Cleared by Muse (`standby.avatar.clear`) or in Settings.
 */
object StandbyAvatar {
    private const val MAX_BYTES = 4 * 1024 * 1024
    const val IDLE = "idle"
    private val STATUS = Regex("[a-z0-9_-]{1,32}")

    /** Changes whenever a stored picture or the current status does, so a showing standby screen reloads. */
    @Volatile var version = 0L
        private set

    fun validStatus(status: String): String =
        status.trim().also { require(STATUS.matches(it)) { "status must match [a-z0-9_-]{1,32}" } }

    /**
     * The stored picture for [status] itself; the standby screen decodes animations straight from it
     * (see Images.decodeFile). `idle` keeps the original file name, so an avatar stored before
     * statuses existed is the idle one.
     */
    fun file(context: Context, status: String = IDLE): File =
        File(context.filesDir, if (status == IDLE) "standby-avatar" else "standby-avatar-$status")

    fun present(context: Context, status: String = IDLE): Boolean =
        file(context, status).let { it.isFile && it.length() > 0 }

    /** Statuses with a stored picture, idle first. */
    fun registered(context: Context): List<String> {
        val prefix = "standby-avatar-"
        val others = context.filesDir.listFiles().orEmpty()
            .map { it.name }
            .filter { it.startsWith(prefix) && STATUS.matches(it.removePrefix(prefix)) }
            .map { it.removePrefix(prefix) }
            .filter { present(context, it) }
            .sorted()
        return (if (present(context)) listOf(IDLE) else emptyList()) + others
    }

    // Its own preferences, not AppSettings: the settings form rewrites that JSON and would drop this.
    private fun prefs(context: Context) = context.getSharedPreferences("standby", Context.MODE_PRIVATE)

    /** The status Muse last asked for, whether or not a picture is registered for it. */
    fun currentStatus(context: Context): String =
        prefs(context).getString("status", IDLE)?.takeIf { STATUS.matches(it) } ?: IDLE

    /** The status whose picture actually shows: the current one, else idle, else none. */
    fun showingStatus(context: Context): String? = when {
        present(context, currentStatus(context)) -> currentStatus(context)
        present(context) -> IDLE
        else -> null
    }

    /** Switches the standby picture to [status]'s, falling back to idle when none is registered. */
    fun setStatus(context: Context, status: String): JSONObject {
        val wanted = validStatus(status)
        prefs(context).edit().putString("status", wanted).apply()
        version++
        val showing = showingStatus(context)
        return JSONObject().put("status", wanted)
            .put("showing", showing ?: JSONObject.NULL)
            .put("fallback", showing != wanted)
            .put("registered", JSONArray(registered(context)))
    }

    /** Downloads [source] (HTTPS only), checks it is a picture, and keeps it for [status]. Worker thread: network I/O. */
    fun set(context: Context, source: String, status: String = IDLE): JSONObject {
        val forStatus = validStatus(status)
        require(source.startsWith("https://")) { "avatar image must be an HTTPS URL" }
        val data = Images.fetch(context, source, MAX_BYTES)
        require(data.isNotEmpty()) { "avatar image is empty" }
        val (width, height) = Images.bounds(data)
        Images.decodeStill(context, data, 512)   // proves the first frame decodes, without animating it here
        val animated = Images.animated(data)   // header only; animates only if the user enabled it (see Images.decodeFile)
        val target = file(context, forStatus)
        val staging = File(context.filesDir, "standby-avatar-$forStatus.new")
        staging.writeBytes(data)
        Images.stopFile(target)   // a showing animation is reading the old file; stop it before replacing it
        check(staging.renameTo(target) || run { target.delete(); staging.renameTo(target) }) { "could not save avatar" }
        version++
        return JSONObject().put("avatar", true).put("status", forStatus).put("bytes", data.size)
            .put("width", width).put("height", height).put("animated", animated)
            .put("registered", JSONArray(registered(context)))
    }

    /**
     * Removes one status's picture: [status] omitted means `idle` (as before statuses existed),
     * `"*"` removes every status. The current status itself is kept, so it falls back to idle.
     */
    fun clear(context: Context, status: String? = null): JSONObject {
        val targets = if (status == "*") registered(context) else listOf(validStatus(status ?: IDLE))
        val cleared = targets.filter { present(context, it) }
        for (target in targets) {
            Images.stopFile(file(context, target))   // a showing animation is reading the file; stop it first
            file(context, target).delete()
        }
        version++
        return JSONObject().put("avatar", registered(context).isNotEmpty())
            .put("cleared", cleared.isNotEmpty())   // a boolean, as before statuses existed
            .put("cleared_statuses", JSONArray(cleared))
            .put("registered", JSONArray(registered(context)))
    }

    fun described(context: Context): JSONObject =
        JSONObject().put("avatar", showingStatus(context) != null)
            .put("status", currentStatus(context))
            .put("showing", showingStatus(context) ?: JSONObject.NULL)
            .put("registered", JSONArray(registered(context)))
}
