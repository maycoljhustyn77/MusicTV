package com.musictv.core.lyrics

import com.musictv.core.yt.YoutubeSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Busca la letra de una canción en varias fuentes y va entregando la mejor que haya, de mejor a peor nivel:
 *   word  = palabra por palabra  (BetterLyrics TTML, QQ vía BetterLyrics, Unison, LiriQo, LyricsPlus)
 *   line  = línea por línea      (LrcLib, Unison, KuGou, LiriQo, LyricsPlus...)
 *   plain = sin tiempos          (LrcLib, Unison, LiriQo, subtítulos de YouTube)
 * Es PROGRESIVA: en cuanto llega una letra con tiempos se entrega (`onUpdate`), y si luego llega una mejor
 * (palabra por palabra) se entrega otra vez. Cada fuente tiene su tope de tiempo; si una falla se sigue sin romper nada.
 * Basado en el LyricsSource del celular (hito 9) + LiriQo y LyricsPlus.
 * Todo hace red: llamarlo fuera del hilo principal.
 */
object LyricsSource {

    class Word(val t: Double, val d: Double, var text: String)

    class Line(
        val t: Double,
        val text: String,
        val words: List<Word>? = null,
        val bgText: String? = null,
        val bgWords: List<Word>? = null,
        /** Quién canta: "v1", "v2", "v1000" (TTML/Apple), "M"/"F"/"D" (LRC). null = no se sabe. */
        val agent: String? = null,
        /** true = esta línea entera es de voces de fondo (solo cuando la letra del celular la manda así). */
        val bg: Boolean = false
    )

    class Credit(val text: String, val url: String, val submitterName: String?, val submitterUrl: String?)

    class Result(
        val level: String,
        val source: String,
        val lines: List<Line>,
        val plain: String,
        val credit: Credit? = null,
        /** Proveedor real cuando `source` es un agregador (LiriQo: "netease", "apple_music_liriqo"...; LyricsPlus: "Apple"...). */
        val provider: String? = null
    )

    /** Qué canción se busca. `clientId` = identificador estable de ESTA instalación (LiriQo lo pide). */
    class Query(
        val title: String,
        val artist: String,
        val album: String,
        val durationSec: Double,
        val videoId: String?,
        val clientId: String,
        /** Si viene, se consulta SOLO esa fuente (nombre oficial o parecido). */
        val only: String? = null
    )

    /** Se pone desde el núcleo con la versión real de la app. Debe ser veraz (lo exige LiriQo). */
    @Volatile
    var userAgent: String = "MusicTV/0.5 (Android TV)"

    const val BETTER = "BetterLyrics"
    const val QQ = "QQ Music"
    const val UNISON = "Unison"
    const val LIRIQO = "LiriQo"
    const val LYRICSPLUS = "LyricsPlus"
    const val LRCLIB = "LrcLib"
    const val KUGOU = "KuGou"
    const val YOUTUBE = "YouTube"

    /** Orden de preferencia entre fuentes del MISMO nivel (la primera gana). */
    private val WORD_ORDER = listOf(BETTER, QQ, UNISON, LIRIQO, LYRICSPLUS)
    private val LINE_ORDER = listOf(LRCLIB, UNISON, BETTER, QQ, LIRIQO, KUGOU, LYRICSPLUS)
    private val PLAIN_ORDER = listOf(LRCLIB, UNISON, BETTER, QQ, LIRIQO, LYRICSPLUS, YOUTUBE)

    private const val CONNECT_MS = 4_000
    private const val READ_MS = 6_000
    private const val PHASE_MS = 8_000L
    private const val GRACE_MS = 800L // tras la primera "palabra por palabra", se espera un poco por una fuente de más prioridad
    private const val MAX_BODY = 3 * 1024 * 1024
    private const val BL = "https://api.betterlyrics.org"
    private const val BL_CREDIT_URL = "https://better-lyrics.boidu.dev"
    private const val LIRIQO_URL = "https://api.liriqo-alfarrizi.my.id/v1/lyrics"
    private const val LIRIQO_PAGE = "https://github.com/AlFarrizi-Studio/LiriQo"
    private val LYRICSPLUS_MIRRORS = listOf(
        "https://lyricsplus.binimum.org",
        "https://lyricsplus.atomix.one",
        "https://lyricsplus-seven.vercel.app",
        "https://lyricsplus.prjktla.workers.dev",
        "https://lyrics-plus-backend.vercel.app"
    )
    private const val LYRICSPLUS_MAX_MIRRORS = 2 // si uno cae se prueba otro, pero sin martillar a todos
    private const val LYRICSPLUS_SOURCES = "apple,lyricsplus,musixmatch,spotify,musixmatch-word"

    private val pool: ExecutorService by lazy {
        Executors.newCachedThreadPool { r ->
            Thread(r, "tv-lyrics").apply { isDaemon = true }
        }
    }

    fun rank(level: String): Int = when (level) {
        "word" -> 3
        "line" -> 2
        "plain" -> 1
        else -> 0
    }

    private fun order(level: String): List<String> = when (level) {
        "word" -> WORD_ORDER
        "line" -> LINE_ORDER
        else -> PLAIN_ORDER
    }

    /** true si `a` es mejor que `b`: más nivel, o igual nivel y fuente de más prioridad. */
    private fun better(a: Result, b: Result?): Boolean {
        if (b == null) return true
        if (rank(a.level) != rank(b.level)) return rank(a.level) > rank(b.level)
        val o = order(a.level)
        val ia = o.indexOf(a.source).let { if (it < 0) 99 else it }
        val ib = o.indexOf(b.source).let { if (it < 0) 99 else it }
        return ia < ib
    }

    // ---------- Punto de entrada ----------

    /**
     * Busca la letra. Llama `onUpdate` cada vez que aparece una mejor (nivel más alto) y devuelve la mejor final, o null.
     * Orden: 1) BetterLyrics, QQ, Unison, LiriQo y LrcLib a la vez (la primera con palabra por palabra gana, con un pequeño
     * margen para fuentes de más prioridad); 2) si no hubo palabra por palabra: LyricsPlus (y KuGou si no hay ni línea);
     * 3) si no hay nada: subtítulos de YouTube.
     */
    fun find(q: Query, onUpdate: (Result) -> Unit): Result? {
        val only = q.only
        if (only != null) {
            val name = canonicalSource(only) ?: return null
            val r = await(submit { runSource(name, q) }, System.currentTimeMillis() + PHASE_MS)
            if (r != null) onUpdate(r)
            return r
        }

        val done = LinkedBlockingQueue<Pair<String, Result?>>()
        val futures = ArrayList<Future<*>>()
        val got = HashMap<String, Result>()
        var published: Result? = null

        fun launch(name: String) {
            futures.add(pool.submit(Runnable {
                val r = try { runSource(name, q) } catch (e: Throwable) { null }
                done.put(Pair(name, r))
            }))
        }

        fun best(): Result? {
            var b: Result? = null
            for (r in got.values) if (better(r, b)) b = r
            return b
        }

        fun publish(allowPlain: Boolean) {
            val b = best() ?: return
            if (b.level == "plain" && !allowPlain) return
            if (published == null || rank(b.level) > rank(published!!.level)) {
                published = b
                onUpdate(b)
            }
        }

        fun bestWord(): Result? {
            var b: Result? = null
            for (r in got.values) if (r.level == "word" && better(r, b)) b = r
            return b
        }

        /** Espera a que terminen `pending` (o llegue el tope). Devuelve true si ya hay palabra por palabra decidida. */
        fun collect(pending: MutableSet<String>, endAt: Long): Boolean {
            var wordSeenAt = 0L
            while (pending.isNotEmpty()) {
                val now = System.currentTimeMillis()
                if (now >= endAt) break
                var waitMs = endAt - now
                if (wordSeenAt > 0L) waitMs = minOf(waitMs, maxOf(1L, wordSeenAt + GRACE_MS - now))
                val x = done.poll(waitMs, TimeUnit.MILLISECONDS)
                if (x == null) {
                    if (wordSeenAt > 0L && System.currentTimeMillis() >= wordSeenAt + GRACE_MS) break
                    continue
                }
                pending.remove(x.first)
                val r = x.second
                if (r != null) got[x.first] = r
                val bw = bestWord()
                if (bw != null) {
                    if (wordSeenAt == 0L) wordSeenAt = System.currentTimeMillis()
                    val bi = WORD_ORDER.indexOf(bw.source)
                    // ¿falta alguna fuente de más prioridad que pueda dar palabra por palabra?
                    val waiting = pending.any { val i = WORD_ORDER.indexOf(it); i in 0 until bi }
                    if (!waiting) break
                    continue // se espera un momento antes de mostrar esta "palabra por palabra" (podría llegar una de más prioridad)
                }
                publish(false)
            }
            return bestWord() != null
        }

        try {
        // Fase A: las cinco fuentes más ricas, a la vez
        val phaseA = mutableSetOf(BETTER, QQ, UNISON, LIRIQO, LRCLIB)
        for (n in phaseA.toList()) launch(n)
        val endA = System.currentTimeMillis() + PHASE_MS
        if (collect(phaseA, endA)) {
            for (f in futures) f.cancel(true)
            publish(false)
            return best()
        }
        publish(false)

        // Fase B: sin palabra por palabra todavía -> LyricsPlus; y KuGou si ni siquiera hay línea
        val phaseB = mutableSetOf(LYRICSPLUS)
        if (best()?.level != "line") phaseB.add(KUGOU)
        for (n in phaseB.toList()) launch(n)
        collect(phaseB, System.currentTimeMillis() + PHASE_MS)
        for (f in futures) f.cancel(true)
        publish(false)

        // Fase C: subtítulos de YouTube, solo si no hay NADA
        if (best() == null && q.videoId != null) {
            val phaseC = mutableSetOf(YOUTUBE)
            launch(YOUTUBE)
            collect(phaseC, System.currentTimeMillis() + PHASE_MS)
        }
        publish(true)
        return best()
        } catch (e: InterruptedException) {
            // el núcleo canceló la búsqueda (cambió de canción): se sueltan las peticiones pendientes
            for (f in futures) f.cancel(true)
            Thread.currentThread().interrupt()
            return null
        }
    }

    /** Todas las fuentes, para `options` (el orden aquí solo decide el desempate final). */
    private val ALL_SOURCES = listOf(BETTER, QQ, UNISON, LIRIQO, LYRICSPLUS, LRCLIB, KUGOU, YOUTUBE)

    /**
     * Consulta TODAS las fuentes a la vez (sin la lógica de "gana la primera") y devuelve solo las que traen letra:
     * palabra por palabra primero, luego línea, luego sin tiempos; dentro de cada nivel, por la prioridad normal.
     * Espera como mucho `PHASE_MS` por todas juntas. Si se interrumpe el hilo, suelta las peticiones y devuelve vacío.
     */
    fun options(q: Query): List<Result> {
        val futures = ALL_SOURCES.map { name -> name to submit { runSource(name, q) } }
        val endAt = System.currentTimeMillis() + PHASE_MS
        val out = ArrayList<Result>()
        try {
            for ((_, f) in futures) {
                val r = await(f, endAt) ?: continue
                if (rank(r.level) > 0 && (r.lines.isNotEmpty() || r.plain.isNotBlank())) out.add(r)
            }
        } catch (e: InterruptedException) {
            for ((_, f) in futures) f.cancel(true)
            Thread.currentThread().interrupt()
            return emptyList()
        }
        for ((_, f) in futures) f.cancel(true) // las que tardaron de más
        return out.sortedWith(
            compareByDescending<Result> { rank(it.level) }
                .thenBy { r -> order(r.level).indexOf(r.source).let { if (it < 0) 99 else it } }
        )
    }

    /** Identificador estable y sin símbolos de una fuente ("QQ Music" -> "qqmusic"). */
    fun sourceKey(source: String): String = source.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun runSource(name: String, q: Query): Result? {
        val t = q.title.trim()
        val a = q.artist.trim()
        val al = q.album.trim()
        return when (name) {
            BETTER -> betterTtml(t, a, al, q.durationSec, q.videoId)
            QQ -> qq(t, a, al, q.durationSec)
            UNISON -> unison(t, a, q.durationSec, q.videoId)
            LRCLIB -> lrclib(t, a, al, q.durationSec)
            KUGOU -> kugou(t, a, al, q.durationSec)
            LIRIQO -> liriqo(t, a, q.durationSec, q.videoId, q.clientId)
            LYRICSPLUS -> lyricsPlus(t, a, al, q.durationSec)
            YOUTUBE -> if (q.videoId == null) null else youtubeSubs(q.videoId)
            else -> null
        }
    }

    /** Nombre oficial de una fuente a partir de lo que se escriba (sin importar mayúsculas ni espacios), o null. */
    fun canonicalSource(name: String): String? {
        return when (name.lowercase().replace(Regex("[^a-z]"), "")) {
            "betterlyrics" -> BETTER
            "qqmusic", "qq" -> QQ
            "unison" -> UNISON
            "lrclib" -> LRCLIB
            "kugou" -> KUGOU
            "youtube" -> YOUTUBE
            "liriqo" -> LIRIQO
            "lyricsplus", "lyricplus" -> LYRICSPLUS
            else -> null
        }
    }

    private fun submit(task: () -> Result?): Future<Result?> = pool.submit(Callable<Result?> {
        try {
            task()
        } catch (e: Throwable) {
            null // una fuente rota (HTML en vez de JSON, red caída...) no rompe a las demás
        }
    })

    /** Espera el resultado hasta `endAt` (hora absoluta); null si falla o tarda de más. */
    private fun await(f: Future<Result?>, endAt: Long): Result? {
        return try {
            f.get(maxOf(endAt - System.currentTimeMillis(), 1L), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: Exception) {
            f.cancel(true)
            null
        }
    }

    // ---------- Red ----------

    class Http(val code: Int, val body: String, val retryAfterSec: Int = 0)

    /** Cambia solo en pruebas: (url, headers) -> respuesta, o null si no hubo conexión. */
    @Volatile
    var transport: (String, Map<String, String>) -> Http? = { url, h -> realGet(url, h) }

    /** Servidores que pidieron esperar (HTTP 429 / 503): hasta cuándo no se les vuelve a preguntar. */
    private val blockedUntil = ConcurrentHashMap<String, Long>()

    fun clearBlocks() = blockedUntil.clear()

    private fun q(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): Http? {
        val host = try { URL(url).host } catch (e: Exception) { return null }
        val until = blockedUntil[host]
        if (until != null && System.currentTimeMillis() < until) return Http(429, "") // todavía en espera: no se pregunta
        val r = transport(url, headers) ?: return null
        if (r.code == 429) {
            val wait = (if (r.retryAfterSec > 0) r.retryAfterSec else 60).coerceIn(5, 600)
            blockedUntil[host] = System.currentTimeMillis() + wait * 1000L
        } else if (r.code == 503 && host.contains("liriqo")) {
            blockedUntil[host] = System.currentTimeMillis() + 30_000L // LiriQo pide espera con 503
        }
        return r
    }

    private fun realGet(url: String, headers: Map<String, String>): Http? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = CONNECT_MS
            c.readTimeout = READ_MS
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", userAgent)
            c.setRequestProperty("Accept", "application/json, text/plain, */*")
            for ((k, v) in headers) c.setRequestProperty(k, v)
            val code = c.responseCode
            if (code !in 200..299) {
                val ra = c.getHeaderField("Retry-After")?.trim()?.toIntOrNull() ?: 0
                return Http(code, "", ra) // el cuerpo de un error no sirve para nada
            }
            val body = c.inputStream.use { readCapped(it, System.currentTimeMillis() + PHASE_MS) }
            return Http(code, body)
        } catch (e: IOException) {
            return null
        } finally {
            c.disconnect()
        }
    }

    private fun readCapped(input: InputStream, deadline: Long): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            if (System.currentTimeMillis() > deadline) throw IOException("la respuesta tardó demasiado")
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BODY) throw IOException("respuesta demasiado grande")
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun obj(body: String): JSONObject? = try { JSONObject(body) } catch (e: JSONException) { null }

    private fun arr(body: String): JSONArray? = try { JSONArray(body) } catch (e: JSONException) { null }

    private fun str(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key, "")

    private fun rounded(d: Double): Double = Math.round(d * 1000.0) / 1000.0

    private fun plainOf(lines: List<Line>): String = lines.filter { !it.bg }.joinToString("\n") { it.text }

    private fun betterParams(title: String, artist: String, album: String, dur: Double): String {
        val sb = StringBuilder("s=${q(title)}")
        if (artist.isNotBlank()) sb.append("&a=${q(artist)}")
        if (album.isNotBlank()) sb.append("&al=${q(album)}")
        if (dur >= 1.0) sb.append("&d=${Math.round(dur)}")
        return sb.toString()
    }

    private fun betterCredit() = Credit("Lyrics via Better Lyrics", BL_CREDIT_URL, null, null)

    // ---------- Fuentes ----------

    /** BetterLyrics: TTML con tiempos por sílaba/palabra. Sin llave solo responde lo que ya tiene guardado. */
    private fun betterTtml(title: String, artist: String, album: String, dur: Double, videoId: String?): Result? {
        var url = "$BL/getLyrics?" + betterParams(title, artist, album, dur)
        if (videoId != null) url += "&v=$videoId"
        val r = httpGet(url) ?: return null
        if (r.code != 200) return null // 401 (no está guardada), 404, 429, 503: se sigue con otra fuente
        val ttml = str(obj(r.body) ?: return null, "ttml")
        val lines = parseTtml(ttml)
        if (lines.isEmpty()) return null
        val level = if (lines.any { !it.words.isNullOrEmpty() }) "word" else "line"
        return Result(level, "BetterLyrics", lines, plainOf(lines), betterCredit())
    }

    /** QQ Music a través de BetterLyrics: QRC, palabra por palabra. */
    private fun qq(title: String, artist: String, album: String, dur: Double): Result? {
        val r = httpGet("$BL/qq/getLyrics?" + betterParams(title, artist, album, dur)) ?: return null
        if (r.code != 200) return null
        val lines = parseQrc(str(obj(r.body) ?: return null, "lyrics"))
        if (lines.isEmpty()) return null
        val level = if (lines.any { !it.words.isNullOrEmpty() }) "word" else "line"
        return Result(level, "QQ Music", lines, plainOf(lines), betterCredit())
    }

    /** KuGou a través de BetterLyrics: texto tipo LRC, línea por línea. */
    private fun kugou(title: String, artist: String, album: String, dur: Double): Result? {
        val r = httpGet("$BL/kugou/getLyrics?" + betterParams(title, artist, album, dur)) ?: return null
        if (r.code != 200) return null
        val lines = parseLrc(str(obj(r.body) ?: return null, "lyrics"))
        if (lines.isEmpty()) return null
        return Result("line", "KuGou", lines, plainOf(lines), betterCredit())
    }

    /** Unison: letras sincronizadas de la comunidad. Exige mostrar el crédito (va en `credit`). */
    private fun unison(title: String, artist: String, dur: Double, videoId: String?): Result? {
        var r: Http? = null
        if (videoId != null) {
            r = httpGet("https://unison.betterlyrics.org/lyrics?v=$videoId")
            if (r == null || r.code != 200) r = null
        }
        if (r == null && artist.isNotBlank()) {
            var url = "https://unison.betterlyrics.org/lyrics?song=${q(title)}&artist=${q(artist)}"
            if (dur >= 1.0) url += "&duration=${Math.round(dur)}"
            r = httpGet(url)
            if (r == null || r.code != 200) r = null
        }
        if (r == null) return null

        val root = obj(r.body) ?: return null
        if (!root.optBoolean("success", false)) return null
        val data = root.optJSONObject("data") ?: return null
        val lyrics = str(data, "lyrics")
        if (lyrics.isBlank()) return null

        val vid = str(data, "videoId").ifBlank { videoId ?: "" }
        val sub = data.optJSONObject("submitter")
        val keyId = if (sub != null) str(sub, "keyId") else ""
        val name = if (sub != null) str(sub, "displayName") else ""
        val credit = Credit(
            "Lyrics from Unison",
            if (vid.isNotBlank()) "https://unison.betterlyrics.org/song/$vid" else "https://unison.betterlyrics.org",
            name.ifBlank { null },
            if (keyId.isNotBlank()) "https://unison.betterlyrics.org/curator/$keyId" else null
        )

        val declared = str(data, "format").lowercase()
        val format = when {
            declared == "ttml" || declared == "lrc" || declared == "plain" -> declared
            lyrics.contains("<tt") -> "ttml"
            LRC_TAG.containsMatchIn(lyrics) -> "lrc"
            else -> "plain"
        }
        return when (format) {
            "ttml" -> {
                val lines = parseTtml(lyrics)
                if (lines.isEmpty()) null
                else Result(
                    if (lines.any { !it.words.isNullOrEmpty() }) "word" else "line",
                    "Unison", lines, plainOf(lines), credit
                )
            }
            "lrc" -> {
                val lines = parseLrc(lyrics)
                if (lines.isEmpty()) null else Result("line", "Unison", lines, plainOf(lines), credit)
            }
            "plain" -> Result("plain", "Unison", emptyList(), lyrics.trim(), credit)
            else -> null
        }
    }

    /** LrcLib: primero la coincidencia exacta (con duración), luego la búsqueda. */
    private fun lrclib(title: String, artist: String, album: String, dur: Double): Result? {
        val base = "https://lrclib.net/api"
        var pick: JSONObject? = null

        if (artist.isNotBlank()) {
            val sb = StringBuilder("$base/get?track_name=${q(title)}&artist_name=${q(artist)}")
            if (album.isNotBlank()) sb.append("&album_name=${q(album)}")
            if (dur >= 1.0) sb.append("&duration=${Math.round(dur)}")
            val r = httpGet(sb.toString())
            if (r != null && r.code == 200) pick = obj(r.body)
        }
        if (pick == null || !hasLyrics(pick)) {
            val url = if (artist.isNotBlank()) {
                "$base/search?track_name=${q(title)}&artist_name=${q(artist)}"
            } else {
                "$base/search?q=${q(title)}"
            }
            val r = httpGet(url)
            val list = if (r != null && r.code == 200) arr(r.body) else null
            pick = if (list != null) chooseFromSearch(list, dur) else null
        }
        if (pick == null) return null

        val synced = str(pick, "syncedLyrics")
        if (synced.isNotBlank()) {
            val lines = parseLrc(synced)
            if (lines.isNotEmpty()) return Result("line", "LrcLib", lines, plainOf(lines))
        }
        val plain = str(pick, "plainLyrics")
        if (plain.isNotBlank()) return Result("plain", "LrcLib", emptyList(), plain.trim())
        return null
    }

    private fun hasLyrics(o: JSONObject): Boolean =
        !o.optBoolean("instrumental", false) && (str(o, "syncedLyrics").isNotBlank() || str(o, "plainLyrics").isNotBlank())

    /** De los resultados de búsqueda elige uno con letra y duración parecida (para no devolver otra canción). */
    private fun chooseFromSearch(arr: JSONArray, dur: Double): JSONObject? {
        var best: JSONObject? = null
        var bestScore = Double.MAX_VALUE
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!hasLyrics(o)) continue
            val d = o.optDouble("duration", 0.0)
            val diff = if (dur >= 1.0 && d > 0.0) Math.abs(d - dur) else 0.0
            if (dur >= 1.0 && d > 0.0 && diff > 5.0) continue
            // con tiempos primero, y de esos el de duración más cercana
            val score = diff + if (str(o, "syncedLyrics").isNotBlank()) 0.0 else 1000.0
            if (score < bestScore) {
                bestScore = score
                best = o
            }
        }
        return best
    }

    /** Subtítulos de YouTube convertidos a texto (sin tiempos). Solo si la canción es de YouTube. */
    private fun youtubeSubs(videoId: String): Result? {
        val tracks = YoutubeSource.subtitleTracks(videoId)
        if (tracks.isEmpty()) return null
        val track = tracks.firstOrNull { !it.auto } ?: tracks.first()
        val r = httpGet(track.url) ?: return null
        if (r.code != 200) return null
        val head = r.body.trimStart('\uFEFF', ' ', '\n', '\r').take(15).lowercase()
        if (head.startsWith("<!doctype") || head.startsWith("<html")) return null
        val lines = subtitlesToLines(r.body)
        if (lines.size < 4) return null
        return Result("plain", "YouTube", emptyList(), lines.joinToString("\n"))
    }

    /**
     * LiriQo: agregador (Apple Music, Unison, NetEase, PetitLyrics, KuGou, Kuwo, Migu, QQ, LrcLib, YouTube Music).
     * UNA sola petición por canción (sus condiciones piden no repetir ni hacer peticiones paralelas iguales), con
     * `User-Agent` veraz y `X-Client-ID` estable. Si responde 429 se respeta `Retry-After` (ver httpGet).
     * De los candidatos que trae se elige el de mejor nivel (palabra > línea > sin tiempos); a igualdad, el `primary`.
     */
    private fun liriqo(title: String, artist: String, dur: Double, videoId: String?, clientId: String): Result? {
        val url = if (videoId != null) {
            var u = "$LIRIQO_URL?v=${q(videoId)}"
            if (dur >= 1.0) u += "&duration=${Math.round(dur)}"
            u
        } else {
            if (title.isBlank()) return null
            var u = "$LIRIQO_URL?title=${q(title)}"
            if (artist.isNotBlank()) u += "&artist=${q(artist)}"
            if (dur >= 1.0) u += "&duration=${Math.round(dur)}"
            u
        }
        val r = httpGet(url, mapOf("X-Client-ID" to clientId, "User-Agent" to userAgent)) ?: return null
        if (r.code != 200) return null
        val root = obj(r.body) ?: return null

        val cands = ArrayList<JSONObject>()
        val prim = root.opt("primary")
        val tracks = root.optJSONArray("tracks")
        if (prim is JSONObject) {
            cands.add(prim)
        } else if (prim is String && tracks != null) {
            for (i in 0 until tracks.length()) {
                val o = tracks.optJSONObject(i) ?: continue
                if (str(o, "provider") == prim) cands.add(o)
            }
        }
        if (tracks != null) for (i in 0 until tracks.length()) tracks.optJSONObject(i)?.let { cands.add(it) }

        var best: Result? = null
        for (c in cands) {
            val res = liriqoTrack(c, root) ?: continue
            if (best == null || rank(res.level) > rank(best.level)) best = res // a igualdad gana el primero (primary)
        }
        return best
    }

    private fun liriqoTrack(o: JSONObject, root: JSONObject): Result? {
        val provider = str(o, "provider").ifBlank { str(o, "upstreamProvider") }
        val sync = str(o, "syncLevel").lowercase()
        val timed = o.optJSONArray("timed")
        val fallback = o.optJSONObject("words") ?: root.optJSONObject("words")
        val lines = ArrayList<Line>()
        if (timed != null) {
            for (i in 0 until timed.length()) {
                val l = timed.optJSONObject(i) ?: continue
                val text = tidy(str(l, "text"))
                if (text.isEmpty()) continue
                val start = l.optDouble("start", Double.NaN)
                if (start.isNaN() || start < 0.0) continue
                var wa = l.optJSONArray("words")
                if ((wa == null || wa.length() == 0) && fallback != null) wa = fallback.optJSONArray(str(l, "id"))
                var words: List<Word>? = null
                if (wa != null && wa.length() > 0 && (sync == "word" || sync == "syllable" || sync.isEmpty())) {
                    val ws = ArrayList<Word>()
                    for (k in 0 until wa.length()) {
                        val w = wa.optJSONObject(k) ?: continue
                        val ws0 = w.optDouble("start", Double.NaN)
                        if (ws0.isNaN()) continue
                        val we = w.optDouble("end", ws0)
                        val txt = str(w, "text")
                        if (txt.isEmpty()) continue
                        ws.add(Word(ws0 / 1000.0, maxOf(0.0, we - ws0) / 1000.0, txt))
                    }
                    if (ws.isNotEmpty()) words = fixWordSpacing(text, ws)
                }
                lines.add(Line(start / 1000.0, text, words))
            }
        }
        lines.sortBy { it.t }
        val credit = Credit(
            "Lyrics via LiriQo" + if (provider.isNotBlank()) " ($provider)" else "",
            LIRIQO_PAGE, null, null
        )
        if (lines.isNotEmpty()) {
            val level = if (lines.any { !it.words.isNullOrEmpty() }) "word" else "line"
            return Result(level, LIRIQO, lines, plainOf(lines), credit, provider.ifBlank { null })
        }
        val plain = str(o, "plain").trim()
        if (plain.isNotEmpty()) return Result("plain", LIRIQO, emptyList(), plain, credit, provider.ifBlank { null })
        return null
    }

    /**
     * LyricsPlus (agregador: Apple, Musixmatch, Spotify...). `GET /v2/lyrics/get`; respuesta `type` = "Word" (cada línea trae
     * `syllabus` con tiempos) o "Line"; tiempos en milisegundos. No exige llave. Va de las últimas: no dice nada de condiciones.
     * Hay varios espejos: se prueba el siguiente solo si uno no responde o da error 5xx.
     */
    private fun lyricsPlus(title: String, artist: String, album: String, dur: Double): Result? {
        if (title.isBlank() || artist.isBlank()) return null
        val sb = StringBuilder("/v2/lyrics/get?title=${q(title)}&artist=${q(artist)}")
        if (album.isNotBlank()) sb.append("&album=${q(album)}")
        if (dur >= 1.0) sb.append("&duration=${Math.round(dur)}")
        sb.append("&source=${q(LYRICSPLUS_SOURCES)}")
        var tried = 0
        for (base in LYRICSPLUS_MIRRORS) {
            if (tried >= LYRICSPLUS_MAX_MIRRORS) break
            tried++
            val r = httpGet(base + sb.toString())
            if (r == null || r.code >= 500) continue // este espejo no sirve: el siguiente
            if (r.code != 200) return null // 404 y compañía: esa canción no está
            return parseLyricsPlus(r.body)
        }
        return null
    }

    fun parseLyricsPlus(body: String): Result? {
        val root = obj(body) ?: return null
        val arr = root.optJSONArray("lyrics") ?: return null
        val lines = ArrayList<Line>()
        for (i in 0 until arr.length()) {
            val l = arr.optJSONObject(i) ?: continue
            val time = l.optDouble("time", Double.NaN)
            if (time.isNaN() || time < 0.0) continue
            val syl = l.optJSONArray("syllabus")
            var words: List<Word>? = null
            if (syl != null && syl.length() > 0) {
                val ws = ArrayList<Word>()
                for (k in 0 until syl.length()) {
                    val w = syl.optJSONObject(k) ?: continue
                    val wt = w.optDouble("time", Double.NaN)
                    if (wt.isNaN()) continue
                    val txt = str(w, "text")
                    if (txt.isEmpty()) continue
                    ws.add(Word(wt / 1000.0, maxOf(0.0, w.optDouble("duration", 0.0)) / 1000.0, txt))
                }
                if (ws.isNotEmpty()) words = ws
            }
            var text = tidy(str(l, "text"))
            if (text.isEmpty() && words != null) text = tidy(words.joinToString("") { it.text })
            if (text.isEmpty()) continue
            lines.add(Line(time / 1000.0, text, if (words == null) null else fixWordSpacing(text, words)))
        }
        if (lines.isEmpty()) return null
        lines.sortBy { it.t }
        val meta = root.optJSONObject("metadata")
        val provider = if (meta != null) str(meta, "source") else ""
        val level = if (lines.any { !it.words.isNullOrEmpty() }) "word" else "line"
        val credit = Credit("Lyrics via LyricsPlus" + if (provider.isNotBlank()) " ($provider)" else "", "https://github.com/binimum/am-lyrics", null, null)
        return Result(level, LYRICSPLUS, lines, plainOf(lines), credit, provider.ifBlank { null })
    }

    /**
     * Si al juntar las palabras no sale el texto de la línea (porque vinieron sin espacios, p. ej. sílabas),
     * se reconstruyen los espacios mirando el texto de la línea. Si no se puede alinear, se dejan como vinieron.
     */
    fun fixWordSpacing(lineText: String, words: List<Word>): List<Word> {
        val joined = tidy(words.joinToString("") { it.text })
        if (joined == tidy(lineText)) return words
        val out = ArrayList<Word>()
        var pos = 0
        val text = tidy(lineText)
        for (w in words) {
            val t = w.text.trim()
            if (t.isEmpty()) { out.add(Word(w.t, w.d, w.text)); continue }
            val idx = text.indexOf(t, pos)
            if (idx < 0) return words // no se pudo alinear
            pos = idx + t.length
            val space = pos < text.length && text[pos] == ' '
            if (space) pos++
            out.add(Word(w.t, w.d, if (space) "$t " else t))
        }
        return out
    }

    // ---------- Parsers ----------

    private val LRC_TAG = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
    private val LRC_WORD_TAG = Regex("<\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?>")

    /** LRC: `[mm:ss.xx]texto` (acepta varias marcas por línea). Las líneas vacías se descartan. */
    fun parseLrc(text: String): List<Line> {
        val out = ArrayList<Line>()
        for (raw in text.split('\n')) {
            val line = raw.trim().trimStart('\uFEFF')
            if (line.isEmpty()) continue
            val times = ArrayList<Double>()
            var pos = 0
            while (true) {
                val m = LRC_TAG.find(line, pos)
                if (m == null || m.range.first != pos) break
                val min = m.groupValues[1].toDouble()
                val sec = m.groupValues[2].toDouble()
                val fracDigits = m.groupValues[3]
                val frac = if (fracDigits.isEmpty()) 0.0 else fracDigits.toDouble() / Math.pow(10.0, fracDigits.length.toDouble())
                times.add(min * 60.0 + sec + frac)
                pos = m.range.last + 1
            }
            if (times.isEmpty()) continue // [ar:...], [ti:...], etc.
            val content = LRC_WORD_TAG.replace(line.substring(pos), "").trim()
            if (content.isEmpty()) continue
            for (t in times) out.add(Line(t, content))
        }
        out.sortBy { it.t }
        return out
    }

    private val ATTR_RE = Regex("([\\w:.-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")
    private val TTML_TOKEN = Regex("<(/?)([A-Za-z_][\\w:.-]*)((?:\"[^\"]*\"|'[^']*'|[^>\"'])*?)(/?)>|([^<]+)")
    private val ENTITY_RE = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos|nbsp);")

    private fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        return ENTITY_RE.replace(s) { m ->
            val g = m.groupValues[1]
            when {
                g == "amp" -> "&"
                g == "lt" -> "<"
                g == "gt" -> ">"
                g == "quot" -> "\""
                g == "apos" -> "'"
                g == "nbsp" -> " "
                g.startsWith("#x") -> codePointString(g.substring(2).toIntOrNull(16)) ?: m.value
                else -> codePointString(g.substring(1).toIntOrNull()) ?: m.value
            }
        }
    }

    private fun codePointString(cp: Int?): String? =
        if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else null

    /** "1:16.656", "00:01:30.500", "12.5", "12.5s", "12500ms" -> segundos. null si no se entiende. */
    private fun parseTime(raw: String?): Double? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty()) return null
        return try {
            when {
                s.endsWith("ms") -> s.dropLast(2).toDouble() / 1000.0
                s.endsWith("s") -> s.dropLast(1).toDouble()
                s.contains(':') -> s.split(':').fold(0.0) { acc, p -> acc * 60.0 + p.toDouble() }
                else -> s.toDouble()
            }
        } catch (e: NumberFormatException) {
            null
        }
    }

    private fun attrs(raw: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (m in ATTR_RE.findAll(raw)) {
            val v = if (m.groups[2] != null) m.groupValues[2] else m.groupValues[3]
            // se guarda sin prefijo (ttm:role -> role) para no depender del espacio de nombres
            map[m.groupValues[1].substringAfter(':')] = decodeEntities(v)
        }
        return map
    }

    private val WS = Regex("\\s+")
    private val BR_RE = Regex("<br\\s*/?>")

    private fun tidy(s: String): String = s.replace(WS, " ").trim()

    private class Sp(val begin: Double?, val end: Double?, val bg: Boolean, val skip: Boolean) {
        val text = StringBuilder()
        var timedChild = false
    }

    /**
     * TTML: cada `<p>` es una línea y cada `<span begin end>` una palabra (o sílaba).
     * `<span ttm:role="x-bg">` son los coros: van aparte en bgText / bgWords.
     * Los espacios entre spans importan: se pegan al final de la palabra anterior.
     */
    fun parseTtml(xml: String): List<Line> {
        val lines = ArrayList<Line>()
        var inP = false
        var pBegin: Double? = null
        var pAgent: String? = null
        var main = ArrayList<Word>()
        var bg = ArrayList<Word>()
        var loose = StringBuilder()
        val stack = ArrayList<Sp>()

        fun target(isBg: Boolean) = if (isBg) bg else main

        for (m in TTML_TOKEN.findAll(xml)) {
            val textTok = m.groups[5]
            if (textTok != null) {
                if (!inP) continue
                val s = decodeEntities(m.groupValues[5])
                if (stack.isNotEmpty()) {
                    val top = stack[stack.size - 1]
                    if (top.skip) {
                        // traducción / romanización: nada
                    } else if (top.timedChild && target(top.bg).isNotEmpty()) {
                        // espacio entre dos palabras dentro de un contenedor (p. ej. el span de los coros):
                        // va al final de la palabra anterior, no se junta todo al final del contenedor
                        target(top.bg).last().text += s
                    } else {
                        top.text.append(s)
                    }
                } else {
                    val last = main.lastOrNull()
                    if (last != null) last.text += s else loose.append(s)
                }
                continue
            }
            val closing = m.groupValues[1] == "/"
            val name = m.groupValues[2].substringAfter(':').lowercase()
            val selfClosing = m.groupValues[4] == "/"
            when (name) {
                "p" -> if (!closing && !selfClosing) {
                    inP = true
                    val pa = attrs(m.groupValues[3])
                    pBegin = parseTime(pa["begin"])
                    pAgent = cleanAgent(pa["agent"])
                    main = ArrayList()
                    bg = ArrayList()
                    loose = StringBuilder()
                    stack.clear()
                } else if (closing && inP) {
                    inP = false
                    val mainText = if (main.isNotEmpty()) main.joinToString("") { it.text } else loose.toString()
                    val text = tidy(mainText)
                    val bgText = tidy(bg.joinToString("") { it.text })
                    val t = pBegin ?: main.firstOrNull()?.t ?: bg.firstOrNull()?.t
                    for (w in main) w.text = w.text.replace(WS, " ")
                    for (w in bg) w.text = w.text.replace(WS, " ")
                    if (t != null && text.isNotEmpty()) {
                        lines.add(
                            Line(
                                t, text,
                                if (main.isEmpty()) null else main.toList(),
                                bgText.ifEmpty { null },
                                if (bg.isEmpty()) null else fixWordSpacing(bgText, bg.toList()),
                                pAgent
                            )
                        )
                    }
                }
                "span" -> if (inP && !closing && !selfClosing) {
                    val a = attrs(m.groupValues[3])
                    val parentBg = stack.lastOrNull()?.bg ?: false
                    val isBg = parentBg || a["role"] == "x-bg"
                    // traducciones y romanización no son la letra: se ignoran (con todo lo que lleven dentro)
                    val role = a["role"]
                    val skip = (stack.lastOrNull()?.skip ?: false) || role == "x-translation" || role == "x-roman"
                    stack.add(Sp(parseTime(a["begin"]), parseTime(a["end"]), isBg, skip))
                } else if (inP && closing && stack.isNotEmpty()) {
                    val sp = stack.removeAt(stack.size - 1)
                    val parent = stack.lastOrNull()
                    val list = target(sp.bg)
                    val txt = sp.text.toString()
                    if (sp.skip) {
                        // nada
                    } else if (sp.begin != null && !sp.timedChild) {
                        val d = if (sp.end != null) maxOf(0.0, sp.end - sp.begin) else 0.0
                        list.add(Word(sp.begin, d, txt))
                        parent?.timedChild = true
                    } else if (txt.isNotEmpty()) {
                        // texto de un span sin tiempo: va al span que lo contiene; si no hay, a la palabra anterior
                        if (parent != null) {
                            parent.text.append(txt)
                        } else {
                            val last = list.lastOrNull()
                            if (last != null) last.text += txt else if (!sp.bg) loose.append(txt)
                        }
                        if (sp.begin != null) parent?.timedChild = true
                    } else if (sp.begin != null) {
                        parent?.timedChild = true
                    }
                }
                "br" -> if (inP) {
                    val last = main.lastOrNull()
                    if (last != null) last.text += " " else loose.append(" ")
                }
            }
        }
        lines.sortBy { it.t }
        return lines
    }

    private val QRC_LINE = Regex("^\\[(\\d+),(\\d+)](.*)$")
    private val QRC_WORD = Regex("\\((\\d+),(\\d+)\\)")
    private val QRC_CREDIT = Regex(
        "(?i)^(lyrics|lyricist|composer|composed|written|produced|arranged|arrangement|words|music|作词|作曲|编曲|制作|词|曲|监制)[^:：]{0,30}[:：]"
    )

    /** QRC (QQ Music): `[inicioMs,duraciónMs]palabra(inicioMs,duraciónMs)...` dentro del atributo LyricContent. */
    fun parseQrc(raw: String): List<Line> {
        val wrapped = Regex("LyricContent=\"([^\"]*)\"").find(raw)
        val body = decodeEntities(if (wrapped != null) wrapped.groupValues[1] else raw)
        val out = ArrayList<Line>()
        var checkingCredits = true
        for (rawLine in body.split('\n')) {
            val line = rawLine.trim()
            val m = QRC_LINE.find(line) ?: continue
            val start = m.groupValues[1].toDouble() / 1000.0
            val rest = m.groupValues[3]
            val words = ArrayList<Word>()
            var prev = 0
            for (w in QRC_WORD.findAll(rest)) {
                val txt = rest.substring(prev, w.range.first)
                prev = w.range.last + 1
                words.add(Word(w.groupValues[1].toDouble() / 1000.0, w.groupValues[2].toDouble() / 1000.0, txt))
            }
            val text = tidy(if (words.isEmpty()) rest else words.joinToString("") { it.text })
            if (text.isEmpty()) continue
            if (checkingCredits) {
                if (out.size < 8 && QRC_CREDIT.containsMatchIn(text)) continue
                checkingCredits = false
            }
            out.add(Line(start, text, if (words.isEmpty()) null else words))
        }
        out.sortBy { it.t }
        return out
    }

    private val SUB_P = Regex("(?s)<p\\b[^>]*>(.*?)</p>")
    private val SUB_TEXT = Regex("(?s)<text\\b[^>]*>(.*?)</text>")
    private val ANY_TAG = Regex("<[^>]*>")
    private val SUB_TAGGED = Regex("^\\[[^\\]]{1,25}]$") // [Music], [Aplausos]...

    /** VTT, SRT, TTML o "transcript" de YouTube -> líneas de texto (sin tiempos, sin repetidos seguidos). */
    fun subtitlesToLines(body: String): List<String> {
        val raw = ArrayList<String>()
        val p = SUB_P.findAll(body).map { it.groupValues[1] }.toList()
        val tx = if (p.isEmpty()) SUB_TEXT.findAll(body).map { it.groupValues[1] }.toList() else p
        if (tx.isNotEmpty()) {
            raw.addAll(tx.map { it.replace(BR_RE, " ") })
        } else {
            // cabecera VTT (WEBVTT, Kind:, Language:...): hasta la primera línea en blanco
            var header = body.trimStart('\uFEFF').startsWith("WEBVTT")
            for (l in body.replace("\r", "").split('\n')) {
                val t = l.trim().trimStart('\uFEFF')
                if (header) {
                    if (t.isEmpty()) header = false
                    continue
                }
                if (t.isEmpty() || t.startsWith("NOTE") || t.startsWith("STYLE")) continue
                if (t.contains("-->")) continue
                if (t.all { it.isDigit() }) continue // número de cada bloque del SRT
                raw.add(t)
            }
        }
        val out = ArrayList<String>()
        for (r in raw) {
            // en transcripts el texto viene escapado dos veces (&amp;#39;)
            val clean = tidy(decodeEntities(decodeEntities(ANY_TAG.replace(r, "")))).trim('♪', '♫', ' ')
            if (clean.isEmpty() || SUB_TAGGED.matches(clean)) continue
            if (out.isNotEmpty() && out[out.size - 1] == clean) continue
            out.add(clean)
        }
        return out
    }

    // ---------- LRC con palabras (formato "enhanced") y letra que manda el celular ----------

    private val LRC_ENH_TAG = Regex("<(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?>")

    /** Quién canta: solo ids cortos y sencillos ("v1", "v2", "v1000", "M", "F", "D"...). Cualquier otra cosa -> null. */
    private val AGENT_RE = Regex("^[A-Za-z0-9_-]{1,16}$")

    fun cleanAgent(raw: String?): String? {
        val a = raw?.trim() ?: return null
        return if (AGENT_RE.matches(a)) a else null
    }

    /** Al principio del texto de una línea de LRC: `v1:`, `v2:`, `M:`, `F:`, `D:` (cantante). */
    private val LRC_AGENT = Regex("^(?:([vV]\\d{1,4})\\s*:|([MFDmfd])\\s*:(?=\\s|<|$))\\s*")

    /** `[bg: ...]` = voces de fondo de la línea anterior. */
    private val LRC_BG = Regex("^\\[bg\\s*:(.*)]$", RegexOption.IGNORE_CASE)

    private fun tagSeconds(m: MatchResult): Double {
        val frac = m.groupValues[3]
        val f = if (frac.isEmpty()) 0.0 else frac.toDouble() / Math.pow(10.0, frac.length.toDouble())
        return m.groupValues[1].toDouble() * 60.0 + m.groupValues[2].toDouble() + f
    }

    /**
     * LRC normal (`[mm:ss.xx]texto`) y también el "enhanced" con palabras: `[mm:ss.xx]<mm:ss.xx>hola <mm:ss.xx>mundo`.
     * Si una línea trae marcas `<..>` sale con `words`; si no, es línea normal.
     */
    fun parseLrcEnhanced(text: String): List<Line> {
        val out = ArrayList<Line>()

        /** Texto con marcas `<mm:ss.xx>` -> palabras (la duración llega hasta la marca siguiente; la última se completa luego). */
        fun wordsOf(rest: String): List<Word> {
            val tags = LRC_ENH_TAG.findAll(rest).toList()
            val ws = ArrayList<Word>()
            for ((i, tg) in tags.withIndex()) {
                val end = if (i + 1 < tags.size) tags[i + 1].range.first else rest.length
                val txt = rest.substring(tg.range.last + 1, end)
                if (txt.isEmpty()) continue
                val start = tagSeconds(tg)
                val d = if (i + 1 < tags.size) maxOf(0.0, tagSeconds(tags[i + 1]) - start) else 0.0
                ws.add(Word(start, d, txt))
            }
            return ws
        }

        for (raw in text.split('\n')) {
            val line = raw.trim().trimStart('\uFEFF')
            if (line.isEmpty()) continue

            // [bg: ...] sin tiempo propio: son las voces de fondo de la línea anterior
            val bgm = LRC_BG.find(line)
            if (bgm != null) {
                val prev = out.lastOrNull() ?: continue
                val body = bgm.groupValues[1].trim()
                val bw = if (LRC_ENH_TAG.containsMatchIn(body)) wordsOf(body) else emptyList()
                val bgText = tidy(if (bw.isNotEmpty()) bw.joinToString("") { it.text } else body)
                if (bgText.isNotEmpty()) {
                    out[out.size - 1] = Line(prev.t, prev.text, prev.words, bgText, if (bw.isEmpty()) null else bw, prev.agent, prev.bg)
                }
                continue
            }

            val times = ArrayList<Double>()
            var pos = 0
            while (true) {
                val m = LRC_TAG.find(line, pos)
                if (m == null || m.range.first != pos) break
                val frac = m.groupValues[3]
                val f = if (frac.isEmpty()) 0.0 else frac.toDouble() / Math.pow(10.0, frac.length.toDouble())
                times.add(m.groupValues[1].toDouble() * 60.0 + m.groupValues[2].toDouble() + f)
                pos = m.range.last + 1
            }
            if (times.isEmpty()) continue
            var rest = line.substring(pos)

            // cantante al principio ("v1: ", "M: ")
            var agent: String? = null
            val am = LRC_AGENT.find(rest.trimStart())
            if (am != null) {
                val a = am.groupValues[1].ifEmpty { am.groupValues[2] }
                agent = if (a.length == 1) a.uppercase() else a.lowercase()
                rest = rest.trimStart().substring(am.range.last + 1)
            }

            if (!LRC_ENH_TAG.containsMatchIn(rest)) {
                val content = rest.trim()
                if (content.isEmpty()) continue
                for (t in times) out.add(Line(t, content, null, null, null, agent))
                continue
            }
            val ws = wordsOf(rest)
            val content = tidy(ws.joinToString("") { it.text })
            if (content.isEmpty()) continue
            for (t in times) out.add(Line(t, content, ws.map { Word(it.t, it.d, it.text) }, null, null, agent))
        }
        out.sortBy { it.t }
        // la última palabra de cada línea dura hasta donde empieza la siguiente (con tope), porque el LRC no trae su final
        for (i in out.indices) {
            val l = out[i]
            val ws = l.words
            var fixed: List<Word>? = ws
            if (ws != null) {
                val last = ws.lastOrNull()
                if (last != null && last.d <= 0.0) {
                    val nextT = if (i + 1 < out.size) out[i + 1].t else last.t + 1.0
                    val lastD = (nextT - last.t).coerceIn(0.3, 5.0)
                    fixed = ws.dropLast(1) + Word(last.t, lastD, last.text)
                }
            }
            val bws = l.bgWords
            var bfixed: List<Word>? = bws
            if (bws != null) {
                val last = bws.lastOrNull()
                if (last != null && last.d <= 0.0) bfixed = bws.dropLast(1) + Word(last.t, 0.8, last.text)
            }
            if (fixed !== ws || bfixed !== bws) out[i] = Line(l.t, l.text, fixed, l.bgText, bfixed, l.agent, l.bg)
        }
        return out
    }

    private const val MAX_LINES = 5_000
    private const val MAX_WORDS = 120_000

    /**
     * Letra del celular. `format` = "lrc" (LRC normal o enhanced) o "json" (la estructura del plugin del celular:
     * `{level, lines:[{t,text,words:[{t,d,text}]}], plain}`). null si no se puede leer o es demasiado grande.
     */
    fun fromPhone(format: String, text: String): Result? {
        return try {
            when (format) {
                "lrc" -> {
                    val lines = parseLrcEnhanced(text)
                    if (lines.size > MAX_LINES) return null
                    if (lines.isNotEmpty()) {
                        val level = if (lines.any { !it.words.isNullOrEmpty() }) "word" else "line"
                        Result(level, "phone", lines, plainOf(lines))
                    } else {
                        // un .lrc sin marcas de tiempo es solo texto
                        val plain = text.trim()
                        if (plain.isEmpty()) null else Result("plain", "phone", emptyList(), plain)
                    }
                }
                "json" -> fromJson(JSONObject(text), "phone")
                else -> null
            }
        } catch (e: JSONException) {
            null
        }
    }

    /** Lee la estructura `{lines:[...], plain}` (la misma que genera `toJson`). El nivel se calcula de lo que trae. */
    fun fromJson(o: JSONObject, source: String): Result? {
        val arr = o.optJSONArray("lines")
        val lines = ArrayList<Line>()
        var wordCount = 0
        if (arr != null) {
            if (arr.length() > MAX_LINES) return null
            for (i in 0 until arr.length()) {
                val l = arr.optJSONObject(i) ?: continue
                val t = l.optDouble("t", Double.NaN)
                val txt = tidy(str(l, "text"))
                if (t.isNaN() || t < 0.0 || txt.isEmpty()) continue
                val words = readWords(l.optJSONArray("words"))?.let { fixWordSpacing(txt, it) }
                wordCount += words?.size ?: 0
                if (wordCount > MAX_WORDS) return null
                val bgText = str(l, "bgText").trim().ifBlank { null }
                val bgWords = readWords(l.optJSONArray("bgWords"))?.let { if (bgText == null) it else fixWordSpacing(bgText, it) }
                wordCount += bgWords?.size ?: 0
                if (wordCount > MAX_WORDS) return null
                val agent = cleanAgent(str(l, "agent").ifBlank { null })
                val isBg = l.optBoolean("bg", false)
                lines.add(Line(t, txt, words, bgText, bgWords, agent, isBg))
            }
        }
        lines.sortBy { it.t }
        val plain = str(o, "plain").trim()
        val src = str(o, "source").ifBlank { source }
        val prov = str(o, "provider").ifBlank { null }
        return when {
            lines.isNotEmpty() -> {
                val level = if (lines.any { !it.words.isNullOrEmpty() }) "word" else "line"
                Result(level, src, lines, plain.ifEmpty { plainOf(lines) }, null, prov)
            }
            plain.isNotEmpty() -> Result("plain", src, emptyList(), plain)
            else -> null
        }
    }

    private fun readWords(a: JSONArray?): List<Word>? {
        if (a == null || a.length() == 0) return null
        val out = ArrayList<Word>()
        for (i in 0 until a.length()) {
            val w = a.optJSONObject(i) ?: continue
            val t = w.optDouble("t", Double.NaN)
            val txt = str(w, "text")
            if (t.isNaN() || t < 0.0 || txt.isEmpty()) continue
            out.add(Word(t, maxOf(0.0, w.optDouble("d", 0.0)), txt))
        }
        return if (out.isEmpty()) null else out
    }

    // ---------- Salida ----------

    private fun wordsJson(ws: List<Word>): JSONArray {
        val a = JSONArray()
        for (w in ws) {
            val o = JSONObject()
            o.put("t", rounded(w.t))
            o.put("d", rounded(w.d))
            o.put("text", w.text)
            a.put(o)
        }
        return a
    }

    /** Estructura para guardar en disco (se lee con `fromJson`). */
    fun toJson(r: Result): JSONObject {
        val o = JSONObject()
        o.put("level", r.level)
        o.put("source", r.source)
        if (r.provider != null) o.put("provider", r.provider)
        val arr = JSONArray()
        for (l in r.lines) {
            val lo = JSONObject()
            lo.put("t", rounded(l.t))
            lo.put("text", l.text)
            if (l.words != null) lo.put("words", wordsJson(l.words))
            if (l.bgText != null) lo.put("bgText", l.bgText)
            if (l.bgWords != null) lo.put("bgWords", wordsJson(l.bgWords))
            if (l.agent != null) lo.put("agent", l.agent)
            if (l.bg) lo.put("bg", true)
            arr.put(lo)
        }
        o.put("lines", arr)
        o.put("plain", r.plain)
        return o
    }
}
