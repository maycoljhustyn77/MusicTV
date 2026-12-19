package com.musictv.core.saved

import com.musictv.core.api.Track
import com.musictv.core.yt.YoutubeSource
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Canciones guardadas en la tele (Guardadas). Basado en el OfflineStore del celular (descarga en trozos, ya probado ahí),
 * ajustado a la tele: sin carátulas (la interfaz no las usa), 3 conexiones, límite de espacio y piso de espacio libre.
 *
 * Archivos por canción, todos en la carpeta `dir` y con el id de YouTube validado como nombre:
 *   `<id>.audio`        el audio (m4a/webm tal cual lo da YouTube)
 *   `<id>.json`         los datos (se escribe AL FINAL: la canción "existe" solo cuando la descarga terminó completa)
 *   `<id>.lyrics.json`  letra guardada junto a la canción (opcional)
 *   `<id>.cover`        la miniatura tal cual se bajó (jpg/webp, ≤ 200 KB; opcional): así Guardadas tiene portadas sin internet
 *   `<id>.voice` / `<id>.music`  partes separadas que manda el celular (paso 4; opcionales)
 * Mientras baja hay `<id>.part` y `<id>.parts` (qué trozos llegaron). Si se cancela, todo eso se borra.
 * Todo hace disco y red: llamarlo fuera del hilo principal.
 *
 * @param minFreeBytes la tele nunca debe quedar con menos espacio libre que esto.
 * @param canFit el núcleo decide si caben `n` bytes más dentro del límite de Guardadas.
 */
class SavedStore(
    private val dir: File,
    private val minFreeBytes: Long,
    /** Baja la miniatura de una canción (bytes) o null. Se puede cambiar en pruebas. */
    private val fetchCover: (String) -> ByteArray? = { com.musictv.core.thumb.ThumbCache.download(it) },
    private val canFit: (Long) -> Boolean
) {

    data class Item(
        val id: String,
        val title: String,
        val artist: String,
        val durationSec: Int,
        val thumbnailUrl: String,
        /** Tamaño del audio. */
        val audioBytes: Long,
        /** Audio + letra + partes separadas. */
        val totalBytes: Long,
        val savedAt: Long,
        val hasLyrics: Boolean,
        val hasStems: Boolean,
        val hasCover: Boolean = false
    )

    open class DownloadException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** No hay lugar: se pasó el límite de Guardadas o la tele quedaría con muy poco espacio libre. Se corta de una vez. */
    class NoSpaceException : DownloadException("no hay espacio suficiente en la tele (o se pasó el límite de Guardadas)")

    /** Se cortó a propósito. (Los tiempos de espera agotados NO son esto.) */
    class CancelledException : IOException("cancelado")

    /** Un trozo falló y se cortan los demás (interno; el error de verdad es otro). */
    private class AbortedException : IOException("abortado")

    /** Para cancelar una descarga desde otro hilo: corta las conexiones abiertas de golpe. */
    class CancelToken {
        @Volatile
        var cancelled = false
            private set
        private val conns: MutableSet<HttpURLConnection> = ConcurrentHashMap.newKeySet<HttpURLConnection>()

        fun cancel() {
            cancelled = true
            for (c in conns) quietly(c)
        }

        fun register(c: HttpURLConnection) {
            conns.add(c)
            if (cancelled) quietly(c)
        }

        fun unregister(c: HttpURLConnection) {
            conns.remove(c)
        }

        fun check() {
            if (cancelled || Thread.currentThread().isInterrupted) throw CancelledException()
        }

        private fun quietly(c: HttpURLConnection) {
            try {
                c.disconnect()
            } catch (e: Exception) {
                // ya estaba cerrada
            }
        }
    }

    init {
        dir.mkdirs()
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { f ->
            val n = f.name
            if ((n.endsWith(".part") || n.endsWith(".parts") || n.endsWith(".parts.tmp")) && now - f.lastModified() > STALE_PART_MS) {
                f.delete() // descarga a medias que nadie terminó
            } else if (STEM_RE.matches(n) && !File(dir, n.substringBefore('.') + ".json").isFile && now - f.lastModified() > STALE_STEM_MS) {
                f.delete() // partes separadas de una canción que nunca se guardó y hace rato que no se usa
            } else if ((n.endsWith(".cover") || n.endsWith(".cover.tmp")) && !File(dir, n.substringBefore('.') + ".json").isFile && now - f.lastModified() > 60_000L) {
                f.delete() // miniatura de una canción que no llegó a guardarse
            } else if (n.endsWith(".audio") && !File(dir, n.removeSuffix(".audio") + ".json").isFile && now - f.lastModified() > 60_000L) {
                f.delete() // audio sin datos: la app se cerró justo al terminar
            }
        }
    }

    fun audioFile(id: String) = File(dir, "$id.audio")
    private fun metaFile(id: String) = File(dir, "$id.json")
    private fun lyricsFile(id: String) = File(dir, "$id.lyrics.json")
    private fun coverFile(id: String) = File(dir, "$id.cover")
    fun stemFile(id: String, part: String) = File(dir, "$id.$part") // part = "voice" | "music" (validado por quien llama)
    /** Archivo temporal de una parte separada que se está recibiendo. */
    fun stemPartFile(id: String, part: String) = File(dir, "$id.$part.part")
    private fun partFile(id: String) = File(dir, "$id.part")
    private fun stateFile(id: String) = File(dir, "$id.parts")

    /** La carpeta de las letras guardadas junto a canciones (la usa LyricsStore). */
    fun lyricsDir(): File = dir

    fun get(id: String): Item? {
        if (!isValidId(id)) return null
        val audio = audioFile(id)
        val meta = metaFile(id)
        if (!audio.isFile || !meta.isFile) return null
        return try {
            val j = JSONObject(meta.readText(Charsets.UTF_8))
            val voice = stemFile(id, "voice")
            val music = stemFile(id, "music")
            val lyr = lyricsFile(id)
            val cov = coverFile(id)
            Item(
                id = id,
                title = j.optString("title", ""),
                artist = j.optString("artist", ""),
                durationSec = j.optInt("durationSec", 0),
                thumbnailUrl = j.optString("thumbnailUrl", ""),
                audioBytes = audio.length(),
                totalBytes = audio.length() + meta.length() + (if (lyr.isFile) lyr.length() else 0L) + (if (cov.isFile) cov.length() else 0L) +
                    (if (voice.isFile) voice.length() else 0L) + (if (music.isFile) music.length() else 0L),
                savedAt = j.optLong("savedAt", 0L),
                hasLyrics = lyr.isFile,
                hasStems = voice.isFile && music.isFile,
                hasCover = cov.isFile
            )
        } catch (e: Exception) {
            null // json dañado: se ignora
        }
    }

    /** Todas las canciones guardadas completas, la más nueva primero. */
    fun list(): List<Item> {
        val names = dir.list() ?: return emptyList()
        return names
            .filter { it.endsWith(".json") && !it.endsWith(".lyrics.json") }
            .mapNotNull { get(it.removeSuffix(".json")) }
            .sortedByDescending { it.savedAt }
    }

    /** Espacio que ocupa todo lo de Guardadas (incluye una descarga en curso). */
    fun usedBytes(): Long = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun delete(id: String) {
        if (!isValidId(id)) return
        for (f in listOf(audioFile(id), metaFile(id), lyricsFile(id), coverFile(id), File(dir, "$id.cover.tmp"), stemFile(id, "voice"), stemFile(id, "music"), stemPartFile(id, "voice"), stemPartFile(id, "music"), partFile(id), stateFile(id))) f.delete()
    }

    /** Borra solo lo de una descarga a medias. */
    fun deletePartial(id: String) {
        if (!isValidId(id)) return
        partFile(id).delete()
        stateFile(id).delete()
        File(dir, "$id.parts.tmp").delete()
    }

    fun putLyrics(id: String, json: String): Boolean {
        if (!isValidId(id) || metaFile(id).isFile.not()) return false
        return try {
            val tmp = File(dir, "$id.lyrics.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            val f = lyricsFile(id)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) { tmp.delete(); return false }
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    /** Guarda la miniatura de una canción YA guardada. false si no cabe, es demasiado grande/vacía o no hay canción. */
    fun putCover(id: String, bytes: ByteArray): Boolean {
        if (!isValidId(id) || !metaFile(id).isFile) return false
        if (bytes.isEmpty() || bytes.size > MAX_COVER_BYTES || !roomFor(bytes.size.toLong())) return false
        return try {
            val tmp = File(dir, "$id.cover.tmp")
            tmp.writeBytes(bytes)
            val f = coverFile(id)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) { tmp.delete(); return false }
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    fun hasCover(id: String): Boolean = isValidId(id) && coverFile(id).isFile

    fun getCoverBytes(id: String): ByteArray? {
        if (!isValidId(id)) return null
        val f = coverFile(id)
        return try {
            if (f.isFile && f.length() in 1..MAX_COVER_BYTES.toLong()) f.readBytes() else null
        } catch (e: IOException) {
            null
        }
    }

    fun getLyricsJson(id: String): String? {
        if (!isValidId(id)) return null
        val f = lyricsFile(id)
        return try {
            if (f.isFile && f.length() <= 1_000_000L) f.readText(Charsets.UTF_8) else null
        } catch (e: IOException) {
            null
        }
    }

    /** ¿Cabe `n` bytes más (límite de Guardadas y piso de espacio libre)? */
    fun hasRoom(n: Long): Boolean = roomFor(n)

    /**
     * Las partes separadas de canciones que NO están guardadas (solo se oyeron por internet) ocupan lugar pero no salen
     * en la lista: se conservan las de las `keep` canciones más recientes y el resto se borra.
     */
    fun trimOrphanStems(keep: Int) {
        val files = dir.listFiles() ?: return
        val byId = HashMap<String, MutableList<File>>()
        for (f in files) {
            if (!STEM_RE.matches(f.name)) continue
            val id = f.name.substringBefore('.')
            if (File(dir, "$id.json").isFile) continue
            byId.getOrPut(id) { ArrayList() }.add(f)
        }
        if (byId.size <= keep) return
        val ordered = byId.entries.sortedByDescending { e -> e.value.maxOf { it.lastModified() } }
        for (e in ordered.drop(keep)) for (f in e.value) f.delete()
    }

    private fun roomFor(n: Long): Boolean = n <= dir.usableSpace - minFreeBytes && canFit(n)

    /**
     * Baja el audio probando los streams en orden (igual que al reproducir) y guarda los datos.
     * `onProgress` recibe 0..100 (solo si el servidor dice el tamaño).
     * Lanza NoSpaceException (sin lugar / límite), DownloadException (ningún formato sirvió) o CancelledException.
     * Si algo falla o se cancela no queda nada a medias.
     */
    fun download(track: Track, p: YoutubeSource.Playable, token: CancelToken, onProgress: (Int) -> Unit): Item {
        val id = track.id
        require(isValidId(id)) { "id inválido" }
        val part = partFile(id)
        val state = stateFile(id)
        var last: IOException? = null
        var ok = false
        try {
            for (c in p.candidates) {
                try {
                    fetchRanged(c.url, c.userAgent, part, state, token, onProgress)
                    ok = true
                    break
                } catch (e: NoSpaceException) {
                    throw e // sin espacio no tiene sentido probar otro formato
                } catch (e: CancelledException) {
                    throw e
                } catch (e: IOException) {
                    // incluye los tiempos de espera agotados: se prueba el siguiente formato
                    part.delete()
                    state.delete()
                    last = e
                }
            }
            if (!ok) throw DownloadException("No pude bajar el audio (${last?.message ?: "sin detalle"}).", last)
            token.check()
            val audio = audioFile(id)
            audio.delete()
            if (!part.renameTo(audio)) throw DownloadException("No pude guardar el archivo en la tele.")
            state.delete()

            val j = JSONObject()
            j.put("title", track.title.ifBlank { p.track.title })
            j.put("artist", track.artist.ifBlank { p.track.artist })
            val dur = if (track.durationSec > 0) track.durationSec else p.track.durationSec.toInt()
            j.put("durationSec", dur)
            j.put("thumbnailUrl", track.thumbnailUrl ?: p.track.thumbnailUrl)
            j.put("savedAt", System.currentTimeMillis())
            metaFile(id).writeText(j.toString(), Charsets.UTF_8)
            // la miniatura es un extra: si no se baja, la canción queda guardada igual (se intentará de nuevo al mostrarla con internet)
            val thumb = track.thumbnailUrl ?: p.track.thumbnailUrl
            if (thumb.isNotBlank()) {
                try {
                    token.check()
                    val b = fetchCover(thumb)
                    if (b != null) putCover(id, b)
                } catch (e: CancelledException) {
                    throw e
                } catch (e: Exception) {
                    // sin miniatura
                }
            }
            return get(id) ?: throw DownloadException("No pude guardar los datos del audio.")
        } catch (t: Throwable) {
            part.delete()
            state.delete()
            audioFile(id).delete()
            metaFile(id).delete()
            throw t
        }
    }

    /** Bajada normal por una sola conexión (la carátula, o un servidor que no entiende trozos). */
    private fun fetchTo(url: String, userAgent: String, target: File, token: CancelToken, onProgress: (Int) -> Unit) {
        token.check()
        val conn = URL(url).openConnection() as HttpURLConnection
        token.register(conn)
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", userAgent)
            // sin compresión: así el tamaño que dice el servidor es el de verdad y se puede comprobar
            conn.setRequestProperty("Accept-Encoding", "identity")
            val code = conn.responseCode
            if (code != 200) throw DownloadException("el servidor respondió HTTP $code")
            val total = conn.contentLengthLong
            if (total > 0 && !roomFor(total)) throw NoSpaceException()
            var written = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        token.check()
                        val n = try {
                            input.read(buf)
                        } catch (e: IOException) {
                            if (token.cancelled) throw CancelledException()
                            throw e
                        }
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        if (total > 0) {
                            val pct = (written * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (total > 0 && written != total) throw DownloadException("la descarga quedó incompleta")
            if (written == 0L) throw DownloadException("el archivo llegó vacío")
        } finally {
            token.unregister(conn)
            conn.disconnect()
        }
    }

    // ---------- Descarga en trozos (hito 8) ----------

    private class State(val total: Long, val done: MutableSet<Int>)

    private fun chunkLen(i: Int, total: Long): Long = minOf(CHUNK, total - i * CHUNK)

    private fun open(url: String, userAgent: String, from: Long, to: Long): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", userAgent)
        c.setRequestProperty("Accept-Encoding", "identity")
        c.setRequestProperty("Range", "bytes=$from-$to")
        return c
    }

    /** "bytes 0-1048575/5234567" -> 5234567 */
    private fun totalFromContentRange(h: String?): Long? {
        val t = h?.substringAfterLast('/', "")?.trim() ?: return null
        return t.toLongOrNull()?.takeIf { it > 0 }
    }

    private fun readState(state: File, part: File, total: Long): State? {
        if (!state.isFile || !part.isFile || part.length() != total) return null
        try {
            val lines = state.readText().split('\n')
            val head = lines[0].split(',')
            if (head[0].toLong() != total || head[1].toLong() != CHUNK) return null
            val done = HashSet<Int>()
            val nChunks = ((total + CHUNK - 1) / CHUNK).toInt()
            if (lines.size > 1 && lines[1].isNotBlank()) {
                for (x in lines[1].split(',')) {
                    val i = x.trim().toInt()
                    if (i in 0 until nChunks) done.add(i)
                }
            }
            return State(total, done)
        } catch (e: Exception) {
            return null // archivo de estado dañado: se empieza de cero
        }
    }

    private fun writeState(state: File, total: Long, done: Set<Int>) {
        try {
            // se escribe aparte y se renombra: si matan el proceso a mitad, nunca queda una lista cortada
            val tmp = File(state.path + ".tmp")
            tmp.writeText("$total,$CHUNK\n" + done.sorted().joinToString(","))
            if (!tmp.renameTo(state)) {
                state.delete()
                tmp.renameTo(state)
            }
        } catch (e: IOException) {
            // si no se puede anotar, solo se pierde la posibilidad de reanudar
        }
    }

    /** Lee `len` bytes de la respuesta y los escribe en `ch` desde `start`. Devuelve cuántos llegaron. */
    private fun pump(
        conn: HttpURLConnection,
        ch: FileChannel,
        start: Long,
        len: Long,
        token: CancelToken,
        failed: AtomicBoolean?,
        onBytes: (Int) -> Unit
    ): Long {
        var pos = start
        val end = start + len
        conn.inputStream.use { input ->
            val buf = ByteArray(64 * 1024)
            while (pos < end) {
                token.check()
                if (failed != null && failed.get()) throw AbortedException()
                val n = input.read(buf, 0, minOf(buf.size.toLong(), end - pos).toInt())
                if (n < 0) break
                val bb = ByteBuffer.wrap(buf, 0, n)
                var p = pos
                while (bb.hasRemaining()) p += ch.write(bb, p)
                pos += n
                onBytes(n)
            }
        }
        return pos - start
    }

    private fun looksLikeNoSpace(e: IOException): Boolean {
        val m = e.message ?: return false
        return m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true)
    }

    private fun fetchChunk(
        i: Int,
        total: Long,
        url: String,
        userAgent: String,
        ch: FileChannel,
        token: CancelToken,
        failed: AtomicBoolean,
        active: MutableSet<HttpURLConnection>,
        bump: (Long) -> Unit
    ) {
        val start = i * CHUNK
        val len = chunkLen(i, total)
        var attempt = 0
        while (true) {
            token.check()
            if (failed.get()) throw AbortedException()
            var counted = 0L
            val c = open(url, userAgent, start, start + len - 1)
            token.register(c)
            active.add(c)
            try {
                val code = c.responseCode
                if (code != 206) throw DownloadException("el servidor respondió HTTP $code")
                if (c.getHeaderField("Content-Range")?.startsWith("bytes $start-") != true) {
                    throw DownloadException("el servidor devolvió otro trozo")
                }
                val got = pump(c, ch, start, len, token, failed) { n ->
                    counted += n
                    bump(n.toLong())
                }
                if (got != len) throw DownloadException("trozo incompleto")
                return
            } catch (e: IOException) {
                bump(-counted)
                if (e is NoSpaceException || e is CancelledException || e is AbortedException) throw e
                if (looksLikeNoSpace(e)) throw NoSpaceException()
                if (token.cancelled) throw CancelledException()
                if (failed.get()) throw AbortedException()
                attempt++
                if (attempt >= CHUNK_TRIES) throw e
                try {
                    Thread.sleep(300L * attempt)
                } catch (ie: InterruptedException) {
                    throw CancelledException()
                }
            } finally {
                token.unregister(c)
                active.remove(c)
                c.disconnect()
            }
        }
    }

    /**
     * Baja el audio en trozos de 1 MB con 4 conexiones a la vez (YouTube frena cada conexión por separado,
     * así que varias juntas suelen ir más rápido). Anota qué trozos llegaron para poder reanudar.
     * Si el servidor no entiende trozos (responde 200 en vez de 206) se baja de la forma normal.
     */
    private fun fetchRanged(
        url: String,
        userAgent: String,
        part: File,
        stateFile: File,
        token: CancelToken,
        onProgress: (Int) -> Unit
    ) {
        token.check()
        val probe = open(url, userAgent, 0L, CHUNK - 1)
        token.register(probe)
        var channelOwner: RandomAccessFile? = null
        try {
            val code = probe.responseCode
            if (code == 200) {
                probe.disconnect()
                stateFile.delete()
                part.delete()
                fetchTo(url, userAgent, part, token, onProgress)
                return
            }
            if (code != 206) throw DownloadException("el servidor respondió HTTP $code")
            val total = totalFromContentRange(probe.getHeaderField("Content-Range"))
                ?: throw DownloadException("el servidor no dijo el tamaño del audio")

            var st = readState(stateFile, part, total)
            if (st == null) {
                part.delete()
                stateFile.delete()
                st = State(total, HashSet())
            }
            val done: MutableSet<Int> = st.done
            val nChunks = ((total + CHUNK - 1) / CHUNK).toInt()

            var doneBytes = 0L
            for (i in done) doneBytes += chunkLen(i, total)
            if (!roomFor(total - doneBytes)) throw NoSpaceException()

            val raf = RandomAccessFile(part, "rw")
            channelOwner = raf
            if (raf.length() != total) raf.setLength(total)
            val ch = raf.channel

            val counter = AtomicLong(doneBytes)
            val lastPct = AtomicInteger(-1)
            val report = {
                val pct = (counter.get() * 100 / total).toInt().coerceIn(0, 100)
                while (true) {
                    val l = lastPct.get()
                    if (pct <= l) break
                    if (lastPct.compareAndSet(l, pct)) {
                        onProgress(pct)
                        break
                    }
                }
            }
            val bump: (Long) -> Unit = { n ->
                counter.addAndGet(n)
                report()
            }
            report()

            val lock = Any()
            // Trozo 0: ya viene en la respuesta de la sonda (si no estaba bajado de antes)
            if (0 !in done) {
                var c0 = 0L
                try {
                    val got = pump(probe, ch, 0L, chunkLen(0, total), token, null) { n ->
                        c0 += n
                        bump(n.toLong())
                    }
                    if (got != chunkLen(0, total)) throw DownloadException("trozo incompleto")
                } catch (e: IOException) {
                    if (token.cancelled) throw CancelledException()
                    if (looksLikeNoSpace(e)) throw NoSpaceException()
                    throw e
                }
                synchronized(lock) {
                    done.add(0)
                    writeState(stateFile, total, done)
                }
            }
            probe.disconnect()

            val pending = (0 until nChunks).filter { it !in done }
            if (pending.isNotEmpty()) {
                val failed = AtomicBoolean(false)
                val active: MutableSet<HttpURLConnection> = ConcurrentHashMap.newKeySet<HttpURLConnection>()
                val pool = Executors.newFixedThreadPool(minOf(PARALLEL, pending.size))
                val cs = ExecutorCompletionService<Unit>(pool)
                var firstError: Throwable? = null
                try {
                    for (i in pending) {
                        cs.submit(Callable<Unit> {
                            fetchChunk(i, total, url, userAgent, ch, token, failed, active, bump)
                            synchronized(lock) {
                                done.add(i)
                                writeState(stateFile, total, done)
                            }
                        })
                    }
                    for (k in pending.indices) {
                        val f = cs.take()
                        try {
                            f.get()
                        } catch (e: ExecutionException) {
                            val cause = e.cause ?: e
                            if (firstError == null && cause !is AbortedException) firstError = cause
                            if (!failed.getAndSet(true)) {
                                for (c in active.toList()) {
                                    try {
                                        c.disconnect()
                                    } catch (x: Exception) {
                                        // ya estaba cerrada
                                    }
                                }
                            }
                        }
                    }
                } catch (e: InterruptedException) {
                    failed.set(true)
                    for (c in active.toList()) {
                        try {
                            c.disconnect()
                        } catch (x: Exception) {
                            // ya estaba cerrada
                        }
                    }
                    if (firstError == null) firstError = CancelledException()
                } finally {
                    pool.shutdownNow()
                    try {
                        pool.awaitTermination(5, TimeUnit.SECONDS)
                    } catch (e: InterruptedException) {
                        // seguimos: ya se cortó todo
                    }
                }
                val err = firstError
                if (err != null) throw err
            }
            if (done.size != nChunks) throw DownloadException("la descarga quedó incompleta")
            if (part.length() != total) throw DownloadException("el archivo no quedó del tamaño esperado")
        } finally {
            token.unregister(probe)
            probe.disconnect()
            try {
                channelOwner?.close()
            } catch (e: IOException) {
                // nada
            }
        }
    }

    companion object {
        private const val CHUNK = 1L * 1024 * 1024 // tamaño de cada trozo
        private const val PARALLEL = 3 // conexiones a la vez por descarga (la tele tiene 4 núcleos flojos)
        private const val CHUNK_TRIES = 3 // intentos por trozo antes de rendirse con ese formato
        private const val MAX_COVER_BYTES = 200 * 1024
        private const val STALE_PART_MS = 24L * 60 * 60 * 1000
        private const val STALE_STEM_MS = 7L * 24 * 60 * 60 * 1000
        private val STEM_RE = Regex("^[A-Za-z0-9_-]{11}\\.(voice|music)$")
        private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")

        /** Solo ids de YouTube de 11 caracteres: así nadie puede colar rutas raras en el nombre del archivo. */
        fun isValidId(id: String): Boolean = ID_RE.matches(id)
    }
}
