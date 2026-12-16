package com.musictv.core.lyrics

import com.musictv.core.api.LyricsLine
import com.musictv.core.api.LyricsState
import com.musictv.core.api.LyricsWord
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Letras que se guardan en la tele:
 *  - las que manda el CELULAR: en disco (`<filesDir>/lyrics/<id>.json`), una por canción, ganan siempre sobre las de internet;
 *  - las que se copian junto a una canción guardada: dentro de Guardadas (`SavedStore`);
 *  - las de internet: solo en memoria (las últimas 6), para no repetir peticiones al volver a una canción.
 * Los `id` se validan (11 caracteres de YouTube) antes de tocar ningún archivo.
 */
class LyricsStore(private val dir: File, private val saved: com.musictv.core.saved.SavedStore? = null) {

    private val web = object : LinkedHashMap<String, LyricsSource.Result>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsSource.Result>?): Boolean = size > WEB_CACHE
    }

    private fun fileOf(id: String): File? = if (ID_RE.matches(id)) File(dir, "$id.json") else null

    fun getPhone(id: String): LyricsSource.Result? {
        val f = fileOf(id) ?: return null
        return try {
            if (!f.isFile || f.length() > MAX_FILE) return null
            LyricsSource.fromJson(JSONObject(f.readText(Charsets.UTF_8)), "phone")
        } catch (e: JSONException) {
            null
        } catch (e: IOException) {
            null
        }
    }

    /** Guarda la letra del celular (escritura segura: archivo temporal y luego se renombra). */
    fun putPhone(id: String, r: LyricsSource.Result): Boolean {
        val f = fileOf(id) ?: return false
        return try {
            dir.mkdirs()
            val json = LyricsSource.toJson(r).toString()
            if (json.length > MAX_FILE) return false
            val tmp = File(dir, "$id.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) { tmp.delete(); return false }
            }
            trim()
            true
        } catch (e: IOException) {
            false
        }
    }

    /** Letra guardada junto a una canción de Guardadas (se copia al guardar, para que suene con letra sin internet). */
    fun getSaved(id: String): LyricsSource.Result? {
        val text = saved?.getLyricsJson(id) ?: return null
        return try {
            LyricsSource.fromJson(JSONObject(text), "saved")
        } catch (e: JSONException) {
            null
        }
    }

    fun putSaved(id: String, r: LyricsSource.Result): Boolean = saved?.putLyrics(id, LyricsSource.toJson(r).toString()) ?: false

    fun hasPhone(id: String): Boolean = fileOf(id)?.isFile == true

    fun deletePhone(id: String) {
        fileOf(id)?.delete()
    }

    /** Espacio que ocupan las letras guardadas (para el límite de Guardadas). */
    fun bytes(): Long = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    @Synchronized
    fun getWeb(id: String): LyricsSource.Result? = web[id]

    @Synchronized
    fun cacheWeb(id: String, r: LyricsSource.Result) {
        web[id] = r
    }

    /** Tope de archivos: si hay demasiados se borran los más viejos. */
    private fun trim() {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return
        if (files.size <= MAX_FILES) return
        for (f in files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES)) f.delete()
    }

    companion object {
        private const val WEB_CACHE = 6
        private const val MAX_FILE = 1_000_000L
        private const val MAX_FILES = 300
        private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")

        /** Resultado de búsqueda -> lo que ve la interfaz. */
        fun toState(id: String, r: LyricsSource.Result): LyricsState {
            val word = r.level == "word"
            val out = ArrayList<LyricsLine>()
            for (l in r.lines) {
                out.add(LyricsLine(l.t, l.text, if (word) l.words?.map { LyricsWord(it.t, it.d, it.text) } else null, l.agent, l.bg))
                // las voces de fondo (coros) de la línea salen como una línea aparte, marcada `bg`, justo después
                val bt = l.bgText
                if (!bt.isNullOrBlank() && !l.bg) {
                    val bw = l.bgWords
                    val bt0 = if (bw != null && bw.isNotEmpty()) bw[0].t else l.t
                    out.add(LyricsLine(bt0, bt, if (word && bw != null) bw.map { LyricsWord(it.t, it.d, it.text) } else null, l.agent, true))
                }
            }
            // por si un coro empieza antes que su principal: orden por tiempo, y a igual tiempo la principal primero
            val sorted = out.withIndex().sortedWith(compareBy({ it.value.t }, { it.index })).map { it.value }
            return LyricsState(id, r.level, r.source, r.provider, if (r.level == "plain") emptyList() else sorted, r.plain)
        }
    }
}

/**
 * Limpia el título de YouTube para buscar la letra ("Artista - Canción (Official Video) [HD]" -> "Canción").
 * Solo quita lo que claramente no es parte del nombre.
 */
object TitleClean {
    private val NOISE = Regex(
        "(?i)\\s*[\\(\\[\\{][^\\)\\]\\}]*\\b(official|oficial|video|vídeo|audio|lyrics?|letra|visuali[sz]er|hd|4k|mv|m/v|clip|remaster(ed)?|full album)\\b[^\\)\\]\\}]*[\\)\\]\\}]"
    )
    private val SPACES = Regex("\\s+")

    fun title(raw: String, artist: String): String {
        var t = NOISE.replace(raw, " ").replace(SPACES, " ").trim()
        // "Artista - Canción": si lo de antes del guion es el artista (o lo contiene), queda solo la canción
        val dash = t.indexOf(" - ")
        if (dash > 0 && artist.isNotBlank()) {
            val left = t.substring(0, dash).trim()
            val right = t.substring(dash + 3).trim()
            val a = artist.trim().lowercase()
            val l = left.lowercase()
            if (right.isNotEmpty() && (l == a || l.contains(a) || a.contains(l))) t = right
        }
        return t.ifBlank { raw.trim() }
    }
}
