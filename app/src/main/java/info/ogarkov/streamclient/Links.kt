package info.ogarkov.streamclient

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import android.widget.Toast
import org.json.JSONObject

/**
 * Links to a server file at a time: strclient://<id>:<seconds>, e.g. strclient://bW92aWVzL2EubWt2:754.
 * <id> is the server's file id (videos and music tracks); the time may also be written h:mm:ss.
 * Opening such a link starts the app, shows the file in the tree and plays it from that time.
 */
object Links {
    const val SCHEME = "strclient"

    data class Target(val id: String, val sec: Double)

    fun make(id: String, sec: Double) = "$SCHEME://$id:${sec.toLong().coerceAtLeast(0)}"

    /** Accepts strclient://id:time, strclient:id:time and strclient//id:time. */
    fun parse(s: String?): Target? {
        val raw = s?.trim() ?: return null
        if (!raw.startsWith(SCHEME, ignoreCase = true)) return null
        val rest = raw.substring(SCHEME.length).trimStart(':', '/')
        val i = rest.indexOf(':')
        val id = (if (i < 0) rest else rest.substring(0, i)).trim('/')
        if (id.isEmpty()) return null
        return Target(id, if (i < 0) 0.0 else parseTime(rest.substring(i + 1).trim('/')))
    }

    /** "754", "12:34" or "1:02:34" → seconds */
    private fun parseTime(t: String): Double =
        try {
            t.split(':').fold(0.0) { acc, p -> acc * 60 + p.trim().toDouble() }.coerceAtLeast(0.0)
        } catch (e: Exception) {
            0.0
        }

    /** Folder of a music track: track ids are base64url JSON {f: "folder/file.flac", ...}. Null for other ids. */
    fun trackFolder(id: String): String? = try {
        val json = String(Base64.decode(id, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8)
        val f = JSONObject(json).optString("f")
        if (f.isEmpty()) null else f.substringBeforeLast('/', "")
    } catch (e: Exception) {
        null
    }

    /** name of the file a link points at: a video's file name, or the file of a music track */
    fun label(id: String): String? {
        Library.video(id)?.let { return it.file }
        return try {
            val json = String(Base64.decode(id, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8)
            JSONObject(json).optString("f").substringAfterLast('/').ifEmpty { null }
        } catch (e: Exception) {
            null
        }
    }

    /** where a file is now: the current position while it plays, else where it stopped */
    fun timeOf(id: String): Double {
        val p = Engine.player
        if (p.currentMediaItem?.mediaId == id && Engine.audioMode) return p.currentPosition / 1000.0
        return History.get(id)?.takeIf { !it.done }?.pos ?: 0.0
    }

    fun copy(ctx: Context, id: String) = copyAt(ctx, id, timeOf(id))

    /** copy the link with a given time (the video player knows its position itself) */
    fun copyAt(ctx: Context, id: String, sec: Double) {
        val link = make(id, sec)
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Streamclient link", link))
        Toast.makeText(ctx, "Link copied: $link", Toast.LENGTH_SHORT).show()
    }
}
