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
}
