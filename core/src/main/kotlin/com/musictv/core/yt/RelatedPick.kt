package com.musictv.core.yt

/**
 * Lógica pura (sin red, sin NewPipe) de "canciones relacionadas": a quién buscar y cómo limpiar la lista.
 * Está aparte para poder probarla en un PC.
 */
object RelatedPick {

    private val SEP = Regex("\\s+[-–—]\\s+")
    private val NOISE = Regex("(?i)\\s*[(\\[][^)\\]]*[)\\]]")
    private val VEVO = Regex("(?i)\\s*vevo$")

    /**
     * Nombre con el que buscar canciones parecidas. Si el título es "Artista - Canción" (lo más común en videos
     * subidos por canales que no son del artista) se usa el de la izquierda; si no, el canal sin " - Topic" ni "VEVO".
     * Si no hay nada razonable, el título limpio.
     */
    fun searchKey(title: String, uploader: String): String {
        val up = uploader.removeSuffix(" - Topic").replace(VEVO, "").trim()
        val parts = title.split(SEP, limit = 2)
        if (parts.size == 2) {
            val left = parts[0].replace(NOISE, "").trim()
            if (left.length in 2..60) return left
        }
        if (up.length >= 2) return up
        return title.replace(NOISE, "").trim().take(80)
    }

    private fun norm(s: String): String = s.lowercase().replace(NOISE, "").filter { it.isLetterOrDigit() }

    /**
     * Deja solo canciones "de verdad": sin la que suena (ni otra versión con el mismo título), sin repetidos de id ni de
     * título+artista, sin duraciones raras (menos de 45 s o más de 15 min, que suelen ser mezclas/intros), máx. `limit`.
     */
    fun clean(currentId: String, currentTitle: String, list: List<YoutubeSource.Track>, limit: Int): List<YoutubeSource.Track> {
        val seenId = HashSet<String>()
        seenId.add(currentId)
        val seenTitle = HashSet<String>()
        val cur = norm(currentTitle)
        if (cur.isNotEmpty()) seenTitle.add(cur)
        val out = ArrayList<YoutubeSource.Track>()
        for (t in list) {
            if (t.durationSec < 45.0 || t.durationSec > 15 * 60.0) continue
            if (!seenId.add(t.id)) continue
            val key = norm(t.title)
            if (key.isNotEmpty() && !seenTitle.add(key)) continue
            out.add(t)
            if (out.size >= limit) break
        }
        return out
    }

    // ------------------------------------------------------------------ mezcla de YouTube (RD<id>) + canción equivalente

    /** Un elemento de la mezcla RD: la pista y si salió de un canal "Artista - Topic" (audio oficial autogenerado = seguro que es canción). */
    class MixItem(val track: YoutubeSource.Track, val topic: Boolean)

    /** Lo que necesita el flujo (la red real o una falsa en las pruebas). Cualquiera puede lanzar: se trata como "sin resultado". */
    class Sources(
        val songs: (query: String, limit: Int) -> List<YoutubeSource.Track>,
        val mix: (seedId: String) -> List<MixItem>,
        val videos: () -> List<YoutubeSource.Track>
    )

    private val JUNK = Regex(
        "(?i)\\b(reaction|reacciono|podcast|interview|entrevista|full album|album completo|compilation|compilaci[oó]n|trailer|tutorial|" +
            "review|explained|documentary|behind the scenes|\\d+\\s*(hours?|horas?)|megamix|playlist)\\b"
    )

    /** ¿Parece una canción? Canal Topic sí; si no, duración de canción (1–10 min) y un título sin pinta de reacción/podcast/álbum entero. */
    fun looksLikeSong(m: MixItem): Boolean {
        val d = m.track.durationSec
        if (d < 60.0 || d > 10 * 60.0) return false
        if (m.topic) return true
        return !JUNK.containsMatchIn(m.track.title)
    }

    /** "Joji - PIXELATED KISSES (Official Video)" + canal "Joji" -> "Joji PIXELATED KISSES": para buscarla en YouTube Music. */
    fun songQuery(title: String, uploader: String): String {
        val t = title.replace(NOISE, "").replace(SEP, " ").trim()
        val up = uploader.removeSuffix(" - Topic").replace(VEVO, "").trim()
        val n = norm(t)
        return if (up.length >= 2 && !n.contains(norm(up))) "$up $t".take(120) else t.take(120)
    }

    /** La canción de YouTube Music que equivale a ese video (mismo título dentro del título del video), o null. */
    fun equivalentSong(id: String, title: String, uploader: String, songs: (String, Int) -> List<YoutubeSource.Track>): YoutubeSource.Track? {
        val q = songQuery(title, uploader)
        if (q.isBlank()) return null
        val list = try { songs(q, 6) } catch (e: Throwable) { return null }
        val tn = norm(title)
        for (c in list) {
            val cn = norm(c.title)
            if (cn.length >= 2 && (tn.contains(cn) || cn.contains(tn))) return c
        }
        return null
    }

    /**
     * Qué poner después de `id`:
     *  1. Si lo que suena es un VIDEO (no `isSong`), se busca la canción equivalente en YouTube Music y se parte de ella.
     *  2. Se toma la mezcla de YouTube de esa canción (RD<id>: mismo estilo, no solo el mismo artista), quedándose con canciones.
     *  3. Si la mezcla trae pocas (<6), se completa con otras canciones del artista (como antes).
     *  4. Si no hay mezcla, lo de antes: canciones del artista y, al final, los videos relacionados.
     */
    fun flow(id: String, title: String, uploader: String, isSong: Boolean, limit: Int, src: Sources): List<YoutubeSource.Track> {
        var seedId = id
        var seedTitle = title
        var artistKey = searchKey(title, uploader)
        if (!isSong) {
            val eq = equivalentSong(id, title, uploader, src.songs)
            if (eq != null) { seedId = eq.id; seedTitle = eq.title; if (eq.artist.isNotBlank()) artistKey = eq.artist }
        }
        val out = ArrayList<YoutubeSource.Track>()
        try {
            val items = src.mix(seedId).filter { looksLikeSong(it) }
            val tracks = items.map { if (it.topic && !it.track.isSong) it.track.copy(isSong = true) else it.track }
            out.addAll(clean(seedId, seedTitle, tracks.filter { it.id != id }, limit))
        } catch (e: Throwable) {
            // sin mezcla: se sigue con lo de abajo
        }
        if (out.size < 6) {
            try {
                val have = out.map { it.id }.toHashSet()
                val more = clean(seedId, seedTitle, src.songs(artistKey, limit + 12).filter { it.id != id && it.id !in have }, limit)
                for (t in more) { if (out.size >= limit) break; if (out.none { norm(it.title) == norm(t.title) }) out.add(t) }
            } catch (e: Throwable) {
            }
        }
        if (out.isNotEmpty()) return out.take(limit)
        return try { src.videos() } catch (e: Throwable) { emptyList() }
    }
}
