package com.kongeskog.music

import okhttp3.Interceptor
import java.io.IOException

/**
 * A server song's address as the library keeps it: without the login.
 *
 * The row keeps the address with the login taken out; [MusicServerClient.signed] puts it back on
 * only as the player or downloader opens it, and only for an address on the server set up now.
 */
object ServerLogin {

    /** Query fields carrying a login: Subsonic's user, token, salt and password. */
    private val LOGIN_FIELDS = setOf("u", "t", "s", "p", "apikey", "api_key")

    fun strip(url: String): String = without(url, LOGIN_FIELDS)

    fun isSigned(url: String): Boolean = fields(url).any { it.substringBefore('=').lowercase() in LOGIN_FIELDS }

    internal fun without(url: String, names: Set<String>): String {
        val q = url.indexOf('?')
        if (q < 0) return url
        val kept = fields(url).filter { it.substringBefore('=').lowercase() !in names }
        return if (kept.isEmpty()) url.substring(0, q) else url.substring(0, q) + "?" + kept.joinToString("&")
    }

    internal fun appended(url: String, query: String): String =
        if (query.isEmpty()) url else url + (if ('?' in url) "&" else "?") + query

    private fun fields(url: String): List<String> {
        val q = url.indexOf('?')
        if (q < 0) return emptyList()
        return url.substring(q + 1).split('&').filter { it.isNotEmpty() }
    }

    /** Refuses to follow an https-to-http redirect that still carries the server login. */
    val noPlainRedirectWithLogin: Interceptor = Interceptor { chain ->
        val now = chain.request().url
        val first = chain.call().request().url
        if (first.isHttps && !now.isHttps && isSigned(now.toString())) {
            throw IOException("refused a redirect to plain http that carries the server login")
        }
        chain.proceed(chain.request())
    }
}
