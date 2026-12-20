package com.musictv.ui

import android.content.Context
import com.musictv.core.api.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Una lista de canciones que armas tú (por ejemplo "Proyectadas"). */
class Lista(var nombre: String, val pistas: MutableList<Track> = ArrayList())

/** Mis listas: solo de esta tele. Se guardan en un archivo propio de la app (listas.json). */
class Listas(private val ctx: Context) {
    val todas = ArrayList<Lista>()
    private val archivo: File get() = File(ctx.filesDir, "listas.json")
    init { cargar() }

    private fun cargar() {
        try {
            if (!archivo.exists()) return
            val a = JSONArray(archivo.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i); val l = Lista(o.getString("n"))
                val p = o.getJSONArray("p")
                for (k in 0 until p.length()) {
                    val t = p.getJSONObject(k)
                    l.pistas.add(Track(t.optString("s", "youtube"), t.getString("i"), t.optString("t"), t.optString("a"), t.optInt("d"), t.optString("u").ifEmpty { null }, t.optBoolean("c")))
                }
                todas.add(l)
            }
        } catch (e: Exception) { /* archivo dañado: se empieza vacío */ }
    }
    fun guardar() {
        try {
            val a = JSONArray()
            for (l in todas) {
                val p = JSONArray()
                for (t in l.pistas) p.put(JSONObject().put("s", t.source).put("i", t.id).put("t", t.title).put("a", t.artist).put("d", t.durationSec).put("u", t.thumbnailUrl ?: "").put("c", t.isSong))
                a.put(JSONObject().put("n", l.nombre).put("p", p))
            }
            val tmp = File(ctx.filesDir, "listas.tmp"); tmp.writeText(a.toString()); tmp.renameTo(archivo)
        } catch (e: Exception) { }
    }
    fun nueva(nombre: String): Lista {
        var n = nombre.trim().ifEmpty { "Mi lista" }; var k = 2
        while (todas.any { it.nombre.equals(n, true) }) { n = nombre.trim().ifEmpty { "Mi lista" } + " ($k)"; k++ }
        val l = Lista(n); todas.add(l); guardar(); return l
    }
    fun agregar(l: Lista, t: Track): Boolean { if (l.pistas.any { it.id == t.id }) return false; l.pistas.add(t.copy(source = if (t.source == "offline") "youtube" else t.source)); guardar(); return true }
    /** Agrega muchas de una vez (se guarda el archivo una sola vez). Devuelve cuántas eran nuevas. */
    fun agregarVarias(l: Lista, ts: List<Track>): Int {
        var n = 0
        for (t in ts) if (l.pistas.none { it.id == t.id }) { l.pistas.add(t.copy(source = if (t.source == "offline") "youtube" else t.source)); n++ }
        if (n > 0) guardar(); return n
    }
    fun quitar(l: Lista, i: Int) { if (i in l.pistas.indices) { l.pistas.removeAt(i); guardar() } }
    fun borrar(l: Lista) { todas.remove(l); guardar() }
    fun renombrar(l: Lista, nombre: String) { val n = nombre.trim(); if (n.isNotEmpty()) { l.nombre = n; guardar() } }

    // ---------- exportar ----------
    fun m3u(l: Lista): String {
        val s = StringBuilder("#EXTM3U\n")
        for (t in l.pistas) s.append("#EXTINF:").append(t.durationSec).append(',').append(if (t.artist.isBlank()) t.title else t.artist + " - " + t.title).append('\n')
            .append("https://music.youtube.com/watch?v=").append(t.id).append('\n')
        return s.toString()
    }
    private fun cel(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    fun csv(l: Lista): String {
        val s = StringBuilder("\uFEFFtitulo,artista,id,url,duracion_seg\n")
        for (t in l.pistas) s.append(cel(t.title)).append(',').append(cel(t.artist)).append(',').append(t.id).append(",https://music.youtube.com/watch?v=").append(t.id).append(',').append(t.durationSec).append('\n')
        return s.toString()
    }
}

// ---------- importar ----------
/** Una línea de un archivo importado: si trae `id` de YouTube no hace falta buscarla; si no, se busca por título y artista. */
class Entrada(val titulo: String, val artista: String, val id: String?, val dur: Int)

private val reUrl = Regex("""(?:[?&]v=|youtu\.be/|/shorts/|/embed/|/live/)([A-Za-z0-9_-]{11})""")
private val reId = Regex("""^[A-Za-z0-9_-]{11}$""")
fun idDeYoutube(s: String): String? = reUrl.find(s)?.groupValues?.get(1) ?: (if (reId.matches(s.trim())) s.trim() else null)
private fun separa(s: String): Pair<String, String> { val k = s.indexOf(" - "); return if (k > 0) Pair(s.substring(0, k).trim(), s.substring(k + 3).trim()) else Pair("", s.trim()) }

fun leerLista(texto0: String): List<Entrada> {
    val texto = texto0.trimStart('\uFEFF')
    val m3u = texto.trimStart().startsWith("#EXTM3U") || texto.contains("#EXTINF")
    return if (m3u) leerM3u(texto) else leerCsv(texto)
}
private fun leerM3u(texto: String): List<Entrada> {
    val out = ArrayList<Entrada>(); var info: String? = null; var dur = 0
    for (raw in texto.lineSequence()) {
        val l = raw.trim(); if (l.isEmpty() || l.startsWith("#EXTM3U")) continue
        if (l.startsWith("#EXTINF:")) {
            val r = l.substring(8); val c = r.indexOf(',')
            dur = (r.substring(0, if (c >= 0) c else r.length).trim().toDoubleOrNull() ?: 0.0).toInt().coerceAtLeast(0)
            info = if (c >= 0) r.substring(c + 1).trim() else ""; continue
        }
        if (l.startsWith("#")) continue
        val (art, tit) = separa(if (!info.isNullOrBlank()) info else l.substringAfterLast('/').substringBeforeLast('.').replace('_', ' '))
        out.add(Entrada(tit, art, idDeYoutube(l), dur)); info = null; dur = 0
    }
    return out
}
private fun filasCsv(texto: String, sep: Char): List<List<String>> {
    val filas = ArrayList<List<String>>(); var fila = ArrayList<String>(); val c = StringBuilder(); var q = false; var i = 0
    while (i < texto.length) {
        val ch = texto[i]
        when {
            q && ch == '"' && i + 1 < texto.length && texto[i + 1] == '"' -> { c.append('"'); i++ }
            ch == '"' -> q = !q
            !q && ch == sep -> { fila.add(c.toString().trim()); c.setLength(0) }
            !q && (ch == '\n' || ch == '\r') -> { if (ch == '\n' || c.isNotEmpty() || fila.isNotEmpty()) { fila.add(c.toString().trim()); c.setLength(0); if (fila.any { it.isNotEmpty() }) filas.add(fila); fila = ArrayList() } }
            else -> c.append(ch)
        }
        i++
    }
    if (c.isNotEmpty() || fila.isNotEmpty()) { fila.add(c.toString().trim()); if (fila.any { it.isNotEmpty() }) filas.add(fila) }
    return filas
}
private fun leerCsv(texto: String): List<Entrada> {
    val primera = texto.lineSequence().firstOrNull { it.isNotBlank() } ?: return emptyList()
    val sep = listOf(',', ';', '\t').maxByOrNull { s -> primera.count { it == s } }!!.let { if (primera.count { c -> c == it } == 0) ',' else it }
    var filas = filasCsv(texto, sep); if (filas.isEmpty()) return emptyList()
    fun idx(cab: List<String>, vararg n: String) = cab.indexOfFirst { h -> n.any { h.lowercase() == it } }
    val cab = filas[0].map { it.lowercase() }
    val iT = idx(cab, "titulo", "título", "title", "nombre", "name", "cancion", "canción", "song")
    val iA = idx(cab, "artista", "artist", "cantante", "autor")
    val iUs = cab.indices.filter { cab[it] in setOf("url", "link", "enlace", "id", "videoid", "video_id") }
    val iU = iUs.firstOrNull() ?: -1
    val iD = idx(cab, "duracion_seg", "duracion", "duración", "duration", "seg")
    val conCabecera = iT >= 0 || iA >= 0 || iU >= 0
    if (conCabecera) filas = filas.drop(1)
    return filas.mapNotNull { f ->
        fun g(i: Int) = if (i in f.indices) f[i] else ""
        val t: String; val a: String; val u: String
        if (conCabecera) { t = g(iT); a = g(iA); u = iUs.map { g(it) }.firstOrNull { it.isNotEmpty() } ?: "" }
        else when (f.size) {
            1 -> { val (x, y) = separa(f[0]); val enlace = idDeYoutube(f[0]) != null && !f[0].contains(" - "); t = if (enlace) "" else y; a = if (enlace) "" else x; u = f[0] }
            2 -> { t = f[0]; a = f[1]; u = f[0] }
            else -> { t = f[0]; a = f[1]; u = f[2] }
        }
        val id = idDeYoutube(u) ?: idDeYoutube(t)
        val (a2, t2) = if (a.isEmpty() && t.contains(" - ")) separa(t) else Pair(a, t)
        if (id == null && t2.isBlank()) null else Entrada(t2, a2, id, g(iD).toIntOrNull() ?: 0)
    }
}
