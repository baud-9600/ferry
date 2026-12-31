package com.kongeskog.music

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** What the library needs from a music server. */
interface MusicServerClient {
    suspend fun ping(): SubsonicResult<Unit>
    suspend fun fetchLibrary(onProgress: suspend (SubsonicProgress) -> Unit = {}): SubsonicResult<SubsonicLibrary>
    suspend fun fetchAlbum(albumId: String): SubsonicResult<Pair<SubsonicAlbum, List<SubsonicSong>>>
    suspend fun fetchSong(songId: String): SubsonicResult<SubsonicSong?>
    suspend fun fetchArtist(artistId: String): SubsonicResult<Pair<String, List<SubsonicAlbum>>>
    suspend fun fetchPlaylists(): SubsonicResult<List<SubsonicPlaylist>>
    fun streamUrl(songId: String, suffix: String?): String
    fun signed(url: String): String
    val sendsPassword: Boolean
}

/**
 * Talks to a Navidrome server, or anything else that speaks Subsonic (Airsonic, Gonic,
 * Nextcloud Music). Ported from jimeikin's Subsonic integration.
 *
 * Requests are signed with md5(password + salt) and a fresh salt per request; the server's
 * token scheme is what this uses. A server too old for tokens, or one that answers error 41
 * (Nextcloud Music, LDAP-backed servers), gets the hex-encoded password instead once it has
 * asked for it, and [sendsPassword] turns true so the UI can say so.
 */
class SubsonicClient(
    private val config: SubsonicConfig,
    initialAuth: SubsonicAuth = SubsonicAuth(),
    private val onAuthLearned: (SubsonicAuth) -> Unit = {},
) : MusicServerClient {

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addNetworkInterceptor(ServerLogin.noPlainRedirectWithLogin)
            .build()
    }

    override suspend fun ping(): SubsonicResult<Unit> = request("ping").map { }

    override suspend fun fetchLibrary(
        onProgress: suspend (SubsonicProgress) -> Unit,
    ): SubsonicResult<SubsonicLibrary> =
        SubsonicLibraryReader { method, params -> request(method, params) }.read(onProgress)

    override suspend fun fetchAlbum(albumId: String): SubsonicResult<Pair<SubsonicAlbum, List<SubsonicSong>>> =
        reader.readAlbum(albumId)

    override suspend fun fetchSong(songId: String): SubsonicResult<SubsonicSong?> = reader.readSong(songId)

    override suspend fun fetchArtist(artistId: String): SubsonicResult<Pair<String, List<SubsonicAlbum>>> =
        reader.readArtist(artistId)

    private val reader get() = SubsonicLibraryReader { method, params -> request(method, params) }

    override fun streamUrl(songId: String, suffix: String?): String {
        val playable = suffix != null && suffix.lowercase() in PLAYABLE_SUFFIXES
        return ServerLogin.strip(
            url(
                "stream",
                if (playable) mapOf("id" to songId, "format" to "raw")
                else mapOf("id" to songId, "format" to "mp3"),
            ),
        )
    }

    override fun signed(url: String): String {
        if (!url.startsWith(config.normalisedBaseUrl + "/rest/")) return url
        val bare = ServerLogin.without(url, setOf("u", "t", "s", "p", "v"))
        return ServerLogin.appended(bare, loginQuery())
    }

    private fun loginQuery(): String {
        val fields = linkedMapOf("u" to config.user)
        if (sendsPassword) {
            fields["p"] = "enc:" + config.password.toByteArray().joinToString("") { "%02x".format(it) }
        } else {
            val salt = newSalt()
            fields["t"] = md5(config.password + salt)
            fields["s"] = salt
        }
        fields["v"] = apiVersion
        return fields.entries.joinToString("&") { (k, v) ->
            k + "=" + java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
        }
    }

    override suspend fun fetchPlaylists(): SubsonicResult<List<SubsonicPlaylist>> {
        val body = when (val r = request("getPlaylists")) {
            is SubsonicResult.Failure -> return r
            is SubsonicResult.Success -> r.value
        }
        val array = body.optJSONObject("playlists")?.optJSONArray("playlist")
        val result = mutableListOf<SubsonicPlaylist>()
        for (i in 0 until (array?.length() ?: 0)) {
            val o = array!!.getJSONObject(i)
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val name = o.optString("name").ifBlank { "Playlist" }
            val songs = when (val songsResult = fetchPlaylistSongIds(id)) {
                is SubsonicResult.Failure -> return songsResult
                is SubsonicResult.Success -> songsResult.value
            }
            if (songs.isNotEmpty()) result += SubsonicPlaylist(id, name, songs)
        }
        return SubsonicResult.Success(result)
    }

    private suspend fun fetchPlaylistSongIds(playlistId: String): SubsonicResult<List<String>> {
        val body = when (val r = request("getPlaylist", mapOf("id" to playlistId))) {
            is SubsonicResult.Failure -> return r
            is SubsonicResult.Success -> r.value
        }
        val array = body.optJSONObject("playlist")?.optJSONArray("entry")
        val ids = mutableListOf<String>()
        for (i in 0 until (array?.length() ?: 0)) {
            array!!.getJSONObject(i).optString("id").takeIf { it.isNotBlank() }?.let { ids += it }
        }
        return SubsonicResult.Success(ids)
    }

    @Volatile
    private var apiVersion = initialAuth.apiVersion
        ?.takeIf { isOlder(it, API_VERSION) }
        ?: API_VERSION

    @Volatile
    private var passwordForm = initialAuth.passwordForm

    override val sendsPassword: Boolean get() = passwordForm || isOlder(apiVersion, TOKENS_SINCE)

    private suspend fun request(
        method: String,
        params: Map<String, String> = emptyMap(),
    ): SubsonicResult<JSONObject> {
        var result = requestOnce(method, params)
        repeat(2) {
            val failure = result as? SubsonicResult.Failure ?: return result
            if (!adjustTo(failure)) return result
            onAuthLearned(SubsonicAuth(apiVersion.takeIf { it != API_VERSION }, passwordForm))
            result = requestOnce(method, params)
        }
        return result
    }

    private fun adjustTo(failure: SubsonicResult.Failure): Boolean = when (failure.code) {
        ERROR_SERVER_TOO_OLD -> {
            val theirs = failure.serverVersion
            if (theirs != null && theirs != apiVersion && isOlder(theirs, apiVersion)) {
                apiVersion = theirs
                true
            } else false
        }
        ERROR_NO_TOKENS -> if (!sendsPassword) {
            passwordForm = true
            true
        } else false
        else -> false
    }

    private suspend fun requestOnce(
        method: String,
        params: Map<String, String>,
    ): SubsonicResult<JSONObject> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url(method, params)).build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext SubsonicResult.Failure(
                        Strings.get(R.string.service_subsonic_download_server_answered, "The server answered %1\$d.", response.code),
                        code = -response.code,
                    )
                }
                val text = response.body?.string().orEmpty()
                val body = runCatching { JSONObject(text) }.getOrNull()?.optJSONObject("subsonic-response")
                    ?: return@withContext SubsonicResult.Failure(
                        Strings.get(R.string.service_subsonic_not_a_music_server, "That address answered, but not like a music server."),
                    )
                if (body.optString("status") != "ok") {
                    val error = body.optJSONObject("error")
                    val code = error?.optInt("code")
                    return@withContext SubsonicResult.Failure(
                        when (code) {
                            40 -> Strings.get(R.string.service_subsonic_login_refused, "That username and password were not accepted.")
                            ERROR_NO_TOKENS -> Strings.get(R.string.service_subsonic_no_tokens, "This server does not take token sign-in, and it refused the password too.")
                            50 -> Strings.get(R.string.service_subsonic_not_allowed, "That account is not allowed to read the library.")
                            else -> error?.optString("message")?.takeIf { it.isNotBlank() }
                                ?: Strings.get(R.string.service_subsonic_refused, "The server refused the request.")
                        },
                        code = code,
                        serverVersion = body.optString("version").takeIf { it.isNotBlank() },
                    )
                }
                SubsonicResult.Success(body)
            }
        } catch (e: Exception) {
            android.util.Log.w("SubsonicClient", "$method failed", e)
            SubsonicResult.Failure(Strings.get(R.string.service_subsonic_unreachable, "The server could not be reached."))
        }
    }

    private fun url(method: String, params: Map<String, String> = emptyMap()): String {
        val salt = newSalt()
        val builder = Uri.parse(config.normalisedBaseUrl).buildUpon()
            .appendPath("rest")
            .appendPath(method)
            .appendQueryParameter("u", config.user)
        if (sendsPassword) {
            builder.appendQueryParameter("p", "enc:" + config.password.toByteArray().joinToString("") { "%02x".format(it) })
        } else {
            builder
                .appendQueryParameter("t", md5(config.password + salt))
                .appendQueryParameter("s", salt)
        }
        builder
            .appendQueryParameter("v", apiVersion)
            .appendQueryParameter("c", CLIENT_NAME)
            .appendQueryParameter("f", "json")
        params.forEach { (k, v) -> builder.appendQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun newSalt(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun md5(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val API_VERSION = "1.16.1"
        const val TOKENS_SINCE = "1.13.0"
        const val ERROR_SERVER_TOO_OLD = 30
        const val ERROR_NO_TOKENS = 41
        const val CLIENT_NAME = "ferry"
    }
}

internal val PLAYABLE_SUFFIXES = setOf(
    "mp3", "m4a", "m4b", "aac", "mp4", "flac", "ogg", "oga", "opus", "wav", "mka",
)

data class SubsonicAuth(
    val apiVersion: String? = null,
    val passwordForm: Boolean = false,
) {
    val sendsPassword: Boolean get() = passwordForm || (apiVersion != null && isOlder(apiVersion, "1.13.0"))
}

data class SubsonicConfig(
    val baseUrl: String,
    val user: String,
    val password: String,
) {
    override fun toString(): String = "SubsonicConfig(${normalisedBaseUrl})"

    val normalisedBaseUrl: String
        get() {
            val trimmed = baseUrl.trim().trimEnd('/')
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        }

    val isComplete: Boolean
        get() = baseUrl.isNotBlank() && user.isNotBlank() && password.isNotBlank()
}

sealed interface SubsonicResult<out T> {
    data class Success<T>(val value: T) : SubsonicResult<T>
    data class Failure(
        val message: String,
        val code: Int? = null,
        val serverVersion: String? = null,
    ) : SubsonicResult<Nothing> {
        val isAboutTheAccount: Boolean get() = code == 40 || code == 41 || code == 50
    }
}

internal inline fun <T, R> SubsonicResult<T>.map(transform: (T) -> R): SubsonicResult<R> =
    when (this) {
        is SubsonicResult.Success -> SubsonicResult.Success(transform(value))
        is SubsonicResult.Failure -> this
    }

data class SubsonicLibrary(
    val albums: List<SubsonicAlbum>,
    val songs: List<SubsonicSong>,
)

data class SubsonicPlaylist(
    val id: String,
    val name: String,
    val songIds: List<String>,
)

data class SubsonicAlbum(
    val id: String,
    val name: String,
    val artist: String,
    val artistId: String?,
    val year: Int?,
    val songCount: Int? = null,
)

data class SubsonicSong(
    val id: String,
    val title: String,
    val artist: String,
    val artistId: String?,
    val album: String?,
    val albumId: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val durationMillis: Long?,
    val sizeBytes: Long?,
    val suffix: String?,
)

internal fun isOlder(a: String, b: String): Boolean {
    val x = a.split('.').map { it.toIntOrNull() ?: 0 }
    val y = b.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(x.size, y.size)) {
        val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
        if (d != 0) return d < 0
    }
    return false
}
