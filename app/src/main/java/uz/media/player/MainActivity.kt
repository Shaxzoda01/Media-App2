package uz.media.player

import android.Manifest
import android.content.ComponentName
import android.content.ContentUris
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.color.MaterialColors
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputLayout
import com.google.common.util.concurrent.ListenableFuture

data class Track(
    val uri: Uri,
    val title: String,
    val artist: String,
    val duration: Long,
    val isVideo: Boolean,
    val thumb: Uri
)

fun formatTime(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%d:%02d", m, sec)
}

class MainActivity : AppCompatActivity() {

    private lateinit var toolbar: View
    private lateinit var tabs: TabLayout
    private lateinit var searchLayout: TextInputLayout
    private lateinit var listContainer: View
    private lateinit var rv: RecyclerView
    private lateinit var emptyBox: View
    private lateinit var emptyText: TextView
    private lateinit var btnPermission: Button
    private lateinit var playerPanel: LinearLayout
    private lateinit var nowPlaying: TextView
    private lateinit var playerView: PlayerView
    private lateinit var adapter: MediaAdapter

    private var audioTracks: List<Track> = emptyList()
    private var videoTracks: List<Track> = emptyList()
    private var currentList: List<Track> = emptyList()
    private var query = ""
    private var loaded = false
    private var fullscreen = false
    private var currentHasVideo = false
    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasMediaAccess()) loadAll() else showList()
        }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            setFullscreen(false)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            adapter.playingId = mediaItem?.mediaId
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            updateNowPlaying(mediaMetadata)
        }

        override fun onTracksChanged(tracks: Tracks) {
            currentHasVideo = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
            applyPlayerSize()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        toolbar = findViewById(R.id.toolbar)
        tabs = findViewById(R.id.tabs)
        searchLayout = findViewById(R.id.searchLayout)
        listContainer = findViewById(R.id.listContainer)
        rv = findViewById(R.id.rv)
        emptyBox = findViewById(R.id.emptyBox)
        emptyText = findViewById(R.id.emptyText)
        btnPermission = findViewById(R.id.btnPermission)
        playerPanel = findViewById(R.id.playerPanel)
        nowPlaying = findViewById(R.id.nowPlaying)
        playerView = findViewById(R.id.playerView)

        adapter = MediaAdapter { index -> play(index) }
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                showList()
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        findViewById<EditText>(R.id.search).doAfterTextChanged { text ->
            query = text?.toString() ?: ""
            showList()
        }

        btnPermission.setOnClickListener { requestAccess() }
        playerView.setFullscreenButtonClickListener { enter -> setFullscreen(enter) }
        onBackPressedDispatcher.addCallback(this, backCallback)

        if (hasMediaAccess()) {
            loadAll()
        } else {
            showList()
            requestAccess()
        }
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val c = future.get()
                controller = c
                playerView.player = c
                c.addListener(playerListener)
                syncFromController(c)
            } catch (e: Exception) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onRestart() {
        super.onRestart()
        if (hasMediaAccess()) loadAll()
    }

    override fun onStop() {
        controller?.removeListener(playerListener)
        playerView.player = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controller = null
        controllerFuture = null
        super.onStop()
    }

    // ---------- Ruxsatlar ----------

    private fun mediaPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun hasMediaAccess(): Boolean =
        mediaPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestAccess() {
        val perms = mediaPermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        permLauncher.launch(perms.toTypedArray())
    }

    // ---------- Ro'yxat ----------

    private fun loadAll() {
        Thread {
            val a = queryMedia(false)
            val v = queryMedia(true)
            runOnUiThread {
                audioTracks = a
                videoTracks = v
                loaded = true
                showList()
            }
        }.start()
    }

    private fun showList() {
        val source = if (tabs.selectedTabPosition == 1) videoTracks else audioTracks
        val q = query.trim()
        val shown = if (q.isEmpty()) source else source.filter {
            it.title.contains(q, true) || it.artist.contains(q, true)
        }
        currentList = shown
        adapter.submit(shown)

        val access = hasMediaAccess()
        btnPermission.visibility = if (access) View.GONE else View.VISIBLE
        if (!access) {
            emptyText.text = "Musiqa va videolarni ko'rish uchun ruxsat kerak"
            emptyBox.visibility = View.VISIBLE
        } else if (!loaded) {
            emptyText.text = "Yuklanmoqda..."
            emptyBox.visibility = View.VISIBLE
        } else if (shown.isEmpty()) {
            emptyText.text = "Fayl topilmadi"
            emptyBox.visibility = View.VISIBLE
        } else {
            emptyBox.visibility = View.GONE
        }
    }

    private fun queryMedia(video: Boolean): List<Track> {
        val result = ArrayList<Track>()
        try {
            val collection: Uri
            val projection: Array<String>
            val selection: String?
            val sort: String
            if (video) {
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                projection = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.TITLE,
                    MediaStore.Video.Media.DURATION
                )
                selection = null
                sort = MediaStore.Video.Media.DATE_ADDED + " DESC"
            } else {
                collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                projection = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.ALBUM_ID
                )
                selection = MediaStore.Audio.Media.IS_MUSIC + " != 0"
                sort = MediaStore.Audio.Media.TITLE + " COLLATE NOCASE ASC"
            }
            contentResolver.query(collection, projection, selection, null, sort)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val artistCol = if (video) -1 else c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = if (video) -1 else c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val title = c.getString(titleCol) ?: "Nomsiz"
                    val dur = c.getLong(durCol)
                    var artist = if (artistCol >= 0) (c.getString(artistCol) ?: "") else ""
                    if (artist == MediaStore.UNKNOWN_STRING) artist = ""
                    val uri = ContentUris.withAppendedId(collection, id)
                    val thumb = if (video) {
                        uri
                    } else {
                        ContentUris.withAppendedId(
                            Uri.parse("content://media/external/audio/albumart"),
                            c.getLong(albumCol)
                        )
                    }
                    result.add(Track(uri, title, artist, dur, video, thumb))
                }
            }
        } catch (e: Exception) {
        }
        return result
    }

    // ---------- Pleer ----------

    private fun toMediaItem(t: Track): MediaItem {
        val meta = MediaMetadata.Builder().setTitle(t.title)
        if (t.artist.isNotEmpty()) meta.setArtist(t.artist)
        if (!t.isVideo) meta.setArtworkUri(t.thumb)
        return MediaItem.Builder()
            .setMediaId(t.uri.toString())
            .setUri(t.uri)
            .setMediaMetadata(meta.build())
            .build()
    }

    private fun play(index: Int) {
        val c = controller ?: return
        val list = currentList
        if (index !in list.indices) return
        val from = maxOf(0, index - 200)
        val to = minOf(list.size, index + 300)
        val items = list.subList(from, to).map { toMediaItem(it) }
        c.setMediaItems(items, index - from, 0L)
        c.prepare()
        c.play()
        playerPanel.visibility = View.VISIBLE
        currentHasVideo = list[index].isVideo
        applyPlayerSize()
    }

    private fun syncFromController(c: MediaController) {
        val item = c.currentMediaItem ?: return
        playerPanel.visibility = View.VISIBLE
        adapter.playingId = item.mediaId
        updateNowPlaying(c.mediaMetadata)
        currentHasVideo = c.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        applyPlayerSize()
    }

    private fun updateNowPlaying(m: MediaMetadata) {
        nowPlaying.text = listOfNotNull(m.title, m.artist).joinToString(" — ")
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun applyPlayerSize() {
        if (fullscreen) return
        val lp = playerView.layoutParams
        lp.height = dp(if (currentHasVideo) 230 else 150)
        playerView.layoutParams = lp
    }

    private fun setFullscreen(enter: Boolean) {
        fullscreen = enter
        backCallback.isEnabled = enter
        val vis = if (enter) View.GONE else View.VISIBLE
        toolbar.visibility = vis
        tabs.visibility = vis
        searchLayout.visibility = vis
        listContainer.visibility = vis
        nowPlaying.visibility = vis

        val panelLp = playerPanel.layoutParams
        panelLp.height = if (enter) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        playerPanel.layoutParams = panelLp

        if (enter) {
            val lp = playerView.layoutParams
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            playerView.layoutParams = lp
        } else {
            applyPlayerSize()
        }

        requestedOrientation = if (enter) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        val ic = WindowCompat.getInsetsController(window, window.decorView)
        ic.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (enter) ic.hide(WindowInsetsCompat.Type.systemBars()) else ic.show(WindowInsetsCompat.Type.systemBars())
    }
}

class MediaAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<MediaAdapter.VH>() {

    private var items: List<Track> = emptyList()

    var playingId: String? = null
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    fun submit(list: List<Track>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val title: TextView = v.findViewById(R.id.title)
        val sub: TextView = v.findViewById(R.id.sub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_media, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = items[position]
        h.title.text = t.title
        val d = formatTime(t.duration)
        h.sub.text = if (t.artist.isEmpty()) d else t.artist + " • " + d

        val playing = t.uri.toString() == playingId
        val colorAttr = if (playing) {
            androidx.appcompat.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorOnSurface
        }
        h.title.setTextColor(MaterialColors.getColor(h.itemView, colorAttr))

        val icon = if (t.isVideo) R.drawable.ic_video else R.drawable.ic_music
        Glide.with(h.thumb).load(t.thumb).placeholder(icon).error(icon).centerCrop().into(h.thumb)

        h.itemView.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(p)
        }
    }
}
