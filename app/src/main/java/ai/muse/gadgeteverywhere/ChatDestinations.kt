package ai.muse.gadgeteverywhere

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Where chat and calls go: the main chat, or a side chat Muse registered on this device.
 * Stored in [AppSettings] as `chat_destinations` (a list of name/session_id) and
 * `chat_destination_current` (a session_id; absent or empty means the main chat).
 */
object ChatDestinations {
    data class Destination(val name: String, val sessionId: String)

    private const val LIST = "chat_destinations"
    private const val CURRENT = "chat_destination_current"

    fun list(context: Context): List<Destination> {
        val array = AppSettings.read(context).optJSONArray(LIST) ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            .map { Destination(it.optString("name"), it.optString("session_id")) }
            .filter { it.name.isNotEmpty() && it.sessionId.isNotEmpty() }
    }

    /** The current destination's session id, or null for the main chat. A stale id (removed) also means main. */
    fun currentId(context: Context): String? {
        val id = AppSettings.read(context).optString(CURRENT).ifEmpty { null } ?: return null
        return id.takeIf { wanted -> list(context).any { it.sessionId == wanted } }
    }

    fun current(context: Context): Destination? = currentId(context)?.let { id -> list(context).firstOrNull { it.sessionId == id } }

    /** Register or rename a destination. Returns the list and current, as [described]. */
    fun add(context: Context, name: String, sessionId: String): JSONObject {
        val cleanName = name.trim(); val cleanId = sessionId.trim()
        require(cleanName.length in 1..64) { "name must be 1..64 characters" }
        require(cleanId.length in 1..128) { "session_id must be 1..128 characters" }
        val settings = AppSettings.read(context)
        val kept = list(context).filter { it.sessionId != cleanId } + Destination(cleanName, cleanId)
        settings.put(LIST, JSONArray(kept.map { JSONObject().put("name", it.name).put("session_id", it.sessionId) }))
        AppSettings.write(context, settings)
        return described(context)
    }

    /** Choose where chat and calls go; null or empty is the main chat. A side chat must be registered first. */
    fun select(context: Context, sessionId: String?): JSONObject {
        val cleanId = sessionId?.trim().orEmpty()
        require(cleanId.length <= 128) { "session_id must be 1..128 characters" }
        require(cleanId.isEmpty() || list(context).any { it.sessionId == cleanId }) { "unknown chat destination; add it first" }
        val settings = AppSettings.read(context)
        if (cleanId.isEmpty()) settings.remove(CURRENT) else settings.put(CURRENT, cleanId)
        AppSettings.write(context, settings)
        return described(context)
    }

    fun remove(context: Context, sessionId: String): JSONObject {
        val settings = AppSettings.read(context)
        val kept = list(context).filter { it.sessionId != sessionId }
        settings.put(LIST, JSONArray(kept.map { JSONObject().put("name", it.name).put("session_id", it.sessionId) }))
        if (settings.optString(CURRENT) == sessionId) settings.remove(CURRENT)
        AppSettings.write(context, settings)
        return described(context)
    }

    /** What Muse is told: every destination and which one is current (null for the main chat). */
    fun described(context: Context): JSONObject = JSONObject()
        .put("destinations", JSONArray(list(context).map { JSONObject().put("name", it.name).put("session_id", it.sessionId) }))
        .put("current", currentId(context) ?: JSONObject.NULL)
}
