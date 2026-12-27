package com.musictv.core.yt

import android.net.Uri
import java.net.Inet6Address
import java.net.InetAddress
import java.net.HttpURLConnection
import java.net.URL

/**
 * Prueba de diagnóstico (solo se usa cuando un formato de YouTube da 403 en la tele).
 * Pide el MISMO link de 3 maneras y mira si la IP del link y la red de la tele son de la misma familia
 * (IPv4/IPv6) y si el link ya caducó. No baja audio: lee 1 byte y cierra.
 * Siempre se llama fuera del hilo principal.
 */
object StreamProbe {

    private const val TIMEOUT_MS = 6_000

    fun run(c: YoutubeSource.Candidate): String {
        val parts = ArrayList<String>()
        try {
            val uri = Uri.parse(c.url)
            val ip = uri.getQueryParameter("ip") ?: ""
            val ipFam = when {
                ip.isEmpty() -> "?"
                ip.contains(':') -> "v6"
                else -> "v4"
            }
            val expire = uri.getQueryParameter("expire")?.toLongOrNull()
            val left = if (expire != null) (expire - System.currentTimeMillis() / 1000L).toString() + "s" else "?"
            val client = uri.getQueryParameter("c") ?: "?"
            parts.add("ip=$ipFam c=$client exp=$left")

            val host = uri.host ?: ""
            val fam = try {
                val all = InetAddress.getAllByName(host)
                val has4 = all.any { it !is Inet6Address }
                val has6 = all.any { it is Inet6Address }
                (if (has4) "v4" else "") + (if (has4 && has6) "+" else "") + (if (has6) "v6" else "")
            } catch (e: Throwable) {
                "dns?"
            }
            parts.add("dns=$fam")
        } catch (e: Throwable) {
            parts.add("url?")
        }
        parts.add("rango=" + code(c, range = true, referer = false))
        parts.add("sinrango=" + code(c, range = false, referer = false))
        parts.add("conRef=" + code(c, range = true, referer = true))
        return parts.joinToString(" ")
    }

    private fun code(c: YoutubeSource.Candidate, range: Boolean, referer: Boolean): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(c.url).openConnection() as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", c.userAgent)
            if (range) conn.setRequestProperty("Range", "bytes=0-1023")
            if (referer) {
                conn.setRequestProperty("Origin", "https://www.youtube.com")
                conn.setRequestProperty("Referer", "https://www.youtube.com/")
            }
            val code = conn.responseCode
            code.toString()
        } catch (e: Throwable) {
            e.javaClass.simpleName.take(14)
        } finally {
            try { conn?.disconnect() } catch (e: Throwable) { /* nada */ }
        }
    }
}
