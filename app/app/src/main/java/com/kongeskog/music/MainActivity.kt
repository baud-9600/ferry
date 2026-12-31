package com.kongeskog.music

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.mudita.mmd.ThemeMMD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var stateStore: TrackStateStore
    private lateinit var serverStore: ServerStore
    private lateinit var mediaLibrary: MediaLibrary
    private val playlistStore = PlaylistStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var resumed by mutableStateOf(true)
    private var hasPermission by mutableStateOf(false)
    private var tracks by mutableStateOf<List<Track>>(emptyList())
    private var playlists by mutableStateOf<List<PlaylistModel>>(emptyList())
    private var musicSort by mutableStateOf(SortOrder.RECENTLY_ADDED)
    private var podcastSort by mutableStateOf(SortOrder.NEWEST)
    private var podcastStatus by mutableStateOf(StatusFilter.ALL)
    private var bookSort by mutableStateOf(SortOrder.TITLE_ASC)
    private var bookStatus by mutableStateOf(StatusFilter.ALL)
    private var serverConfig by mutableStateOf<SubsonicConfig?>(null)
    private var serverSendsPassword by mutableStateOf(false)
    private var serverBusy by mutableStateOf(false)
    private var serverStatus by mutableStateOf<String?>(null)
    private var downloadError by mutableStateOf<String?>(null)
    private val downloadProgress = mutableStateMapOf<String, Float>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        if (granted) reloadAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Strings.init(applicationContext)
        stateStore = TrackStateStore(this)
        stateStore.exportSnapshot()
        serverStore = ServerStore(this)
        mediaLibrary = MediaLibrary(this, stateStore, serverStore)
        serverConfig = ServerSettings.loadConfig(this)
        serverSendsPassword = ServerSettings.sendsPassword(this)
        val prefs = getSharedPreferences("kompakt_music", Context.MODE_PRIVATE)
        musicSort = SortOrder.fromName(prefs.getString("music_sort", null))
        podcastSort = SortOrder.fromName(prefs.getString("podcast_sort", SortOrder.NEWEST.name))
        podcastStatus = StatusFilter.fromName(prefs.getString("podcast_status", prefs.getString("status_filter", null)))
        bookSort = SortOrder.fromName(prefs.getString("book_sort", SortOrder.TITLE_ASC.name))
        bookStatus = StatusFilter.fromName(prefs.getString("book_status", null))

        hasPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

        if (hasPermission) {
            reloadAll()
        } else {
            permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        setContent {
            CompositionLocalProvider(LocalResumed provides resumed) {
                ThemeMMD {
                    MusicApp(
                        hasPermission = hasPermission,
                        canWriteFiles = playlistStore.canWrite(),
                        tracks = tracks,
                        playlists = playlists,
                        musicSort = musicSort,
                        podcastSort = podcastSort,
                        podcastStatus = podcastStatus,
                        bookSort = bookSort,
                        bookStatus = bookStatus,
                        serverConfig = serverConfig,
                        serverSendsPassword = serverSendsPassword,
                        serverBusy = serverBusy,
                        serverStatus = serverStatus,
                        downloadProgress = downloadProgress.toMap(),
                        downloadError = downloadError,
                        onConnectServer = { config -> connectServer(config) },
                        onSyncServer = { syncServer() },
                        onForgetServer = { forgetServer() },
                        onDownloadTrack = { track -> downloadTrack(track) },
                        onRemoveDownload = { track -> removeDownload(track) },
                        onClearDownloadError = { downloadError = null },
                        onRequestPermission = {
                            permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                        },
                        onOpenAllFilesSettings = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                            startActivity(intent)
                        },
                        onMusicSortChange = { next ->
                            musicSort = next
                            prefs.edit().putString("music_sort", next.name).apply()
                        },
                        onResetMusicSort = {
                            musicSort = SortOrder.RECENTLY_ADDED
                            prefs.edit().putString("music_sort", SortOrder.RECENTLY_ADDED.name).apply()
                        },
                        onPodcastSortChange = { next ->
                            podcastSort = next
                            prefs.edit().putString("podcast_sort", next.name).apply()
                        },
                        onPodcastStatusChange = { next ->
                            podcastStatus = next
                            prefs.edit().putString("podcast_status", next.name).apply()
                        },
                        onResetPodcastFilters = {
                            podcastStatus = StatusFilter.ALL
                            podcastSort = SortOrder.NEWEST
                            prefs.edit()
                                .putString("podcast_status", StatusFilter.ALL.name)
                                .putString("podcast_sort", SortOrder.NEWEST.name)
                                .apply()
                        },
                        onBookSortChange = { next ->
                            bookSort = next
                            prefs.edit().putString("book_sort", next.name).apply()
                        },
                        onBookStatusChange = { next ->
                            bookStatus = next
                            prefs.edit().putString("book_status", next.name).apply()
                        },
                        onResetBookFilters = {
                            bookStatus = StatusFilter.ALL
                            bookSort = SortOrder.TITLE_ASC
                            prefs.edit()
                                .putString("book_status", StatusFilter.ALL.name)
                                .putString("book_sort", SortOrder.TITLE_ASC.name)
                                .apply()
                        },
                        onRefresh = { reloadAll() },
                        onPlayContext = { contextName, list, idx ->
                            PlaybackController.playContext(this, contextName, list, idx)
                        },
                        onPlayNext = { track ->
                            PlaybackController.playNext(this, track)
                        },
                        onAddToQueue = { track ->
                            PlaybackController.addToQueue(this, track)
                        },
                        onToggleListened = { track ->
                            stateStore.setListened(track.path, !track.isListened)
                            reloadAll()
                        },
                        onResetProgress = { track ->
                            stateStore.savePosition(track.path, 0L, markListened = false)
                            reloadAll()
                        },
                        onDeleteTrack = { track ->
                            if (track.isServer) {
                                removeDownload(track)
                            } else {
                                PlaybackController.onTrackDeleted(track.path)
                                if (mediaLibrary.deleteTrack(track, playlistStore)) {
                                    reloadAll()
                                }
                            }
                        },
                        onCreatePlaylist = { name, initialTracks ->
                            val created = playlistStore.createPlaylist(name, initialTracks)
                            if (created != null) reloadAll()
                            created?.name
                        },
                        onRenamePlaylist = { pl, newName ->
                            val renamed = playlistStore.renamePlaylist(pl, newName)
                            if (renamed != null) reloadAll()
                            renamed
                        },
                        onDeletePlaylist = { pl ->
                            if (playlistStore.deletePlaylist(pl)) reloadAll()
                        },
                        onAddTracksToPlaylist = { pl, toAdd ->
                            val byPath = tracks.associateBy { it.path }
                            if (playlistStore.addTracks(pl, toAdd, byPath)) reloadAll()
                        },
                        onSavePlaylistTracks = { pl, ordered ->
                            if (playlistStore.savePlaylist(pl, ordered)) reloadAll()
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        serverConfig = ServerSettings.loadConfig(this)
        serverSendsPassword = ServerSettings.sendsPassword(this)
        hasPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (hasPermission) {
            reloadAll()
        }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun progressText(progress: SubsonicProgress): String = when (progress) {
        is SubsonicProgress.Songs -> Strings.get(
            R.string.server_syncing_songs, "Reading songs %1\$d / %2\$d", progress.done, progress.total,
        )
        is SubsonicProgress.Albums -> Strings.get(
            R.string.server_syncing_albums, "Reading albums %1\$d / %2\$d", progress.done, progress.total,
        )
        is SubsonicProgress.Folders -> Strings.get(
            R.string.server_syncing_folders, "Walking folders · %1\$d", progress.done,
        )
    }

    private fun connectServer(config: SubsonicConfig) {
        if (serverBusy) return
        serverBusy = true
        downloadError = null
        serverStatus = Strings.get(R.string.server_connecting, "Connecting…")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SubsonicSync.sync(this@MainActivity, config) { progress ->
                    runOnUiThread { serverStatus = progressText(progress) }
                }
            }
            when (result) {
                is SubsonicResult.Success -> {
                    ServerSettings.saveConfig(this@MainActivity, config)
                    serverConfig = config
                    serverSendsPassword = ServerSettings.sendsPassword(this@MainActivity)
                    serverStatus = Strings.get(R.string.server_synced, "%1\$d songs synced.", result.value, result.value)
                    reloadAll()
                }
                is SubsonicResult.Failure -> {
                    serverStatus = result.message
                }
            }
            serverBusy = false
        }
    }

    private fun syncServer() {
        val config = serverConfig ?: return
        if (serverBusy) return
        serverBusy = true
        downloadError = null
        serverStatus = Strings.get(R.string.server_syncing, "Syncing library…")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SubsonicSync.sync(this@MainActivity, config) { progress ->
                    runOnUiThread { serverStatus = progressText(progress) }
                }
            }
            when (result) {
                is SubsonicResult.Success -> {
                    serverStatus = Strings.get(R.string.server_synced, "%1\$d songs synced.", result.value, result.value)
                    reloadAll()
                }
                is SubsonicResult.Failure -> serverStatus = result.message
            }
            serverBusy = false
        }
    }

    private fun forgetServer() {
        if (serverBusy) return
        serverBusy = true
        scope.launch {
            withContext(Dispatchers.IO) {
                SubsonicSync.forget(this@MainActivity)
                mediaLibrary.loadTracks()
            }
            serverConfig = null
            serverSendsPassword = false
            serverStatus = null
            serverBusy = false
            reloadAll()
        }
    }

    private fun downloadTrack(track: Track) {
        if (track.path in downloadProgress) return
        downloadError = null
        downloadProgress[track.path] = 0f
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                ServerDownloader.download(this@MainActivity, track) { fraction ->
                    runOnUiThread { downloadProgress[track.path] = fraction }
                }
            }
            downloadProgress.remove(track.path)
            when (result) {
                is SubsonicResult.Success -> reloadAll()
                is SubsonicResult.Failure -> {
                    downloadError = result.message
                    serverStatus = result.message
                }
            }
        }
    }

    private fun removeDownload(track: Track) {
        scope.launch {
            withContext(Dispatchers.IO) {
                ServerDownloader.removeDownload(this@MainActivity, track)
            }
            reloadAll()
        }
    }

    private fun reloadAll() {
        tracks = mediaLibrary.loadTracks()
        playlists = playlistStore.loadPlaylists()
        PlaybackController.refreshTrackMetadata(tracks.associateBy { it.path })
    }
}
