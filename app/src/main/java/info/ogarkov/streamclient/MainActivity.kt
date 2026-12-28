package info.ogarkov.streamclient

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch

/** targetSdk 35 draws edge-to-edge: keep content out from under the system bars and the keyboard. */
fun applySystemBarPadding(root: View) {
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
        v.setPadding(b.left, b.top, b.right, b.bottom)
        insets
    }
}

sealed class Row {
    data class Header(val text: String, val clear: Boolean) : Row()
    data class Folder(val node: Node, val depth: Int, val open: Boolean) : Row()
    data class VideoFile(val video: Video, val depth: Int, val showPath: Boolean) : Row()
    data class TrackFile(val track: Track, val depth: Int) : Row()
    data class MusicFile(val folder: String, val file: String) : Row()
    data class RecentEntry(val item: RecentItem, val depth: Int = 2) : Row()
    data class RecentGroup(val video: Boolean, val open: Boolean, val count: Int) : Row()
    data class Info(val text: String, val depth: Int, val retryFolder: String?) : Row()
    data class LinkRow(val target: Links.Target, val label: String) : Row()
    data class LocalFile(val item: LocalItem, val depth: Int, val showPath: Boolean) : Row()
    data class PlaylistsRoot(val open: Boolean) : Row()
    data class RecentRoot(val open: Boolean, val count: Int) : Row()
    data class NewPlaylist(val depth: Int) : Row()
    data class PlaylistEntry(val info: PlaylistInfo, val depth: Int, val open: Boolean) : Row()
    data class PlaylistTrack(val playlistId: String, val track: Track, val index: Int, val depth: Int) : Row()
}

private const val PLAYLISTS_KEY = "p:"
private const val RECENT_CLOSED_KEY = "recent-closed"
private fun recentGroupKey(video: Boolean) = if (video) "recent-closed-video" else "recent-closed-audio"
private const val LOCAL_SCAN = "local-scan"
private fun playlistKey(id: String) = "pl:$id"

class MainActivity : AppCompatActivity() {
    private lateinit var list: RecyclerView
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var spinner: ProgressBar
    private lateinit var mini: View
    private lateinit var miniCover: ImageView
    private lateinit var miniTitle: TextView
    private lateinit var miniSub: TextView
    private lateinit var miniPlay: ImageButton
    private val adapter = Adapter()

    private val expanded = HashSet<String>()
    private val loadingFolders = HashSet<String>()
    private val folderErrors = HashMap<String, String>()
    private var libraryLoading = false
    private var libraryError: String? = null
    private var miniFolder: String? = null

    private val settings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // back from Settings: always return to the library and reconnect with the new values
        Conn.recheck()
    }
    private val editor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { render() }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLink(intent)
    }

    // ---------- strclient:// links ----------

    private var linkTarget: String? = null
    private val rowBackground by lazy {
        android.util.TypedValue().also { theme.resolveAttribute(androidx.appcompat.R.attr.selectableItemBackground, it, true) }.resourceId
    }

    /** id of the server file a row shows, for links */
    private fun rowId(r: Row): String? = when (r) {
        is Row.VideoFile -> r.video.id
        is Row.TrackFile -> r.track.id
        else -> null
    }

    /** Open a strclient://<id>:<time> link: show the file in the tree and play it from that time. */
    private fun handleLink(intent: Intent?) {
        val target = Links.parse(intent?.dataString) ?: return
        intent?.data = null // not again after a rotation
        openLink(target)
    }

    /** a strclient:// link pasted into the search field */
    private fun searchLink(): Links.Target? = Links.parse(search.text.toString())?.takeIf { it.id.length >= 8 }

    private fun openSearchLink(): Boolean {
        val target = searchLink() ?: return false
        // close the keyboard, the tree comes back (reveal clears the search field)
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
        openLink(target)
        return true
    }

    private fun openLink(target: Links.Target) {
        lifecycleScope.launch {
            try {
                Library.loadCache()
                if (!Library.loaded) {
                    if (Conn.base == null) Conn.select()
                    Library.load(false)
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Can't open the link: ${e.message ?: e}", Toast.LENGTH_LONG).show()
                return@launch
            }
            val video = Library.video(target.id)
            if (video != null) {
                reveal("v:", video.folder, video.id)
                startActivity(Intent(this@MainActivity, VideoActivity::class.java).putExtra("id", video.id).putExtra("start", target.sec))
                return@launch
            }
            val folder = Links.trackFolder(target.id)
            val tracks = try { folder?.let { Library.tracks(it) } } catch (e: Exception) { null }
            val i = tracks?.indexOfFirst { it.id == target.id } ?: -1
            if (folder == null || tracks == null || i < 0) {
                Toast.makeText(this@MainActivity, "The file of this link is not in the library (rescan it?)", Toast.LENGTH_LONG).show()
                return@launch
            }
            reveal("m:", folder, target.id)
            Engine.playMusic(folder, tracks, i, target.sec)
        }
    }

    /** Open the folders down to [folder], scroll to the file and mark it for a few seconds. */
    private fun reveal(prefix: String, folder: String, id: String) {
        expanded += prefix
        var path = ""
        if (folder.isNotEmpty()) for (part in folder.split('/')) {
            path = if (path.isEmpty()) part else "$path/$part"
            expanded += prefix + path
        }
        Prefs.expanded = expanded.toSet()
        if (search.text.isNotEmpty()) search.setText("")
        linkTarget = id
        render()
        val pos = adapter.indexOf(id)
        if (pos >= 0) (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(pos, list.height / 3)
        list.postDelayed({
            if (linkTarget == id) {
                linkTarget = null
                render()
            }
        }, 5000)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBarPadding(findViewById(R.id.root))
        Engine.connectService(this)

        list = findViewById(R.id.list)
        status = findViewById(R.id.status)
        search = findViewById(R.id.search)
        spinner = findViewById(R.id.spinner)
        mini = findViewById(R.id.mini)
        miniCover = findViewById(R.id.miniCover)
        miniTitle = findViewById(R.id.miniTitle)
        miniSub = findViewById(R.id.miniSub)
        miniPlay = findViewById(R.id.miniPlay)

        expanded += Prefs.expanded
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        findViewById<ImageButton>(R.id.refresh).setOnClickListener {
            if (LocalMedia.configured()) scanLocal()
            if (Conn.base != null || !LocalMedia.configured()) loadLibrary(true)
        }
        findViewById<ImageButton>(R.id.settings).setOnClickListener { openSettings() }
        status.isSelected = true // a marquee only runs while the view is selected
        status.setOnClickListener { if (Conn.base == null || libraryError != null) openSettings() }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = render()
        })
        search.setOnEditorActionListener { _, _, _ -> openSearchLink() }
        mini.setOnClickListener { startActivity(Intent(this, NowPlayingActivity::class.java)) }
        miniPlay.setOnClickListener { val p = Engine.control; if (p.playWhenReady) p.pause() else p.play() }
        findViewById<ImageButton>(R.id.miniNext).setOnClickListener { Engine.player.seekToNextMediaItem() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (search.text.isNotEmpty()) search.setText("")
                else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)

        if (Prefs.password.isEmpty()) openSettings()

        // the library as it was last read: shown at once, without waiting for the server
        if (!Library.cacheChecked) spinner.visibility = View.VISIBLE
        lifecycleScope.launch {
            Library.loadCache()
            if (!libraryLoading) spinner.visibility = View.GONE
            showStatus()
            connected()
        }

        // started by a strclient:// link
        handleLink(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    Conn.state.collect {
                        showStatus()
                        connected()
                    }
                }
                launch { Library.version.collect { render() } }
                launch {
                    Engine.changes.collect {
                        updateMini()
                        adapter.notifyDataSetChanged() // highlight of the playing item
                    }
                }
            }
        }
    }

    private var playlistsChecked = false

    /**
     * Server reachable: read the library only when there is no cached one (first start);
     * otherwise just refresh the small playlist list in the background (they may be edited on the web).
     * The full library is read again only with the rescan button.
     */
    private fun connected() {
        if (Conn.base == null || !Library.cacheChecked || libraryLoading) return
        if (!Library.loaded) {
            loadLibrary(false)
        } else if (!playlistsChecked && Library.musicEnabled) {
            playlistsChecked = true
            lifecycleScope.launch {
                try { Library.loadPlaylistList() } catch (e: Exception) { }
            }
        }
    }

    private fun openSettings() = settings.launch(Intent(this, SettingsActivity::class.java))

    private fun showStatus() {
        val s = Conn.state.value
        val host = s.base?.substringAfter("://") ?: ""
        val (text, color) = when (s.mode) {
            Conn.Mode.CHECKING -> "Connecting…" to R.color.muted
            Conn.Mode.LOCAL -> "● Local connection · $host" to R.color.local
            Conn.Mode.GLOBAL -> "● Global connection · $host" to R.color.global
            Conn.Mode.OFFLINE -> (if (Prefs.password.isEmpty()) "● No connection: set the password in Settings" else "● No connection · tap for Settings") to R.color.offline
        }
        val extra = when {
            libraryLoading -> " · loading library…"
            libraryError != null -> " · $libraryError"
            Library.loaded -> " · ${Library.videos.size} videos" + (if (Library.musicEnabled) ", ${Library.musicFolders.size} albums" else "") +
                (if (Library.loadedAt > 0) " · updated " + fmtDate(Library.loadedAt) else "")
            else -> ""
        }
        val full = text + extra
        if (status.text.toString() != full) status.text = full // re-setting the same text would restart the scroll
        status.isSelected = true
        status.setTextColor(ContextCompat.getColor(this, color))
    }

    private fun scanLocal() {
        if (LocalMedia.scanning) return
        render()
        lifecycleScope.launch {
            val n = try { LocalMedia.scan() } catch (e: Exception) { -1 }
            Toast.makeText(this@MainActivity, if (n >= 0) "Local media: $n files" else "Local folders could not be scanned", Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun loadLibrary(refresh: Boolean) {
        if (libraryLoading) return
        if (Conn.base == null) {
            Toast.makeText(this, "No connection to the server", Toast.LENGTH_SHORT).show()
            return
        }
        libraryLoading = true
        libraryError = null
        spinner.visibility = if (Library.loaded) View.GONE else View.VISIBLE
        showStatus()
        lifecycleScope.launch {
            try {
                Library.load(refresh)
                if (refresh) {
                    folderErrors.clear()
                    Toast.makeText(this@MainActivity, "Library rescanned", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                libraryError = e.message ?: e.toString()
            } finally {
                libraryLoading = false
                spinner.visibility = View.GONE
                showStatus()
                render()
            }
        }
    }

    // ---------- list content ----------

    private fun render() {
        val rows = ArrayList<Row>()
        val q = search.text.toString().trim().lowercase()
        val link = searchLink()
        if (link != null) {
            // a pasted link: one row to go to the file and its time (the IME search key does the same)
            rows += Row.LinkRow(link, Links.label(link.id) ?: link.id)
        } else if (q.isNotEmpty()) {
            searchRows(q, rows)
        } else {
            val recent = Recent.all()
            if (recent.isNotEmpty()) {
                // a small tree like the library folders: Recently played / Video, Audio;
                // open by default, each fold is remembered
                val open = RECENT_CLOSED_KEY !in expanded
                rows += Row.RecentRoot(open, recent.size)
                if (open) {
                    for (video in listOf(true, false)) {
                        val items = recent.filter { (it.kind == "video") == video }
                        if (items.isEmpty()) continue
                        val groupOpen = recentGroupKey(video) !in expanded
                        rows += Row.RecentGroup(video, groupOpen, items.size)
                        if (groupOpen) items.forEach { rows += Row.RecentEntry(it) }
                    }
                }
            }
            val phonePlaylists = LocalPlaylists.infos().isNotEmpty()
            if (Library.loaded || LocalMedia.configured() || phonePlaylists) rows += Row.Header("Library", false)
            if (Library.loaded) {
                addNode(Library.videoRoot, 0, rows)
                if (Library.musicEnabled) addNode(Library.musicRoot, 0, rows)
            }
            // server playlists need the server; playlists on the phone work without it
            if (Library.playlistsEnabled || LocalMedia.configured() || phonePlaylists) addPlaylists(rows)
            // files on the phone: available without the server
            if (LocalMedia.configured()) {
                addNode(LocalMedia.root, 0, rows)
                if (LocalMedia.root.key in expanded && LocalMedia.items.isEmpty()) {
                    rows += Row.Info(if (LocalMedia.scanning) "Scanning…" else "Nothing found yet — tap to scan the local folders", 1, LOCAL_SCAN)
                }
            }
        }
        adapter.submit(rows)
    }

    private fun searchRows(q: String, rows: MutableList<Row>) {
        val limit = 300
        val videos = Library.videos.filter { it.file.lowercase().contains(q) }
        val music = ArrayList<Row.MusicFile>()
        for (f in Library.musicFolders) {
            for (file in f.files) if (file.lowercase().contains(q)) music += Row.MusicFile(f.path, file)
            if (music.size >= limit) break
        }
        val local = LocalMedia.items.filter { it.name.lowercase().contains(q) }
        if (videos.isEmpty() && music.isEmpty() && local.isEmpty()) {
            rows += Row.Info(if (Library.loaded || LocalMedia.items.isNotEmpty()) "Nothing found" else "The library is not loaded yet", 0, null)
            return
        }
        if (local.isNotEmpty()) {
            rows += Row.Header("Local media · ${local.size}", false)
            local.take(limit).forEach { rows += Row.LocalFile(it, 0, true) }
        }
        if (videos.isNotEmpty()) {
            rows += Row.Header("Video · ${videos.size}", false)
            videos.take(limit).forEach { rows += Row.VideoFile(it, 0, true) }
        }
        if (music.isNotEmpty()) {
            rows += Row.Header("Music · ${music.size}", false)
            rows += music
        }
    }

    private fun addNode(n: Node, depth: Int, rows: MutableList<Row>) {
        val open = n.key in expanded
        rows += Row.Folder(n, depth, open)
        if (!open) return
        n.folders.forEach { addNode(it, depth + 1, rows) }
        if (n.key.startsWith("l:")) {
            n.localFiles.forEach { rows += Row.LocalFile(it, depth + 1, false) }
        } else if (!n.music) {
            n.videos.forEach { rows += Row.VideoFile(it, depth + 1, false) }
        } else if (n.hasTracks) {
            val tracks = Library.cachedTracks(n.path)
            when {
                tracks != null -> tracks.forEach { rows += Row.TrackFile(it, depth + 1) }
                folderErrors[n.path] != null -> rows += Row.Info("Failed: ${folderErrors[n.path]} — tap to retry", depth + 1, n.path)
                else -> {
                    rows += Row.Info("Loading…", depth + 1, null)
                    loadTracks(n.path)
                }
            }
        }
    }

    /** "Playlists" next to Video and Music: new playlist, then the playlists, each expandable. */
    private fun addPlaylists(rows: MutableList<Row>) {
        val open = PLAYLISTS_KEY in expanded
        rows += Row.PlaylistsRoot(open)
        if (!open) return
        rows += Row.NewPlaylist(1)
        for (p in Library.playlists) {
            val key = playlistKey(p.id)
            val pOpen = key in expanded
            rows += Row.PlaylistEntry(p, 1, pOpen)
            if (!pOpen) continue
            val tracks = Library.cachedPlaylist(p.id)
            when {
                tracks != null && tracks.isEmpty() -> rows += Row.Info("Empty — tap ✎ to add tracks", 2, null)
                tracks != null -> tracks.forEachIndexed { i, t -> rows += Row.PlaylistTrack(p.id, t, i, 2) }
                folderErrors[key] != null -> rows += Row.Info("Failed: ${folderErrors[key]} — tap to retry", 2, key)
                else -> {
                    rows += Row.Info("Loading…", 2, null)
                    loadPlaylist(p.id)
                }
            }
        }
    }

    private fun loadPlaylist(id: String) {
        val key = playlistKey(id)
        if (!loadingFolders.add(key)) return
        folderErrors.remove(key)
        lifecycleScope.launch {
            try {
                Library.playlist(id)
            } catch (e: Exception) {
                folderErrors[key] = e.message ?: e.toString()
            } finally {
                loadingFolders.remove(key)
                render()
            }
        }
    }

    private fun toggleKey(key: String) {
        if (!expanded.remove(key)) expanded += key
        Prefs.expanded = expanded.toSet()
        render()
    }

    private fun openEditor(id: String) {
        editor.launch(Intent(this, PlaylistEditActivity::class.java).putExtra("id", id))
    }

    private fun newPlaylist() {
        val input = EditText(this)
        input.hint = "Playlist name"
        input.setSingleLine()
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this)
        box.orientation = android.widget.LinearLayout.VERTICAL
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(input)
        // where the playlist lives: on the server (shared with the web UI) or on this phone (can mix in local files)
        val where = android.widget.RadioGroup(this)
        val onServer = android.widget.RadioButton(this)
        onServer.id = View.generateViewId()
        onServer.text = "On the server — shared with the web, server tracks only"
        val onPhone = android.widget.RadioButton(this)
        onPhone.id = View.generateViewId()
        onPhone.text = "On this phone — server tracks and local Audiobooks / Music files"
        where.addView(onServer)
        where.addView(onPhone)
        val serverOk = Library.playlistsEnabled && Conn.base != null
        onServer.isEnabled = serverOk
        where.check(if (serverOk) onServer.id else onPhone.id)
        where.setPadding(0, pad / 2, 0, 0)
        box.addView(where)
        AlertDialog.Builder(this)
            .setTitle("New playlist")
            .setView(box)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                lifecycleScope.launch {
                    try {
                        val id = Library.createPlaylist(name, local = where.checkedRadioButtonId == onPhone.id)
                        openEditor(id) // straight to picking tracks, like the web UI
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity, e.message ?: e.toString(), Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun playPlaylist(id: String, trackId: String?) {
        lifecycleScope.launch {
            try {
                val tracks = Library.cachedPlaylist(id) ?: Library.playlist(id).second
                if (tracks.none { !it.missing }) {
                    Toast.makeText(this@MainActivity, "The playlist has no playable tracks", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val loop = Library.playlistLoop(id)
                Engine.playPlaylist(id, tracks, trackId, if (trackId != null) Recent.resumeAt(trackId) else 0.0, loop)
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, e.message ?: e.toString(), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadTracks(path: String) {
        if (!loadingFolders.add(path)) return
        folderErrors.remove(path)
        lifecycleScope.launch {
            try {
                Library.tracks(path)
            } catch (e: Exception) {
                folderErrors[path] = e.message ?: e.toString()
            } finally {
                loadingFolders.remove(path)
                render()
            }
        }
    }

    /** how many files below this folder were opened (videos and local files; server music is loaded lazily) */
    private fun openedIn(n: Node): Int {
        var c = n.videos.count { History.get(it.id) != null } + n.localFiles.count { History.get(it.uri) != null }
        n.folders.forEach { c += openedIn(it) }
        return c
    }

    private fun toggle(n: Node) {
        if (!expanded.remove(n.key)) expanded += n.key
        Prefs.expanded = expanded.toSet()
        render()
    }

    // ---------- actions ----------

    private fun openVideo(id: String) {
        startActivity(Intent(this, VideoActivity::class.java).putExtra("id", id))
    }

    private fun playTrack(t: Track) {
        val tracks = Library.cachedTracks(t.folder) ?: return
        Engine.playMusic(t.folder, tracks, tracks.indexOf(t).coerceAtLeast(0), Recent.resumeAt(t.id))
    }

    private fun playFrom(folder: String, trackId: String?, file: String?, startSec: Double) {
        lifecycleScope.launch {
            try {
                if (!Engine.playFromFolder(folder, trackId, file, startSec)) {
                    Toast.makeText(this@MainActivity, "Track not found — rescan the library", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, e.message ?: e.toString(), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openRecent(r: RecentItem) {
        if (LocalMedia.isLocal(r.id)) {
            val item = LocalMedia.item(r.id)
            when {
                item == null -> Toast.makeText(this, "This file is no longer in the local folders", Toast.LENGTH_SHORT).show()
                item.isVideo -> openVideo(item.uri)
                else -> LocalMedia.playAudio(item, Recent.resumeAt(r.id))
            }
            return
        }
        if (r.kind == "video") {
            if (Library.loaded && Library.video(r.id) == null) {
                Toast.makeText(this, "This video is no longer on the server", Toast.LENGTH_SHORT).show()
                return
            }
            openVideo(r.id)
        } else {
            playFrom(r.folder, r.id, null, Recent.resumeAt(r.id))
        }
    }

    private fun updateMini() {
        val t = Engine.currentTrack()
        if (t == null) {
            mini.visibility = View.GONE
            return
        }
        mini.visibility = View.VISIBLE
        miniTitle.text = t.title
        miniSub.text = listOf(t.artist, t.album).filter { it.isNotBlank() }.joinToString(" — ")
        miniPlay.setImageResource(if (Engine.control.playWhenReady) R.drawable.ic_pause else R.drawable.ic_play)
        val key = t.localUri ?: t.folder // local files carry their own cover
        if (miniFolder != key) {
            miniFolder = key
            miniCover.setImageResource(R.drawable.ic_album)
            lifecycleScope.launch {
                val bmp = Covers.forTrack(t, 200)
                if (bmp != null && miniFolder == key) miniCover.setImageBitmap(bmp)
            }
        }
    }

    // ---------- adapter ----------

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<Row> = emptyList()

        fun indexOf(id: String) = rows.indexOfFirst { rowId(it) == id }

        fun submit(r: List<Row>) {
            rows = r
            notifyDataSetChanged()
        }

        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val layout = if (viewType == 0) R.layout.item_header else R.layout.item_node
            return object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val v = holder.itemView
            val row = rows[position]
            if (row is Row.Header) {
                v.findViewById<TextView>(R.id.text).text = row.text
                val b = v.findViewById<Button>(R.id.action)
                b.visibility = if (row.clear) View.VISIBLE else View.GONE
                b.setOnClickListener { Recent.clear() }
                return
            }
            val chevron = v.findViewById<ImageView>(R.id.chevron)
            val icon = v.findViewById<ImageView>(R.id.icon)
            val thumb = v.findViewById<ImageView>(R.id.thumb)
            // a recycled row: drop the frame it was loading for its previous file
            (thumb.tag as? kotlinx.coroutines.Job)?.cancel()
            thumb.tag = null
            thumb.visibility = View.GONE
            /** server video: its frame instead of the icon, loaded when the row is shown */
            fun showThumb(id: String) {
                if (Thumbs.isMissing(id)) return // keep the icon
                icon.visibility = View.GONE
                thumb.visibility = View.VISIBLE
                val ready = Thumbs.cached(id)
                if (ready != null) {
                    thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                    thumb.setImageBitmap(ready)
                    return
                }
                thumb.scaleType = ImageView.ScaleType.CENTER
                thumb.setImageResource(R.drawable.ic_movie)
                thumb.tag = lifecycleScope.launch {
                    val bmp = Thumbs.get(id)
                    if (bmp != null) {
                        thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                        thumb.setImageBitmap(bmp)
                    }
                }
            }
            val name = v.findViewById<TextView>(R.id.name)
            val meta = v.findViewById<TextView>(R.id.meta)
            val count = v.findViewById<TextView>(R.id.count)
            val bar = v.findViewById<ProgressBar>(R.id.progress)
            val dp = resources.displayMetrics.density
            fun indent(depth: Int) = v.setPaddingRelative((8 * dp + depth * 18 * dp).toInt(), v.paddingTop, v.paddingEnd, v.paddingBottom)
            fun setMeta(text: String) {
                meta.text = text
                meta.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }

            chevron.visibility = View.INVISIBLE
            icon.visibility = View.VISIBLE
            bar.visibility = View.GONE
            count.text = ""
            name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
            v.setOnLongClickListener(null)
            val edit = v.findViewById<ImageButton>(R.id.edit)
            edit.visibility = View.GONE
            val share = v.findViewById<ImageButton>(R.id.share)
            share.visibility = View.GONE
            fun shareable(id: String) {
                share.visibility = View.VISIBLE
                share.setOnClickListener { Links.copy(this@MainActivity, id) }
            }
            // the file a strclient:// link pointed at
            if (linkTarget != null && rowId(row) == linkTarget) v.setBackgroundColor(0x40E5A00D) else v.setBackgroundResource(rowBackground)
            val playingId = Engine.currentTrack()?.id

            /**
             * Opened before: colour, progress bar and "45% · stopped at 12:30" / "✓ watched" for the meta line;
             * "playing at" for the file that is playing right now.
             */
            fun history(id: String, audio: Boolean): String? {
                val w = History.get(id) ?: return null
                if (w.done) {
                    name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.watchedDone))
                    return if (audio) "✓ played" else "✓ watched"
                }
                name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.watched))
                if (w.dur > 0) {
                    bar.visibility = View.VISIBLE
                    bar.progress = ((w.pos / w.dur) * 1000).toInt().coerceIn(0, 1000)
                    val playing = Engine.player.isPlaying && Engine.player.currentMediaItem?.mediaId == id
                    return "${w.percent}% · ${if (playing) "playing at" else "stopped at"} ${fmtTime(w.pos)}"
                }
                return "opened"
            }

            when (row) {
                is Row.Folder -> {
                    val n = row.node
                    indent(row.depth)
                    chevron.visibility = View.VISIBLE
                    chevron.setImageResource(if (row.open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
                    icon.setImageResource(
                        when {
                            n.key == "l:" -> R.drawable.ic_phone
                            n.key == "l:a:" -> R.drawable.ic_book
                            n.key == "l:m:" -> R.drawable.ic_music
                            n.key == "l:v:" -> R.drawable.ic_movie
                            row.depth == 0 -> if (n.music) R.drawable.ic_music else R.drawable.ic_movie
                            else -> R.drawable.ic_folder
                        },
                    )
                    name.text = n.name
                    setMeta("")
                    // series: "3/10" = 3 of the 10 files already opened
                    val seen = openedIn(n)
                    count.text = if (seen > 0) "$seen/${n.count}" else n.count.toString()
                    v.setOnClickListener { toggle(n) }
                    if (n.music && n.hasTracks) v.setOnLongClickListener {
                        playFrom(n.path, null, null, 0.0)
                        Toast.makeText(this@MainActivity, "Playing ${n.name}", Toast.LENGTH_SHORT).show()
                        true
                    }
                }
                is Row.VideoFile -> {
                    val video = row.video
                    indent(row.depth)
                    icon.setImageResource(R.drawable.ic_movie)
                    showThumb(video.id)
                    name.text = video.file
                    val h = history(video.id, false)
                    setMeta(listOfNotNull(h, video.folder.takeIf { row.showPath && it.isNotEmpty() }, fmtSize(video.size)).joinToString(" · "))
                    v.setOnClickListener { openVideo(video.id) }
                    shareable(video.id)
                }
                is Row.TrackFile -> {
                    val t = row.track
                    indent(row.depth)
                    icon.setImageResource(R.drawable.ic_music)
                    name.text = if (t.n > 0) "${t.n}. ${t.title}" else t.title
                    val h = history(t.id, true)
                    setMeta(listOfNotNull(h, t.artist.ifBlank { null }, t.quality.ifBlank { null }).joinToString(" · "))
                    count.text = fmtTime(t.duration)
                    if (t.id == playingId) name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    v.setOnClickListener { playTrack(t) }
                    shareable(t.id)
                }
                is Row.MusicFile -> {
                    indent(0)
                    icon.setImageResource(R.drawable.ic_music)
                    name.text = row.file
                    setMeta(row.folder)
                    v.setOnClickListener { playFrom(row.folder, null, row.file, 0.0) }
                }
                is Row.RecentEntry -> {
                    val r = row.item
                    indent(row.depth)
                    icon.setImageResource(if (r.kind == "video") R.drawable.ic_movie else R.drawable.ic_music)
                    if (r.kind == "video" && !LocalMedia.isLocal(r.id)) showThumb(r.id)
                    name.text = r.title
                    if (r.id == playingId) name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    setMeta(listOf(r.subtitle, r.folder).filter { it.isNotBlank() }.joinToString(" · "))
                    count.text = if (r.dur > 0) "${fmtTime(r.pos)} / ${fmtTime(r.dur)}" else fmtTime(r.pos)
                    if (r.dur > 0) {
                        bar.visibility = View.VISIBLE
                        bar.progress = ((r.pos / r.dur) * 1000).toInt().coerceIn(0, 1000)
                    }
                    v.setOnClickListener { openRecent(r) }
                }
                is Row.LinkRow -> {
                    indent(0)
                    icon.setImageResource(R.drawable.ic_share)
                    name.text = "Go to: ${row.label}"
                    name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    setMeta("at ${fmtTime(row.target.sec)} · tap to open the file and play from there")
                    v.setOnClickListener { openSearchLink() }
                }
                is Row.Info -> {
                    indent(row.depth)
                    icon.visibility = View.INVISIBLE
                    name.text = row.text
                    name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                    setMeta("")
                    val retry = row.retryFolder
                    v.setOnClickListener {
                        when {
                            retry == null -> {}
                            retry == LOCAL_SCAN -> scanLocal()
                            retry.startsWith("pl:") -> loadPlaylist(retry.removePrefix("pl:"))
                            else -> loadTracks(retry)
                        }
                    }
                }
                is Row.LocalFile -> {
                    val it = row.item
                    indent(row.depth)
                    icon.setImageResource(if (it.isVideo) R.drawable.ic_movie else R.drawable.ic_music)
                    name.text = it.name
                    val h = history(it.uri, !it.isVideo)
                    if (it.uri == playingId) name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    val where = if (row.showPath) listOf(LocalMedia.CATEGORIES.first { c -> c.first == it.cat }.second, it.folder).filter { s -> s.isNotEmpty() }.joinToString("/") else ""
                    setMeta(listOfNotNull(h, where.ifEmpty { null }, fmtSize(it.size)).joinToString(" · "))
                    v.setOnClickListener { _ ->
                        if (it.isVideo) openVideo(it.uri) else LocalMedia.playAudio(it, Recent.resumeAt(it.uri))
                    }
                }
                is Row.RecentRoot -> {
                    indent(0)
                    chevron.visibility = View.VISIBLE
                    chevron.setImageResource(if (row.open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
                    icon.setImageResource(R.drawable.ic_history)
                    name.text = "Recently played"
                    setMeta("")
                    count.text = row.count.toString()
                    v.setOnClickListener { toggleKey(RECENT_CLOSED_KEY) }
                    // clear the list: the same place as the playlists' edit button
                    edit.visibility = View.VISIBLE
                    edit.setImageResource(R.drawable.ic_close)
                    edit.contentDescription = "Clear recently played"
                    edit.setOnClickListener { Recent.clear() }
                }
                is Row.RecentGroup -> {
                    indent(1)
                    chevron.visibility = View.VISIBLE
                    chevron.setImageResource(if (row.open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
                    icon.setImageResource(if (row.video) R.drawable.ic_movie else R.drawable.ic_music)
                    name.text = if (row.video) "Video" else "Audio"
                    setMeta("")
                    count.text = row.count.toString()
                    v.setOnClickListener { toggleKey(recentGroupKey(row.video)) }
                }
                is Row.PlaylistsRoot -> {
                    indent(0)
                    chevron.visibility = View.VISIBLE
                    chevron.setImageResource(if (row.open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
                    icon.setImageResource(R.drawable.ic_playlist)
                    name.text = "Playlists"
                    setMeta("")
                    count.text = Library.playlists.size.toString()
                    v.setOnClickListener { toggleKey(PLAYLISTS_KEY) }
                }
                is Row.NewPlaylist -> {
                    indent(row.depth)
                    icon.setImageResource(R.drawable.ic_add)
                    name.text = "New playlist"
                    name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    setMeta("")
                    v.setOnClickListener { newPlaylist() }
                }
                is Row.PlaylistEntry -> {
                    val p = row.info
                    indent(row.depth)
                    chevron.visibility = View.VISIBLE
                    chevron.setImageResource(if (row.open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
                    icon.setImageResource(if (p.local) R.drawable.ic_playlist_phone else R.drawable.ic_playlist)
                    name.text = p.name
                    if (Engine.playlistId == p.id && playingId != null) name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    val where = if (p.local) "on this phone · " else ""
                    val order = if (Library.playlistLoop(p.id)) "🔁 loop · " else ""
                    setMeta("$where$order${p.count} tracks · ${fmtTime(p.duration)}")
                    edit.visibility = View.VISIBLE
                    edit.setImageResource(R.drawable.ic_edit)
                    edit.contentDescription = "Edit playlist"
                    edit.setOnClickListener { openEditor(p.id) }
                    v.setOnClickListener { toggleKey(playlistKey(p.id)) }
                    v.setOnLongClickListener {
                        playPlaylist(p.id, null)
                        Toast.makeText(this@MainActivity, "Playing ${p.name}", Toast.LENGTH_SHORT).show()
                        true
                    }
                }
                is Row.PlaylistTrack -> {
                    val t = row.track
                    indent(row.depth)
                    // where the file is: on the phone or on the server
                    icon.setImageResource(if (t.localUri != null) R.drawable.ic_phone else R.drawable.ic_cloud)
                    name.text = "${row.index + 1}. ${t.title}"
                    count.text = fmtTime(t.duration)
                    if (t.missing) {
                        name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                        setMeta(if (t.localUri != null) "not in the local folders any more · ${t.file}" else "file is missing · ${t.folder}")
                        v.setOnClickListener {
                            Toast.makeText(this@MainActivity, "This file is no longer on the drive", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val h = history(t.id, true)
                        if (t.id == playingId && Engine.playlistId == row.playlistId) {
                            name.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                        }
                        val about = listOf(t.artist, t.album).filter { it.isNotBlank() }.joinToString(" — ")
                        setMeta(listOfNotNull(h, about.ifEmpty { null }).joinToString(" · "))
                        v.setOnClickListener { playPlaylist(row.playlistId, t.id) }
                        if (t.localUri == null) shareable(t.id)
                    }
                }
                is Row.Header -> {}
            }
        }
    }
}

/** "7 Dec 21:05" (the year only when it isn't this one) */
fun fmtDate(ms: Long): String {
    val then = java.util.Calendar.getInstance().apply { timeInMillis = ms }
    val now = java.util.Calendar.getInstance()
    val pattern = if (then.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)) "d MMM HH:mm" else "d MMM yyyy HH:mm"
    return java.text.SimpleDateFormat(pattern, java.util.Locale.ENGLISH).format(java.util.Date(ms))
}
