package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONObject

/**
 * Short text Muse keeps on the standby screen, e.g. its next scheduled tasks, one per line.
 * Set with `standby.info.set`; empty text clears it. Unlike the latest card it is persisted,
 * so it survives restarts, but like the card it is hidden on a locked device, and it can be
 * removed in Settings.
 */
object StandbyInfo {
    const val MAX_CHARS = 500

    // The same preferences as the standby status, not AppSettings: the settings form rewrites
    // that JSON and would drop this.
    private fun prefs(context: Context) = context.getSharedPreferences("standby", Context.MODE_PRIVATE)

    fun text(context: Context): String = prefs(context).getString("info_text", "") ?: ""

    /** Keeps [raw] as the standby info; blank text clears it. Returns what is now kept. */
    fun set(context: Context, raw: String): JSONObject {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        require(text.length <= MAX_CHARS) { "standby info text is at most $MAX_CHARS characters" }
        prefs(context).edit().apply {
            if (text.isEmpty()) remove("info_text") else putString("info_text", text)
        }.apply()
        return described(context)
    }

    fun described(context: Context): JSONObject =
        text(context).let { JSONObject().put("info", it.isNotEmpty()).put("text", it) }
}
