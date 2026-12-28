package info.ogarkov.streamclient

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume

/**
 * Video thumbnails from the server (GET /api/thumb/:id, JPEG 320 px; 404 = no frame, or an older server).
 * Kept in memory and in cacheDir/thumbs for a week. The server cuts a frame on the first request, one at a
 * time, so requests are few at once and dropped when their row scrolls away.
 */
object Thumbs {
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val PARALLEL = 2

    private lateinit var dir: File
    private val mem = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val missing = HashSet<String>() // no frame for these ids (until the app restarts)
    private val slots = Semaphore(PARALLEL)

    fun init(ctx: Context) {
        dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
    }

    fun cached(id: String): Bitmap? = mem.get(id)

    fun isMissing(id: String) = synchronized(missing) { id in missing }

    private fun fileOf(id: String): File {
        val hex = MessageDigest.getInstance("SHA-1").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hex.jpg")
    }

    /** The thumbnail of a server video, or null when there is none. Cancelling the caller cancels the request. */
    suspend fun get(id: String): Bitmap? {
        mem.get(id)?.let { return it }
        if (isMissing(id)) return null
        val f = fileOf(id)
        withContext(Dispatchers.IO) {
            if (f.exists() && System.currentTimeMillis() - f.lastModified() < MAX_AGE_MS) BitmapFactory.decodeFile(f.path) else null
        }?.let {
            mem.put(id, it)
            return it
        }
        if (Conn.base == null) return null
        val bytes = slots.withPermit { fetch(Api.url("/api/thumb/$id")) }
        if (bytes == null) {
            synchronized(missing) { missing += id }
            return null
        }
        val bmp = withContext(Dispatchers.IO) {
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (b != null) {
                // atomic: a half-written file is never read
                val tmp = File(f.path + ".tmp")
                try {
                    tmp.writeBytes(bytes)
                    tmp.renameTo(f)
                } catch (e: IOException) {
                    tmp.delete()
                }
            }
            b
        } ?: return null
        mem.put(id, bmp)
        return bmp
    }

    /** null on 404 or failure; a dropped row cancels the HTTP call (the server then stops cutting the frame) */
    private suspend fun fetch(url: String): ByteArray? = suspendCancellableCoroutine { cont ->
        val call = Api.http.newCall(Request.Builder().url(url).build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.use { if (it.isSuccessful) it.body?.bytes() else null }
                if (cont.isActive) cont.resume(body)
            }
        })
    }

    /** after a library rescan: ask the server again for videos that had no frame */
    fun forgetMissing() = synchronized(missing) { missing.clear() }
}
