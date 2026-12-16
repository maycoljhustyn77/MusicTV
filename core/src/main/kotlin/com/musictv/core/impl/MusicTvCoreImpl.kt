package com.musictv.core.impl

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import com.musictv.core.PlaybackService
import com.musictv.core.TvPlayer
import com.musictv.core.api.*
import com.musictv.core.lyrics.LyricsSource
import com.musictv.core.lyrics.LyricsStore
import com.musictv.core.lyrics.TitleClean
import com.musictv.core.yt.YoutubeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Núcleo REAL de MusicTV. Paso 1: reproducción (YouTube solo audio con NewPipeExtractor + ExoPlayer), cola, autoplay,
 * búsqueda y relacionados. Paso 2: letras (8 fuentes de internet + la que manda el celular). Guardadas y emparejado
 * con el celular todavía NO están (pasos 3 y 4): esos comandos avisan con el error NOT_READY y no hacen nada más.
 *
 * Hilos: todo el estado se toca SOLO en el hilo principal (los comandos de afuera se pasan al principal si hace falta).
 * Lo lento (leer YouTube) corre en `net` (2 hilos) y vuelve al principal; un contador `gen` descarta respuestas viejas.
 */
class MusicTvCoreImpl(context: Context, override val lowRam: Boolean) : MusicTvCore {

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newFixedThreadPool(2) { r -> Thread(r, "tv-net").apply { isDaemon = true } }
    private val lyricsExec = Executors.newFixedThreadPool(2) { r -> Thread(r, "tv-lyrics-job").apply { isDaemon = true } }
    private val store = LyricsStore(File(app.filesDir, "lyrics"))
    private val clientId: String

    // ---------- flujos que ve la interfaz ----------
    private val _state = MutableStateFlow(PlayerState())
    private val _lyrics = MutableStateFlow(LyricsState())
    private val _pairing = MutableStateFlow(PairingState())
    private val _queue = MutableStateFlow(QueueState())
    private val _saved = MutableStateFlow<List<SavedTrack>>(emptyList())
    private val _storage = MutableStateFlow(StorageInfo(0L, 0L, 0L))
    private val _downloads = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val _events = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override val state: StateFlow<PlayerState> = _state
    override val lyrics: StateFlow<LyricsState> = _lyrics
    override val pairing: StateFlow<PairingState> = _pairing
    override val queue: StateFlow<QueueState> = _queue
    override val saved: StateFlow<List<SavedTrack>> = _saved
    override val storage: StateFlow<StorageInfo> = _storage
    override val downloads: StateFlow<Map<String, Int>> = _downloads
    override val events: SharedFlow<CoreEvent> = _events

    // ---------- estado interno (solo hilo principal) ----------
    private val items = ArrayList<Track>()
    private var index = -1
    private var autoplay = false
    private var volume = 100
    private var wantPlay = false      // lo que el usuario quiere: sonando (true) o pausa (false)
    private var resolving = false     // leyendo YouTube para la canción actual
    private var loaded = false        // el reproductor tiene el audio de la canción actual
    private var relating = false      // buscando relacionados para el autoplay
    private var error: String? = null
    private var gen = 0               // sube con cada canción nueva: respuestas con otro número se descartan
    private var cands: List<YoutubeSource.Candidate> = emptyList()
    private var candIdx = 0
    private var reResolved = false    // ya se volvió a pedir la lista de formatos a YouTube para esta canción
    private var failStreak = 0        // canciones seguidas que fallaron
    private var startMs = 0L          // desde dónde empezar al cargar (y posición mostrada mientras no hay audio)
    private var uiVisible = true
    private var tickPosted = false
    private var idlePosted = false
    private var releasing: TvPlayer? = null
    private var storageLimitMb = 0    // 0 = automático
    private var lyricsGen = 0         // sube con cada búsqueda de letra nueva (o letra del celular): respuestas viejas se descartan
    private var lyricsJob: Future<*>? = null

    private val playerListener = object : TvPlayer.Listener {
        override fun onChanged() {
            val tv = TvPlayer.peek()
            if (loaded && tv != null) {
                // El reproductor también cambia solo (otra app toma el audio, botón de la notificación)
                wantPlay = tv.playWhenReady
                if (tv.isPlaying) failStreak = 0
            }
            publish()
        }

        override fun onEnded() {
            if (loaded) handleEnded()
        }

        override fun onError(networkDown: Boolean, message: String) {
            if (loaded) handlePlayerError(networkDown, message)
        }
    }

    private val tick = Runnable {
        tickPosted = false
        publish()
    }

    private val idleRelease = Runnable {
        idlePosted = false
        if (!uiVisible && !wantPlay) releasePlayer()
    }

    init {
        // Identificador estable de ESTA instalación (LiriQo lo pide) y User-Agent veraz con la versión real
        val prefs = app.getSharedPreferences("musictv_core", Context.MODE_PRIVATE)
        var cid = prefs.getString("client_id", null)
        if (cid == null || cid.length < 16) {
            cid = UUID.randomUUID().toString()
            prefs.edit().putString("client_id", cid).apply()
        }
        clientId = cid
        try {
            val ver = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "0"
            LyricsSource.userAgent = "MusicTV/$ver (Android TV)"
        } catch (e: Exception) {
            Log.w(TAG, "No pude leer la versión de la app", e)
        }
        onMain { refreshStorage() }
    }

    // ===================== reproducción =====================

    override fun play(track: Track) = onMain {
        if (!valid(track)) return@onMain badId()
        items.clear()
        items.add(track)
        index = 0
        startCurrent(0L)
    }

    override fun playList(tracks: List<Track>, startIndex: Int) = onMain {
        val good = tracks.filter { valid(it) }
        if (good.size != tracks.size) emitError(Err.BAD_ID, "Algunas canciones tenían un id inválido y se saltaron.")
        if (good.isEmpty()) return@onMain
        var start = startIndex.coerceIn(0, good.size - 1)
        val list: List<Track>
        if (good.size > MAX_QUEUE) {
            emitError(Err.QUEUE_FULL, "La cola admite $MAX_QUEUE canciones; se recortó la lista.")
            // Ventana de 100 que empieza en la elegida si queda corta; si no, las primeras 100
            if (start >= MAX_QUEUE) {
                list = good.subList(start, minOf(good.size, start + MAX_QUEUE))
                start = 0
            } else {
                list = good.subList(0, MAX_QUEUE)
            }
        } else {
            list = good
        }
        items.clear()
        items.addAll(list)
        index = start
        startCurrent(0L)
    }

    override fun setAutoplay(enabled: Boolean) = onMain {
        autoplay = enabled
        publish()
    }

    // ===================== cola =====================

    override fun enqueue(track: Track) = onMain {
        if (!valid(track)) return@onMain badId()
        if (items.isEmpty()) {
            items.add(track)
            index = 0
            startCurrent(0L)
            return@onMain
        }
        if (items.size >= MAX_QUEUE) return@onMain emitError(Err.QUEUE_FULL, "La cola está llena ($MAX_QUEUE).")
        items.add(track)
        publishQueue()
        publish()
    }

    override fun playNext(track: Track) = onMain {
        if (!valid(track)) return@onMain badId()
        if (items.isEmpty()) {
            items.add(track)
            index = 0
            startCurrent(0L)
            return@onMain
        }
        if (items.size >= MAX_QUEUE) return@onMain emitError(Err.QUEUE_FULL, "La cola está llena ($MAX_QUEUE).")
        items.add((index + 1).coerceIn(0, items.size), track)
        publishQueue()
        publish()
    }

    override fun removeFromQueue(index: Int) = onMain {
        if (index < 0 || index >= items.size) return@onMain
        val wasCurrent = index == this.index
        items.removeAt(index)
        if (index < this.index) this.index--
        if (!wasCurrent) {
            publishQueue()
            publish()
            return@onMain
        }
        // Se quitó la que suena: pasa a la siguiente (que ahora ocupa su lugar), o termina si no había más
        if (index < items.size) {
            this.index = index
            startCurrent(0L)
        } else {
            handleQueueEnd(removedCurrent = true)
        }
    }

    override fun moveInQueue(from: Int, to: Int) = onMain {
        if (from < 0 || from >= items.size || to < 0 || to >= items.size || from == to) return@onMain
        val t = items.removeAt(from)
        items.add(to, t)
        index = when {
            index == from -> to
            from < index && to >= index -> index - 1
            from > index && to <= index -> index + 1
            else -> index
        }
        publishQueue()
        publish()
    }

    override fun playQueueIndex(index: Int) = onMain {
        if (index < 0 || index >= items.size) return@onMain
        this.index = index
        startCurrent(0L)
    }

    override fun clearQueue() = onMain {
        val cur = cur()
        items.clear()
        if (cur != null) {
            items.add(cur)
            index = 0
        } else {
            index = -1
        }
        publishQueue()
        publish()
    }

    // ===================== control =====================

    override fun pause() = onMain {
        wantPlay = false
        if (loaded) TvPlayer.peek()?.pause()
        publish()
    }

    override fun resume() = onMain {
        if (cur() == null) return@onMain
        wantPlay = true
        val tv = TvPlayer.peek()
        when {
            loaded && tv != null && tv.hasMedia -> {
                ensureService()
                tv.play()
                publish()
            }
            resolving -> publish() // al terminar de leer YouTube se carga y suena (wantPlay ya es true)
            else -> startCurrent(startMs) // el reproductor estaba suelto (inactividad) o hubo un error
        }
    }

    override fun seek(sec: Double) = onMain {
        val ms = (sec.coerceAtLeast(0.0) * 1000.0).toLong()
        val tv = TvPlayer.peek()
        if (loaded && tv != null) tv.seekMs(ms) else startMs = ms
        publish()
    }

    override fun next() = onMain {
        if (cur() == null) return@onMain
        if (index + 1 < items.size) {
            index++
            startCurrent(0L)
        } else if (autoplay) {
            fetchRelated(ended = false)
        }
    }

    override fun prev() = onMain {
        if (cur() == null) return@onMain
        val tv = TvPlayer.peek()
        val pos = if (loaded && tv != null) tv.positionMs() else startMs
        if (pos > 3_000L || index <= 0) {
            if (loaded && tv != null) tv.seekMs(0L) else startMs = 0L
            publish()
        } else {
            index--
            startCurrent(0L)
        }
    }

    override fun setVolume(percent: Int) = onMain {
        volume = percent.coerceIn(0, 100)
        TvPlayer.peek()?.setVolume(volume)
        publish()
    }

    override fun setStem(mode: StemMode) = onMain {
        // Paso 4: las partes llegan del celular. Mientras tanto solo existe la canción completa.
        if (mode != StemMode.BOTH) emitError(Err.NOT_FOUND, "Todavía no hay partes separadas para esta canción.")
    }

    // ===================== guardadas, emparejado (pasos 3 y 4: todavía no) =====================

    override fun playSaved(id: String) = onMain { notReady("Guardadas") }
    override fun save(track: Track) = onMain { notReady("Guardadas") }
    override fun cancelSave(id: String) {}
    override fun deleteSaved(id: String) {}

    override fun setStorageLimitMb(mb: Int) = onMain {
        if (mb in intArrayOf(128, 256, 512, 1024)) {
            storageLimitMb = mb
            refreshStorage()
        }
    }

    override fun startPairing() = onMain { notReady("Emparejar con el celular") }
    override fun stopPairing() {}
    override fun revokeDevice(id: String) {}
    override fun revokeAll() {}
    override fun unlockPairing() {}

    // ===================== búsqueda en YouTube =====================

    override suspend fun search(query: String): List<Track> = withContext(Dispatchers.IO) {
        val q = query.trim().take(200)
        if (q.isEmpty()) return@withContext emptyList<Track>()
        try {
            YoutubeSource.search(q, 20).map { toApi(it) }
        } catch (e: YoutubeSource.YtException) {
            throw toCore(e)
        }
    }

    override suspend fun related(track: Track): List<Track> = withContext(Dispatchers.IO) {
        if (!ID_RE.matches(track.id)) throw CoreException(Err.BAD_ID, "Id de video inválido.")
        try {
            YoutubeSource.related(track.id, 20).map { toApi(it) }
        } catch (e: YoutubeSource.YtException) {
            throw toCore(e)
        }
    }

    // ===================== ciclo de vida =====================

    override fun releaseUi() = onMain {
        uiVisible = false
        publish() // apaga el reloj de 500 ms y, si no suena nada, programa soltar el reproductor
    }

    override fun resumeUi() = onMain {
        uiVisible = true
        publish()
    }

    override fun shutdown() = onMain {
        lyricsGen++
        lyricsJob?.cancel(true)
        gen++
        wantPlay = false
        resolving = false
        relating = false
        releasePlayer()
        publish()
    }

    // ===================== motor interno =====================

    private fun cur(): Track? = items.getOrNull(index)

    /**
     * Empieza la canción `items[index]` desde `from` ms: lee YouTube (red), carga el audio y suena.
     * `keepStreak` = es un salto automático tras un fallo: se sigue contando los fallos seguidos; si no, es algo
     * que pidió el usuario (o terminó bien la anterior) y la cuenta empieza de cero.
     */
    private fun startCurrent(from: Long, keepStreak: Boolean = false) {
        val t = cur() ?: return
        if (!keepStreak) failStreak = 0
        gen++
        val g = gen
        error = null
        resolving = true
        loaded = false
        relating = false
        wantPlay = true
        cands = emptyList()
        candIdx = 0
        reResolved = false
        startMs = from
        TvPlayer.peek()?.stopAndClear() // silencia la anterior de una vez
        loadLyrics(t)
        publishQueue()
        publish()
        resolve(t.id, g)
    }

    private fun resolve(id: String, g: Int) {
        net.execute {
            var p: YoutubeSource.Playable? = null
            var err: Throwable? = null
            try {
                p = YoutubeSource.playable(id)
            } catch (e: Throwable) {
                err = e
            }
            val okP = p
            val bad = err
            main.post {
                if (g == gen) {
                    if (okP != null) onResolved(okP) else onResolveFailed(bad ?: IllegalStateException("sin resultado"))
                }
            }
        }
    }

    private fun onResolved(p: YoutubeSource.Playable) {
        cands = p.candidates
        candIdx = 0
        loadCandidate(startMs)
    }

    private fun onResolveFailed(e: Throwable) {
        val ye = e as? YoutubeSource.YtException
        Log.w(TAG, "No pude leer YouTube: ${ye?.code} ${e.javaClass.simpleName}")
        when (ye?.code) {
            "YT_NETWORK" -> failCurrent(Err.NO_NETWORK, ye?.message ?: "No hay conexión.", skip = false)
            // Si YouTube pide verificación, la siguiente canción tampoco va a funcionar: no se salta
            "YT_BLOCKED" -> failCurrent(Err.YT_FAILED, ye?.message ?: "YouTube pidió verificación.", skip = false)
            else -> failCurrent(Err.YT_FAILED, ye?.message ?: "No pude leer YouTube.", skip = true)
        }
    }

    private fun loadCandidate(posMs: Long) {
        val t = cur()
        val c = cands.getOrNull(candIdx)
        if (t == null || c == null) return failCurrent(Err.PLAYBACK_FAILED, "No pude reproducir esa canción.", skip = true)
        val tv = ensurePlayer()
        ensureService()
        startMs = posMs
        tv.load(c.url, c.userAgent, t.title, t.artist, posMs, wantPlay)
        resolving = false
        loaded = true
        publish()
    }

    private fun handlePlayerError(networkDown: Boolean, message: String) {
        Log.w(TAG, "Error del reproductor: $message (formato ${candIdx + 1}/${cands.size})")
        val tv = TvPlayer.peek()
        val pos = tv?.positionMs() ?: 0L
        val g = gen
        if (networkDown) {
            failCurrent(Err.NO_NETWORK, "No hay conexión a internet.", skip = false)
            return
        }
        if (candIdx + 1 < cands.size) {
            candIdx++
            main.post { if (g == gen) loadCandidate(pos) } // fuera del callback del reproductor
            return
        }
        val t = cur()
        if (!reResolved && t != null) {
            // Las URLs de YouTube caducan: se vuelven a pedir una vez y se sigue desde donde iba
            reResolved = true
            YoutubeSource.forget(t.id)
            loaded = false
            resolving = true
            startMs = pos
            publish()
            resolve(t.id, g)
            return
        }
        failCurrent(Err.PLAYBACK_FAILED, "No pude reproducir esa canción.", skip = true)
    }

    /** Marca la canción actual como fallida: avisa, y salta a la siguiente (máximo 3 seguidas) si `skip`. */
    private fun failCurrent(code: String, message: String, skip: Boolean) {
        resolving = false
        loaded = false
        TvPlayer.peek()?.stopAndClear()
        failStreak++
        emitError(code, message)
        if (skip && failStreak < MAX_FAIL_STREAK && index + 1 < items.size) {
            index++
            startCurrent(0L, keepStreak = true)
            return
        }
        wantPlay = false
        error = code
        startMs = 0L
        publish()
    }

    private fun handleEnded() {
        if (index + 1 < items.size) {
            index++
            startCurrent(0L)
        } else if (autoplay) {
            fetchRelated(ended = true)
        } else {
            handleQueueEnd(removedCurrent = false)
        }
    }

    /** No hay más canciones. Si la que suena se quitó de la cola, no queda ninguna actual. */
    private fun handleQueueEnd(removedCurrent: Boolean) {
        relating = false
        wantPlay = false
        resolving = false
        if (removedCurrent) {
            gen++
            loaded = false
            TvPlayer.peek()?.stopAndClear()
            index = -1
            startMs = 0L
            publishQueue()
        } else {
            TvPlayer.peek()?.pause() // así el reproductor y wantPlay quedan de acuerdo
        }
        publish()
    }

    /**
     * Autoplay: trae relacionados de YouTube y los agrega al final. `ended` = terminó la última canción (si no hay nada
     * nuevo se detiene); si no (el usuario tocó "siguiente"), no pasa nada cuando no hay nada nuevo.
     */
    private fun fetchRelated(ended: Boolean) {
        val t = cur() ?: return
        if (relating) return
        relating = true
        if (ended) {
            resolving = true // se muestra "cargando"
            publish()
        }
        val g = gen
        net.execute {
            var found: List<YoutubeSource.Track> = emptyList()
            try {
                found = YoutubeSource.related(t.id, 12)
            } catch (e: Throwable) {
                Log.w(TAG, "Autoplay: no pude traer relacionados (${e.javaClass.simpleName})")
            }
            val list = found
            main.post {
                if (g == gen) {
                    relating = false
                    onRelated(list, ended)
                }
            }
        }
    }

    private fun onRelated(list: List<YoutubeSource.Track>, ended: Boolean) {
        val have = HashSet<String>()
        for (x in items) have.add(x.id)
        val add = ArrayList<Track>()
        for (r in list) if (have.add(r.id)) add.add(toApi(r))
        if (add.isEmpty()) {
            if (ended) handleQueueEnd(removedCurrent = false)
            return
        }
        // Cola llena: se descartan las más viejas (las de antes de la que suena)
        val excess = items.size + add.size - MAX_QUEUE
        if (excess > 0) {
            val drop = minOf(excess, index.coerceAtLeast(0))
            repeat(drop) { items.removeAt(0) }
            index -= drop
        }
        val room = (MAX_QUEUE - items.size).coerceAtLeast(0)
        items.addAll(add.take(room))
        // Si terminó la última y el usuario puso pausa mientras se buscaba, se agregan pero no arranca sola
        if (index + 1 < items.size && (!ended || wantPlay)) {
            index++
            startCurrent(0L)
        } else if (ended) {
            publishQueue()
            handleQueueEnd(removedCurrent = false)
        } else {
            publishQueue()
            publish()
        }
    }

    // ---------- letras ----------

    /**
     * Letra de la canción `t`: primero la que mandó el celular (disco), luego la última de internet (memoria) y si no,
     * se busca en las fuentes. La búsqueda es progresiva: sale "loading", luego la primera con tiempos que llegue y,
     * si más tarde llega una mejor (palabra por palabra), se reemplaza. Todo fuera del hilo principal.
     */
    private fun loadLyrics(t: Track) {
        lyricsGen++
        val g = lyricsGen
        lyricsJob?.cancel(true)
        _lyrics.value = LyricsState(trackId = t.id, level = "loading")
        val title = TitleClean.title(t.title, t.artist)
        lyricsJob = lyricsExec.submit(Runnable {
            try {
                val phone = store.getPhone(t.id)
                if (phone != null) return@Runnable postLyrics(g, t.id, phone)
                val cached = store.getWeb(t.id)
                if (cached != null) return@Runnable postLyrics(g, t.id, cached)
                val q = LyricsSource.Query(title, t.artist, "", t.durationSec.toDouble(), t.id, clientId)
                val res = LyricsSource.find(q) { r -> postLyrics(g, t.id, r) }
                if (res != null) {
                    store.cacheWeb(t.id, res)
                } else {
                    main.post {
                        if (g == lyricsGen && _lyrics.value.level == "loading") _lyrics.value = LyricsState(t.id, "none")
                    }
                }
            } catch (e: InterruptedException) {
                // cambió de canción: nada que hacer
            } catch (e: Throwable) {
                Log.w(TAG, "Letras: falló la búsqueda (${e.javaClass.simpleName})")
                main.post {
                    if (g == lyricsGen && _lyrics.value.level == "loading") _lyrics.value = LyricsState(t.id, "none")
                }
            }
        })
    }

    private fun postLyrics(g: Int, id: String, r: LyricsSource.Result) {
        val st = LyricsStore.toState(id, r)
        main.post { if (g == lyricsGen) _lyrics.value = st }
    }

    /**
     * Letra que manda el celular (lo llama el servidor de emparejado, paso 4; se puede llamar desde cualquier hilo).
     * `format` = "json" | "lrc" (ver CONTRACT-TV 4.3). Devuelve el nivel ("word", "line", "plain") o null si no se pudo leer
     * (el servidor responde LYRICS_BAD). Se guarda en disco y gana siempre sobre las de internet.
     */
    fun onPhoneLyrics(id: String, format: String, text: String): String? {
        if (!ID_RE.matches(id)) return null
        val r = LyricsSource.fromPhone(format, text) ?: return null
        if (!store.putPhone(id, r)) return null
        onMain {
            if (cur()?.id == id) {
                lyricsGen++ // descarta lo que traiga la búsqueda en curso
                lyricsJob?.cancel(true)
                _lyrics.value = LyricsStore.toState(id, r)
            }
            _events.tryEmit(CoreEvent.LyricsReceived(id))
            refreshStorage()
        }
        return r.level
    }

    // ---------- reproductor y servicio ----------

    private fun ensurePlayer(): TvPlayer {
        val p = TvPlayer.get(app)
        if (releasing === p) releasing = null // cambió de idea: no soltarlo
        if (p.listener !== playerListener) p.listener = playerListener
        p.setVolume(volume)
        return p
    }

    private fun ensureService() {
        try {
            app.startService(Intent(app, PlaybackService::class.java))
        } catch (e: Exception) {
            // Android 12+ no deja arrancar servicios desde segundo plano; el audio suena igual, solo sin notificación
            Log.w(TAG, "No pude arrancar el servicio de segundo plano", e)
        }
    }

    /** Suelta el reproductor (buffers y códec) y cierra el servicio. Guarda la posición para poder seguir con resume(). */
    private fun releasePlayer() {
        val p = TvPlayer.peek() ?: return
        if (loaded) startMs = p.positionMs()
        loaded = false
        YoutubeSource.clearCache()
        try {
            app.stopService(Intent(app, PlaybackService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "No pude cerrar el servicio", e)
        }
        // Primero se cierra la sesión del servicio y recién después se suelta el reproductor
        releasing = p
        main.postDelayed({
            if (releasing === p) {
                releasing = null
                p.release()
            }
        }, 1_000L)
    }

    // ---------- publicar estado ----------

    private fun publish() {
        val t = cur()
        val tv = if (loaded) TvPlayer.peek() else null
        val posSec = if (tv != null) tv.positionMs() / 1000.0 else startMs / 1000.0
        val durFromPlayer = if (tv != null) tv.durationMs() / 1000.0 else 0.0
        val dur = if (durFromPlayer > 0.0) durFromPlayer else (t?.durationSec?.toDouble() ?: 0.0)
        _state.value = PlayerState(
            track = t,
            playing = t != null && wantPlay,
            buffering = t != null && (resolving || (tv?.isBuffering == true)),
            positionSec = posSec,
            updatedAtMs = System.currentTimeMillis(),
            durationSec = dur,
            volume = volume,
            stem = StemMode.BOTH,
            stemsAvailable = false,
            queueIndex = index,
            queueSize = items.size,
            autoplay = autoplay,
            error = error
        )
        syncTick()
        syncIdle()
    }

    private fun publishQueue() {
        _queue.value = QueueState(items.toList(), index)
    }

    /** Reloj de 500 ms: solo con la pantalla a la vista y sonando. */
    private fun syncTick() {
        val need = uiVisible && wantPlay && loaded
        if (need && !tickPosted) {
            tickPosted = true
            main.postDelayed(tick, TICK_MS)
        } else if (!need && tickPosted) {
            main.removeCallbacks(tick)
            tickPosted = false
        }
    }

    /** Sin pantalla y en pausa: a los 60 s se suelta el reproductor. */
    private fun syncIdle() {
        val need = !uiVisible && !wantPlay && releasing == null && TvPlayer.peek() != null
        if (need && !idlePosted) {
            idlePosted = true
            main.postDelayed(idleRelease, IDLE_RELEASE_MS)
        } else if (!need && idlePosted) {
            main.removeCallbacks(idleRelease)
            idlePosted = false
        }
    }

    private fun refreshStorage() {
        try {
            val free = StatFs(app.filesDir.path).availableBytes
            val limit = if (storageLimitMb > 0) storageLimitMb * 1_048_576L else minOf(512L * 1_048_576L, free / 5)
            _storage.value = StorageInfo(store.bytes(), limit, free)
        } catch (e: Exception) {
            Log.w(TAG, "No pude leer el espacio libre", e)
        }
    }

    // ---------- utilidades ----------

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun valid(t: Track) = ID_RE.matches(t.id) && (t.source == "youtube" || t.source == "offline")

    private fun badId() = emitError(Err.BAD_ID, "Id de canción inválido.")

    private fun notReady(what: String) = emitError(Err.NOT_READY, "$what: todavía no está listo en esta versión.")

    private fun emitError(code: String, message: String) {
        _events.tryEmit(CoreEvent.Error(code, message))
    }

    private fun toApi(t: YoutubeSource.Track) = Track(
        source = "youtube",
        id = t.id,
        title = t.title,
        artist = t.artist,
        durationSec = t.durationSec.toInt(),
        thumbnailUrl = t.thumbnailUrl.ifBlank { null }
    )

    private fun toCore(e: YoutubeSource.YtException): CoreException =
        if (e.code == "YT_NETWORK") CoreException(Err.NO_NETWORK, e.message ?: "No hay conexión.")
        else CoreException(Err.YT_FAILED, e.message ?: "No pude leer YouTube.")

    private companion object {
        const val TAG = "MusicTV"
        const val MAX_QUEUE = 100
        const val MAX_FAIL_STREAK = 3
        const val TICK_MS = 500L
        const val IDLE_RELEASE_MS = 60_000L
        val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
