package com.kongeskog.music

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class ServerTrackRow(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val albumId: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val durationMillis: Long?,
    val suffix: String?,
    val streamUrl: String,
    val localPath: String?,
    val addedAtSec: Long = 0L,
)

/** Login of the music server set up in the app, kept in private shared preferences. */
object ServerSettings {
    private const val PREFS = "ferry_server"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_USER = "user"
    private const val KEY_PASSWORD = "password"
    private const val KEY_API_VERSION = "auth_api_version"
    private const val KEY_PASSWORD_FORM = "auth_password_form"
    private const val KEY_LAST_SYNC = "last_sync"
    private const val KEY_SYNCED_PLAYLISTS = "synced_playlists"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadConfig(context: Context): SubsonicConfig? {
        val p = prefs(context)
        val config = SubsonicConfig(
            baseUrl = p.getString(KEY_BASE_URL, "") ?: "",
            user = p.getString(KEY_USER, "") ?: "",
            password = p.getString(KEY_PASSWORD, "") ?: "",
        )
        return config.takeIf { it.isComplete }
    }

    fun saveConfig(context: Context, config: SubsonicConfig) {
        prefs(context).edit()
            .putString(KEY_BASE_URL, config.baseUrl.trim())
            .putString(KEY_USER, config.user.trim())
            .putString(KEY_PASSWORD, config.password)
            .apply()
    }

    private fun authKey(config: SubsonicConfig) = config.normalisedBaseUrl + "\n" + config.user.trim()

    fun loadAuth(context: Context, config: SubsonicConfig): SubsonicAuth {
        val p = prefs(context)
        if (p.getString("auth_key", null) != authKey(config)) return SubsonicAuth()
        return SubsonicAuth(
            apiVersion = p.getString(KEY_API_VERSION, null),
            passwordForm = p.getBoolean(KEY_PASSWORD_FORM, false),
        )
    }

    fun saveAuth(context: Context, config: SubsonicConfig, auth: SubsonicAuth) {
        prefs(context).edit()
            .putString("auth_key", authKey(config))
            .putString(KEY_API_VERSION, auth.apiVersion)
            .putBoolean(KEY_PASSWORD_FORM, auth.passwordForm)
            .apply()
    }

    fun sendsPassword(context: Context): Boolean {
        val config = loadConfig(context) ?: return false
        return loadAuth(context, config).sendsPassword
    }

    fun lastSync(context: Context): Long = prefs(context).getLong(KEY_LAST_SYNC, 0L)

    fun setLastSync(context: Context, atMs: Long) {
        prefs(context).edit().putLong(KEY_LAST_SYNC, atMs).apply()
    }

    fun syncedPlaylists(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_SYNCED_PLAYLISTS, emptySet())?.toSet() ?: emptySet()

    fun setSyncedPlaylists(context: Context, names: Set<String>) {
        prefs(context).edit().putStringSet(KEY_SYNCED_PLAYLISTS, names).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}

/** Local copy of the server's library, and the login that goes with it. */
class ServerStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "server_library.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE server_track (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT,
                album_id TEXT,
                track_no INTEGER,
                disc_no INTEGER,
                year INTEGER,
                duration_ms INTEGER,
                suffix TEXT,
                stream_url TEXT NOT NULL,
                local_path TEXT,
                added_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun toValues(row: ServerTrackRow): ContentValues = ContentValues().apply {
        put("id", row.id)
        put("title", row.title)
        put("artist", row.artist)
        put("album", row.album)
        put("album_id", row.albumId)
        put("track_no", row.trackNumber)
        put("disc_no", row.discNumber)
        put("year", row.year)
        put("duration_ms", row.durationMillis)
        put("suffix", row.suffix)
        put("stream_url", row.streamUrl)
        put("local_path", row.localPath)
        put("added_at", row.addedAtSec)
    }

    private val columns = arrayOf(
        "id", "title", "artist", "album", "album_id", "track_no", "disc_no", "year",
        "duration_ms", "suffix", "stream_url", "local_path", "added_at",
    )

    private fun fromCursor(c: android.database.Cursor) = ServerTrackRow(
        id = c.getString(0),
        title = c.getString(1),
        artist = c.getString(2),
        album = if (c.isNull(3)) null else c.getString(3),
        albumId = if (c.isNull(4)) null else c.getString(4),
        trackNumber = if (c.isNull(5)) null else c.getInt(5),
        discNumber = if (c.isNull(6)) null else c.getInt(6),
        year = if (c.isNull(7)) null else c.getInt(7),
        durationMillis = if (c.isNull(8)) null else c.getLong(8),
        suffix = if (c.isNull(9)) null else c.getString(9),
        streamUrl = c.getString(10),
        localPath = if (c.isNull(11)) null else c.getString(11),
        addedAtSec = c.getLong(12),
    )

    @Synchronized
    fun allRows(): List<ServerTrackRow> {
        val out = ArrayList<ServerTrackRow>()
        readableDatabase.query("server_track", columns, null, null, null, null, "added_at ASC, title COLLATE NOCASE ASC").use { c ->
            while (c.moveToNext()) out += fromCursor(c)
        }
        return out
    }

    @Synchronized
    fun row(id: String): ServerTrackRow? {
        readableDatabase.query("server_track", columns, "id = ?", arrayOf(id), null, null, null).use { c ->
            if (c.moveToFirst()) return fromCursor(c)
        }
        return null
    }

    @Synchronized
    fun replaceLibrary(rows: List<SubsonicTrackRowInput>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val kept = HashMap<String, String>()
            db.query("server_track", arrayOf("id", "local_path", "added_at"), "local_path IS NOT NULL", null, null, null, null).use { c ->
                while (c.moveToNext()) {
                    val local = c.getString(1)
                    if (local != null && File(local).exists()) kept[c.getString(0)] = local
                }
            }
            // Kept downloads stay even if the server no longer lists them; everything else
            // follows the server, which is the authority on what it has.
            db.delete("server_track", "local_path IS NULL", null)
            val now = System.currentTimeMillis() / 1000L
            rows.forEachIndexed { index, input ->
                val existing = kept[input.row.id]
                val row = input.row.copy(localPath = existing, addedAtSec = (now + index))
                db.insertWithOnConflict("server_track", null, toValues(row), SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun setLocalPath(id: String, path: String?) {
        val values = ContentValues().apply { put("local_path", path) }
        writableDatabase.update("server_track", values, "id = ?", arrayOf(id))
    }

    @Synchronized
    fun localPaths(): Set<String> {
        val out = HashSet<String>()
        readableDatabase.query("server_track", arrayOf("local_path"), "local_path IS NOT NULL", null, null, null, null).use { c ->
            while (c.moveToNext()) c.getString(0)?.let { out += it }
        }
        return out
    }

    @Synchronized
    fun count(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM server_track", null).use { c ->
            if (c.moveToFirst()) return c.getInt(0)
        }
        return 0
    }

    @Synchronized
    fun deleteAll() {
        writableDatabase.delete("server_track", null, null)
    }

    @Synchronized
    fun allTracks(): List<Track> = allRows().map { row ->
        val local = row.localPath?.takeIf { File(it).exists() }
        Track(
            id = row.id.hashCode().toLong(),
            title = row.title,
            artist = row.artist.ifBlank { "Unknown artist" },
            album = row.album.orEmpty(),
            durationMs = row.durationMillis ?: 0L,
            path = SubsonicSync.songPath(row.id),
            dateAddedSec = row.addedAtSec,
            folder = "Server",
            isPodcast = false,
            serverId = row.id,
            streamUrl = row.streamUrl,
            localPath = local,
        )
    }
}

/** A row as the sync writes it; [row] carries the server song as read. */
data class SubsonicTrackRowInput(val row: ServerTrackRow)

object ServerSession {
    fun client(context: Context, config: SubsonicConfig? = ServerSettings.loadConfig(context)): SubsonicClient? {
        if (config == null || !config.isComplete) return null
        return SubsonicClient(
            config = config,
            initialAuth = ServerSettings.loadAuth(context, config),
            onAuthLearned = { ServerSettings.saveAuth(context, config, it) },
        )
    }

    fun signedUrl(context: Context, url: String): String? {
        if (url.isBlank()) return null
        return client(context)?.signed(url)
    }
}

object SubsonicSync {
    const val SOURCE_TYPE = "SUBSONIC"

    fun songPath(id: String) = "subsonic:$id"

    suspend fun sync(
        context: Context,
        config: SubsonicConfig,
        onProgress: suspend (SubsonicProgress) -> Unit = {},
    ): SubsonicResult<Int> {
        val client = ServerSession.client(context, config)
            ?: return SubsonicResult.Failure(Strings.get(R.string.server_not_configured, "No music server is set up."))
        when (val pong = client.ping()) {
            is SubsonicResult.Failure -> return pong
            is SubsonicResult.Success -> Unit
        }
        val library = when (val r = client.fetchLibrary(onProgress)) {
            is SubsonicResult.Failure -> return r
            is SubsonicResult.Success -> r.value
        }
        val albumsById = library.albums.associateBy { it.id }
        val rows = library.songs.map { song ->
            val album = song.albumId?.let { albumsById[it] }
            SubsonicTrackRowInput(
                ServerTrackRow(
                    id = song.id,
                    title = song.title,
                    artist = album?.artist ?: song.artist,
                    album = song.album,
                    albumId = song.albumId,
                    trackNumber = song.trackNumber,
                    discNumber = song.discNumber,
                    year = song.year,
                    durationMillis = song.durationMillis,
                    suffix = song.suffix,
                    streamUrl = client.streamUrl(song.id, song.suffix),
                    localPath = null,
                )
            )
        }
        withContext(Dispatchers.IO) {
            ServerStore(context).replaceLibrary(rows)
            syncPlaylists(context, client, library)
        }
        ServerSettings.setLastSync(context, System.currentTimeMillis())
        return SubsonicResult.Success(rows.size)
    }

    private suspend fun syncPlaylists(context: Context, client: MusicServerClient, library: SubsonicLibrary) {
        val playlists = (client.fetchPlaylists() as? SubsonicResult.Success)?.value ?: return
        val dir = File(Environment.getExternalStorageDirectory(), "Music/Playlists")
        if (!dir.exists() && !dir.mkdirs()) return
        val store = PlaylistStore()
        val previouslySynced = ServerSettings.syncedPlaylists(context)
        val localNames = store.loadPlaylists()
            .filter { it.name !in previouslySynced }
            .map { LibraryLogic.sanitizePlaylistName(it.name) }
            .toHashSet()
        val availableIds = library.songs.map { it.id }.toHashSet()
        val nowSynced = HashSet<String>()
        for (pl in playlists) {
            val safe = LibraryLogic.sanitizePlaylistName(pl.name)
            if (safe in localNames) continue
            val ids = pl.songIds.filter { it in availableIds }
            if (ids.isEmpty()) continue
            val content = buildString {
                append("#EXTM3U\n")
                ids.forEach { append(SubsonicSync.songPath(it)).append('\n') }
            }
            try {
                File(dir, "$safe.m3u8").writeText(content, Charsets.UTF_8)
                nowSynced += safe
            } catch (_: Exception) {
            }
        }
        for (gone in previouslySynced - nowSynced) {
            File(dir, "$gone.m3u8").delete()
        }
        ServerSettings.setSyncedPlaylists(context, nowSynced)
    }

    suspend fun forget(context: Context) = withContext(Dispatchers.IO) {
        ServerStore(context).deleteAll()
        val dir = File(Environment.getExternalStorageDirectory(), "Music/Playlists")
        ServerSettings.syncedPlaylists(context).forEach { name ->
            File(dir, "$name.m3u8").delete()
        }
        ServerSettings.clear(context)
    }
}

object ServerDownloader {
    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .addNetworkInterceptor(ServerLogin.noPlainRedirectWithLogin)
            .build()
    }

    private fun downloadsDir(): File? {
        val dir = File(Environment.getExternalStorageDirectory(), "Music/Ferry Server")
        if (!dir.exists() && !dir.mkdirs()) return null
        return dir
    }

    private fun extensionFor(suffix: String?): String {
        val s = suffix?.lowercase()?.trim() ?: return "mp3"
        return if (s in PLAYABLE_SUFFIXES) s else "mp3"
    }

    private fun safeName(name: String): String =
        name.replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), "-")
            .replace(Regex("\\s+"), " ")
            .trim('.', ' ')
            .take(120)
            .ifBlank { "Song" }

    suspend fun download(
        context: Context,
        track: Track,
        onProgress: (Float) -> Unit = {},
    ): SubsonicResult<String> = withContext(Dispatchers.IO) {
        val songId = track.serverId
            ?: return@withContext SubsonicResult.Failure(Strings.get(R.string.server_download_failed, "The song could not be downloaded."))
        val store = ServerStore(context)
        val row = store.row(songId)
            ?: return@withContext SubsonicResult.Failure(Strings.get(R.string.server_download_failed, "The song could not be downloaded."))
        val dir = downloadsDir()
            ?: return@withContext SubsonicResult.Failure(Strings.get(R.string.service_subsonic_download_no_storage, "There is nowhere on this phone to put it."))
        val target = File(dir, safeName("${row.artist} - ${row.title}") + "." + extensionFor(row.suffix))
        if (target.exists() && target.length() > 0L) {
            store.setLocalPath(songId, target.absolutePath)
            onProgress(1f)
            return@withContext SubsonicResult.Success(target.absolutePath)
        }
        val client = ServerSession.client(context)
            ?: return@withContext SubsonicResult.Failure(Strings.get(R.string.server_not_configured, "No music server is set up."))
        val address = client.signed(row.streamUrl)
        val partial = File(target.absolutePath + ".part")
        try {
            val request = Request.Builder().url(address).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext SubsonicResult.Failure(
                        Strings.get(R.string.service_subsonic_download_server_answered, "The server answered %1\$d.", response.code),
                    )
                }
                val body = response.body
                    ?: return@withContext SubsonicResult.Failure(Strings.get(R.string.service_subsonic_download_empty, "The server sent nothing."))
                val total = body.contentLength()
                var written = 0L
                var lastPercent = -1
                partial.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            coroutineContext.ensureActive()
                            out.write(buffer, 0, read)
                            written += read
                            if (total > 0) {
                                val percent = ((written * 100) / total).toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent / 100f)
                                }
                            }
                        }
                    }
                }
            }
            if (partial.length() <= 0L) {
                partial.delete()
                return@withContext SubsonicResult.Failure(Strings.get(R.string.service_subsonic_download_empty, "The server sent nothing."))
            }
            val placed = partial.renameTo(target) ||
                runCatching { partial.copyTo(target, overwrite = true).length() == partial.length() }.getOrDefault(false)
            partial.delete()
            if (!placed) {
                target.delete()
                return@withContext SubsonicResult.Failure(Strings.get(R.string.service_subsonic_download_not_saved, "The download could not be saved."))
            }
            store.setLocalPath(songId, target.absolutePath)
            MediaScannerConnection.scanFile(context.applicationContext, arrayOf(target.absolutePath), null, null)
            onProgress(1f)
            SubsonicResult.Success(target.absolutePath)
        } catch (e: kotlinx.coroutines.CancellationException) {
            partial.delete()
            throw e
        } catch (e: Exception) {
            partial.delete()
            android.util.Log.w("ServerDownloader", "download failed for $songId", e)
            SubsonicResult.Failure(Strings.get(R.string.service_subsonic_download_unfinished, "That song did not finish downloading."))
        }
    }

    suspend fun removeDownload(context: Context, track: Track): Boolean = withContext(Dispatchers.IO) {
        val songId = track.serverId ?: return@withContext false
        val local = track.localPath ?: return@withContext false
        val file = File(local)
        val deleted = !file.exists() || file.delete()
        val resolver = context.applicationContext.contentResolver
        runCatching {
            val uri = Uri.fromFile(file)
            resolver.delete(uri, null, null)
        }
        MediaScannerConnection.scanFile(context.applicationContext, arrayOf(file.absolutePath), null, null)
        if (deleted) ServerStore(context).setLocalPath(songId, null)
        deleted
    }
}
