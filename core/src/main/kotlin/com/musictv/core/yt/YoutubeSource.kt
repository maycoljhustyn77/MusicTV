package com.musictv.core.yt

import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.IOException

/**
 * YouTube SOLO audio, con NewPipeExtractor v0.27.1 (sin API key, sin cuenta).
 * Todo esto hace red: llamarlo siempre fuera del hilo principal.
 * MusicTV: lo usa MusicTvCoreImpl (paso 1).
 */
object YoutubeSource {

    /** Error con código del contrato (YT_NETWORK, YT_UNAVAILABLE, YT_BLOCKED, YT_NO_AUDIO, YT_FAILED, BAD_URL). */
    class YtException(val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)

    data class Track(
        val id: String,
        val title: String,
        val artist: String,
        val durationSec: Double,
        val thumbnailUrl: String,
        /** true si salió del filtro "Canciones" de YouTube Music. */
        val isSong: Boolean = false
    )

    /** Un stream de audio que se puede probar en ExoPlayer. */
    data class Candidate(val url: String, val userAgent: String, val label: String)

    class Playable(val track: Track, val candidates: List<Candidate>)

    /** Una pista de subtítulos de un video (para letras sin tiempos, hito 9). `suffix`: vtt, ttml, srt... */
    class SubTrack(val url: String, val lang: String, val auto: Boolean, val suffix: String)

    private class Cached(val info: StreamInfo, val at: Long)

    private const val CACHE_MS = 10 * 60 * 1000L // las URLs de YouTube caducan en horas; 10 min alcanza para resolve -> load
    private const val CACHE_MAX = 4 // la tele tiene 1 GB: cada StreamInfo trae listas de relacionados
    private const val MAX_CANDIDATES = 4

    private val cache = LinkedHashMap<String, Cached>()
    private var inited = false

    private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
    private val URL_ID_RE = Regex("""(?:[?&]v=|youtu\.be/|/shorts/|/embed/|/live/|/v/)([A-Za-z0-9_-]{11})""")

    // ---------- API pública ----------

    /** Saca el id de 11 caracteres de un link de YouTube (o acepta el id suelto). null si no es un video. */
    fun videoIdFrom(text: String): String? {
        val t = text.trim()
        if (ID_RE.matches(t)) return t.takeIf { it != "videoseries" }
        val id = URL_ID_RE.find(t)?.groupValues?.get(1)
        // "videoseries" tiene justo 11 letras pero es un link de playlist, no de un video
        return id?.takeIf { it != "videoseries" }
    }

    /** Videos normales de YouTube. */
    fun search(query: String, limit: Int): List<Track> =
        searchFiltered(query, YoutubeSearchQueryHandlerFactory.VIDEOS, limit, false)

    /**
     * Canciones de **YouTube Music** (el filtro "Canciones": portada cuadrada, artista limpio), como en Metrolist.
     * Sus ids son ids de video normales (se reproducen igual).
     */
    fun searchSongs(query: String, limit: Int): List<Track> =
        searchFiltered(query, YoutubeSearchQueryHandlerFactory.MUSIC_SONGS, limit, true)

    private fun searchFiltered(query: String, filter: String, limit: Int, squareCovers: Boolean): List<Track> {
        try {
            ensureInit()
            val extractor = ServiceList.YouTube.getSearchExtractor(query, listOf(filter), "")
            extractor.fetchPage()
            val out = ArrayList<Track>()
            val seen = HashSet<String>()
            for (item in extractor.initialPage.items) {
                if (item !is StreamInfoItem) continue
                if (item.isShortFormContent) continue
                val dur = item.duration
                if (dur <= 0) continue // directos: todavía no
                val id = videoIdFrom(item.url) ?: continue
                if (!seen.add(id)) continue
                val thumb = pickThumbnail(item.thumbnails, 360)
                out.add(
                    Track(
                        id = id,
                        title = item.name ?: "",
                        artist = cleanArtist(item.uploaderName),
                        durationSec = dur.toDouble(),
                        thumbnailUrl = if (squareCovers) squareCover(thumb, 360) else thumb,
                        isSong = squareCovers
                    )
                )
                if (out.size >= limit) break
            }
            return out
        } catch (e: Throwable) {
            throw wrap(e)
        }
    }

    /**
     * Las portadas de YouTube Music vienen de googleusercontent con el tamaño en la propia dirección
     * (`...=w120-h120-l90-rj`): se pide uno más grande para que se vea nítida en la tele. Otras direcciones no se tocan.
     */
    internal fun squareCover(url: String, px: Int): String {
        if (url.isEmpty()) return url
        val host = url.substringAfter("://", "").substringBefore('/')
        if (!(host.endsWith("googleusercontent.com") || host.endsWith("ggpht.com"))) return url
        val re = Regex("=w\\d+-h\\d+[^/?]*$")
        return if (re.containsMatchIn(url)) url.replace(re, "=w$px-h$px-l90-rj") else url
    }

    /** Lee un link de YouTube y devuelve los datos del video (sin reproducirlo). */
    fun resolve(url: String): Track {
        val id = videoIdFrom(url)
            ?: throw YtException("BAD_URL", "Ese link no es de un video de YouTube.")
        return trackOf(fetch(id))
    }

    /**
     * Canciones parecidas a `id`, para "Relacionadas" y para el autoplay: **solo canciones de YouTube Music**
     * (`isSong = true`, portada cuadrada), sin la que suena, máximo `limit`.
     * Se buscan con el filtro "Canciones" por el artista (o por "Artista" del título "Artista - Canción").
     * SOLO si eso no da nada (sin internet de música, artista raro) se cae al comportamiento de antes: los videos
     * que YouTube sugiere para ese video (`relatedItems`), sin directos ni Shorts. Puede devolver una lista vacía.
     */
    fun related(id: String, limit: Int, isSong: Boolean = false): List<Track> {
        val info = fetch(id)
        val title = info.name ?: ""
        val uploader = info.uploaderName ?: ""
        return RelatedPick.flow(
            id, title, uploader, isSong, limit,
            RelatedPick.Sources(
                songs = { q, n -> searchSongs(q, n) },
                mix = { seed -> mixItems(seed, 40) },
                videos = { relatedVideos(id, info, limit) }
            )
        )
    }

    /**
     * La mezcla de YouTube de un video (lista `RD<id>`, la de "Mix - ..."): canciones del mismo estilo, no solo del mismo artista.
     * `topic` = viene de un canal "Artista - Topic" (audio oficial). Puede lanzar si YouTube no la da.
     */
    private fun mixItems(seedId: String, max: Int): List<RelatedPick.MixItem> {
        try {
            ensureInit()
            val extractor = ServiceList.YouTube.getPlaylistExtractor("https://www.youtube.com/watch?v=$seedId&list=RD$seedId")
            extractor.fetchPage()
            val out = ArrayList<RelatedPick.MixItem>()
            for (item in extractor.initialPage.items) {
                if (item !is StreamInfoItem) continue
                if (item.isShortFormContent) continue
                val dur = item.duration
                if (dur <= 0) continue
                val vid = videoIdFrom(item.url) ?: continue
                val up = item.uploaderName ?: ""
                out.add(
                    RelatedPick.MixItem(
                        Track(vid, item.name ?: "", cleanArtist(up), dur.toDouble(), pickThumbnail(item.thumbnails, 360)),
                        up.endsWith(" - Topic")
                    )
                )
                if (out.size >= max) break
            }
            return out
        } catch (e: Throwable) {
            throw wrap(e)
        }
    }

    /** Lo de antes: los `relatedItems` del video normal (mezcla de todo tipo de videos). */
    private fun relatedVideos(id: String, info: StreamInfo, limit: Int): List<Track> {
        val out = ArrayList<Track>()
        val seen = HashSet<String>()
        seen.add(id)
        for (item in info.relatedItems ?: emptyList()) {
            if (item !is StreamInfoItem) continue
            if (item.isShortFormContent) continue
            val dur = item.duration
            if (dur <= 0) continue // directos
            val vid = videoIdFrom(item.url) ?: continue
            if (!seen.add(vid)) continue
            out.add(
                Track(
                    id = vid,
                    title = item.name ?: "",
                    artist = cleanArtist(item.uploaderName),
                    durationSec = dur.toDouble(),
                    thumbnailUrl = pickThumbnail(item.thumbnails, 360)
                )
            )
            if (out.size >= limit) break
        }
        return out
    }

    /** Datos del video + streams de audio para probar en orden. */
    fun playable(id: String): Playable {
        val info = fetch(id)
        val candidates = pickCandidates(info.audioStreams ?: emptyList())
        if (candidates.isEmpty()) {
            throw YtException(
                "YT_NO_AUDIO",
                "No encontré un audio que pueda reproducir en ese video (¿es un directo o tiene restricción?)."
            )
        }
        return Playable(trackOf(info), candidates)
    }

    /** Subtítulos del video (los hechos a mano primero lo decide quien llama con `auto`). Puede ser una lista vacía. */
    fun subtitleTracks(id: String): List<SubTrack> {
        val info = fetch(id)
        val out = ArrayList<SubTrack>()
        for (s in info.subtitles ?: emptyList()) {
            if (!s.isUrl) continue
            out.add(
                SubTrack(
                    url = s.content,
                    lang = s.languageTag ?: "",
                    auto = s.isAutoGenerated,
                    suffix = s.format?.suffix ?: s.extension ?: ""
                )
            )
        }
        return out
    }

    // ---------- Internos ----------

    /**
     * Calentar motores: la primera lectura de YouTube tras abrir la app es la más lenta (arranca NewPipe, abre las
     * conexiones y baja/lee el reproductor de YouTube para descifrar los links); en una tele floja puede agotar el tiempo.
     * Se hace una lectura de prueba en segundo plano para que la primera canción de verdad ya salga con todo listo.
     * Cualquier fallo se ignora (es solo un adelanto).
     */
    fun warmUp() {
        try {
            fetch("dQw4w9WgXcQ")
        } catch (e: Throwable) {
            // da igual: solo era para dejar todo caliente
        }
    }

    private fun ensureInit() {
        synchronized(this) {
            if (!inited) {
                NewPipe.init(TvDownloader())
                inited = true
            }
        }
    }

    private fun fetch(id: String): StreamInfo {
        val now = System.currentTimeMillis()
        synchronized(cache) {
            val hit = cache[id]
            if (hit != null && now - hit.at < CACHE_MS) return hit.info
        }
        val info = try {
            ensureInit()
            StreamInfo.getInfo("https://www.youtube.com/watch?v=$id")
        } catch (e: Throwable) {
            throw wrap(e)
        }
        synchronized(cache) {
            cache[id] = Cached(info, now)
            while (cache.size > CACHE_MAX) {
                val first = cache.keys.iterator().next()
                cache.remove(first)
            }
        }
        return info
    }

    private fun trackOf(info: StreamInfo): Track {
        val dur = info.duration
        return Track(
            id = info.id ?: "",
            title = info.name ?: "",
            artist = cleanArtist(info.uploaderName),
            durationSec = if (dur > 0) dur.toDouble() else 0.0,
            thumbnailUrl = pickThumbnail(info.thumbnails, 720)
        )
    }

    private fun pickCandidates(streams: List<AudioStream>): List<Candidate> {
        // Solo archivos directos por HTTP (los DASH/HLS no los usamos en este hito)
        val direct = streams.filter {
            it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.content.isNotBlank()
        }
        // Si el video tiene doblajes, quedarse con la pista original
        val originals = direct.filter {
            val t = it.audioTrackType
            t == null || t == AudioTrackType.ORIGINAL
        }
        val pool = if (originals.isNotEmpty()) originals else direct

        // Primero los de visionOS (no piden poToken), después los web; dentro de cada grupo, mejor bitrate
        val sorted = pool.sortedWith(
            compareByDescending<AudioStream> { isVisionOs(it.content) }
                .thenByDescending { it.averageBitrate }
        )
        return sorted.take(MAX_CANDIDATES).map {
            Candidate(
                url = it.content,
                userAgent = userAgentFor(it.content),
                label = "${if (isVisionOs(it.content)) "vOS" else "web"} ${it.codec ?: "audio"} ${it.averageBitrate}k"
            )
        }
    }

    private fun isVisionOs(url: String): Boolean = YoutubeParsingHelper.isVisionOsStreamingUrl(url)

    private fun userAgentFor(url: String): String {
        return if (isVisionOs(url)) YoutubeParsingHelper.getVisionOsUserAgent(null)
        else TvDownloader.WEB_USER_AGENT
    }

    /** La miniatura cuyo alto se acerca más a `targetHeight`; si no se sabe el alto, la última. */
    private fun pickThumbnail(images: List<Image>?, targetHeight: Int): String {
        if (images.isNullOrEmpty()) return ""
        val known = images.filter { it.height > 0 }
        val best = if (known.isNotEmpty()) {
            known.minByOrNull { Math.abs(it.height - targetHeight) }!!
        } else {
            images.last()
        }
        val u = best.url
        return if (u.startsWith("//")) "https:$u" else u
    }

    /** "Artista - Topic" es el nombre automático de los canales de música de YouTube. */
    private fun cleanArtist(name: String?): String = (name ?: "").removeSuffix(" - Topic").trim()

    /** Vacía el caché (al soltar el reproductor por inactividad, para devolver memoria). */
    fun clearCache() {
        synchronized(cache) { cache.clear() }
    }

    /** Olvida un video del caché (por si sus URLs ya murieron y hay que pedirlas de nuevo). */
    fun forget(id: String) {
        synchronized(cache) { cache.remove(id) }
    }

    // El extractor a veces envuelve un error de red dentro de otra excepción: se busca en toda la cadena
    private fun isNetworkError(e: Throwable): Boolean =
        generateSequence<Throwable>(e) { it.cause }.any { it is IOException }

    private fun wrap(e: Throwable): YtException {
        val name = e.javaClass.simpleName
        return when {
            e is YtException -> e
            e is ReCaptchaException -> YtException(
                "YT_BLOCKED",
                "YouTube me pidió verificación (muchas consultas desde esta conexión). Espera un rato y reintenta.",
                e
            )
            name == "SignInConfirmNotBotException" -> YtException(
                "YT_BLOCKED",
                "YouTube me pidió confirmar que no soy un bot. Cambia de red o espera un rato y reintenta.",
                e
            )
            e is ContentNotAvailableException -> YtException(
                "YT_UNAVAILABLE",
                "Ese video no está disponible (privado, con restricción de edad, bloqueado en tu país o borrado).",
                e
            )
            isNetworkError(e) -> YtException("YT_NETWORK", "No hay conexión a internet (o va muy lenta).", e)
            e is ExtractionException -> YtException(
                "YT_FAILED",
                "No pude leer YouTube. Puede que YouTube cambiara algo y toque actualizar la app. [$name]",
                e
            )
            else -> YtException("YT_FAILED", "Algo falló leyendo YouTube. [$name]", e)
        }
    }
}
