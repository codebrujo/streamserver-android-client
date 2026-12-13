package info.ogarkov.streamclient

import android.content.Context
import org.json.JSONObject
import java.io.File

/** How far a file was played. [done]: watched / listened to the end (more than 95%). */
data class Watched(val pos: Double, val dur: Double, val at: Long, val done: Boolean) {
    val percent: Int
        get() = when {
            done -> 100
            dur > 0 -> ((pos / dur) * 100).toInt().coerceIn(0, 99)
            else -> 0
        }
}

/**
 * Every video / track that was opened, with its position: the library tree colours them and shows the
 * percentage, so it's easy to see which episode comes next. Unlike "Recently played" (last 5) it keeps
 * everything, until it is cleared in Settings. Stored in filesDir/history.json.
 */
object History {
    private lateinit var file: File
    private val map = HashMap<String, Watched>()

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "history.json")
        try {
            val o = JSONObject(file.readText())
            for (k in o.keys()) {
                val x = o.getJSONObject(k)
                map[k] = Watched(x.optDouble("p", 0.0), x.optDouble("d", 0.0), x.optLong("t"), x.optBoolean("x"))
            }
        } catch (e: Exception) { }
    }

    fun get(id: String): Watched? = synchronized(map) { map[id] }

    fun isEmpty() = synchronized(map) { map.isEmpty() }

    /**
     * Playback of a file starts at [startPos]: it is no longer "played", and the share played
     * counts from there (0% when it starts from the beginning, e.g. a finished file started again).
     */
    fun opened(id: String, dur: Double, startPos: Double) {
        synchronized(map) {
            val old = map[id]
            map[id] = Watched(startPos, if (dur > 0) dur else old?.dur ?: 0.0, System.currentTimeMillis(), false)
        }
        save()
        Library.bump()
    }

    /** position while playing; "played" once past 95% (until the file is started again) */
    fun position(id: String, pos: Double, dur: Double) {
        synchronized(map) {
            val old = map[id]
            val d = if (dur > 0) dur else old?.dur ?: 0.0
            val done = (old?.done ?: false) || (d > 0 && pos / d > 0.95)
            map[id] = Watched(pos, d, System.currentTimeMillis(), done)
        }
        save()
        Library.bump()
    }

    fun clear() {
        synchronized(map) { map.clear() }
        save()
        Library.bump()
    }

    private fun save() {
        val o = JSONObject()
        synchronized(map) {
            for ((k, w) in map) o.put(k, JSONObject().put("p", w.pos).put("d", w.dur).put("t", w.at).put("x", w.done))
        }
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(file)
        } catch (e: Exception) { }
    }
}
