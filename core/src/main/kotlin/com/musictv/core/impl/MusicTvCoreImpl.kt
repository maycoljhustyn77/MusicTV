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
import com.musictv.core.pair.DeviceStore
import com.musictv.core.pair.NsdAnnouncer
import com.musictv.core.pair.PairingHub
import com.musictv.core.saved.SavedStore
import com.musictv.core.saved.StemReceiver
import com.musictv.core.thumb.ThumbCache
import com.musictv.core.translate.HttpTransport
import com.musictv.core.translate.TranslationStore
import com.musictv.core.translate.Translator
import com.musictv.core.yt.StreamProbe
import com.musictv.core.yt.YoutubeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Núcleo REAL de MusicTV. Paso 1: reproducción (YouTube solo audio con NewPipeExtractor + ExoPlayer), cola, autoplay,
 * búsqueda y relacionados. Paso 2: letras (8 fuentes de internet + la que manda el celular). Paso 3: Guardadas
 * (bajar el audio a la tele con límite de espacio y oírlo sin internet). El emparejado con el celular todavía NO
 * está (paso 4): esos comandos avisan con el error NOT_READY y no hacen nada más.
 *
 * Hilos: todo el estado se toca SOLO en el hilo principal (los comandos de afuera se pasan al principal si hace falta).
 * Lo lento (leer YouTube) corre en `net` (2 hilos) y vuelve al principal; un contador `gen` descarta respuestas viejas.
 */
class MusicTvCoreImpl(
    context: Context,
    override val lowRam: Boolean,
    private val translator: Translator = Translator(HttpTransport())
) : MusicTvCore {

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newFixedThreadPool(2) { r -> Thread(r, "tv-net").apply { isDaemon = true } }
    private val lyricsExec = Executors.newFixedThreadPool(2) { r -> Thread(r, "tv-lyrics-job").apply { isDaemon = true } }
    private val devices = DeviceStore(File(app.filesDir, "pair/devices.json"))
    private lateinit var hub: PairingHub
    private val nsd = NsdAnnouncer(app)
    private var stemWanted = StemMode.BOTH   // lo que eligió el usuario (se mantiene entre canciones que tengan la parte)
    private var stemActive = StemMode.BOTH   // lo que suena ahora
    private var curStems = false             // la canción actual tiene voz y música separadas
    private var playingStem = false          // lo que suena es un archivo de parte separada
    private var pairingUi = false          // la pantalla "Emparejar" está abierta
    private var pairTickPosted = false
    private val thumbs = ThumbCache(
        if (lowRam) 4 * 1024 * 1024 else 6 * 1024 * 1024,
        local = { url -> savedIdForCover(url)?.let { savedStore.getCoverBytes(it) } },
        onFetched = { url, bytes -> storeCoverIfSaved(url, bytes) }
    )
    private val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "tv-disk").apply { isDaemon = true } }
    private val dlExec = Executors.newSingleThreadExecutor { r -> Thread(r, "tv-download").apply { isDaemon = true } } // una descarga a la vez
    private val tokens = ConcurrentHashMap<String, SavedStore.CancelToken>()
    @Volatile
    private var storageLimitMb = 0    // 0 = automático
    private val savedStore = SavedStore(File(app.filesDir, "saved"), MIN_FREE_BYTES) { extra -> usedTotal() + extra <= limitBytes() }
    private val store = LyricsStore(File(app.filesDir, "lyrics"), savedStore)
    private val stemRx = StemReceiver(savedStore, { id, _, both -> onMain { onStemStored(id, both) } })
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
    private val _translation = MutableStateFlow(TranslationState())

    override val state: StateFlow<PlayerState> = _state
    override val lyrics: StateFlow<LyricsState> = _lyrics
    override val pairing: StateFlow<PairingState> = _pairing
    override val queue: StateFlow<QueueState> = _queue
    override val saved: StateFlow<List<SavedTrack>> = _saved
    override val storage: StateFlow<StorageInfo> = _storage
    override val downloads: StateFlow<Map<String, Int>> = _downloads
    override val events: SharedFlow<CoreEvent> = _events
    override val translation: StateFlow<TranslationState> = _translation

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
    private var resolveRetried = false  // ya se reintentó en silencio la lectura de YouTube de esta canción
    private var warmed = false            // ya se calentó YouTube en este arranque
    private val failNotes = ArrayList<String>() // qué falló en esta canción (código HTTP por formato), para el aviso de error
    @Volatile private var probeNote = ""   // resultado de la prueba de diagnóstico del 403 (StreamProbe)
    private var probeStarted = false       // ya se lanzó la prueba para esta canción
    private var reResolved = false    // ya se volvió a pedir la lista de formatos a YouTube para esta canción
    private var failStreak = 0        // canciones seguidas que fallaron
    private var startMs = 0L          // desde dónde empezar al cargar (y posición mostrada mientras no hay audio)
    private var uiVisible = true
    private var tickPosted = false
    private var idlePosted = false
    private var releasing: TvPlayer? = null
    private var playingLocal = false  // la canción actual suena desde un archivo guardado en la tele
    private var lyricsGen = 0         // sube con cada búsqueda de letra nueva (o letra del celular): respuestas viejas se descartan
    private var lyricsJob: Future<*>? = null

    // traducción de letras (solo hilo principal, salvo `trExec`)
    private val trExec = Executors.newSingleThreadExecutor { r -> Thread(r, "tv-translate").apply { isDaemon = true } }
    private val trStore = TranslationStore(File(app.filesDir, "translations"))
    private var trEnabled = false
    private var trKey: String? = null
    private var trModel: String? = null
    private var trGen = 0                 // sube con cada pedido nuevo: respuestas con otro número se descartan
    private var trWorkKey: String? = null // "<id>:<huella>" de la letra que ya se está traduciendo o ya está traducida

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

    /** Trae el estado de emparejado del servidor (hilo de disco) y lo publica (hilo principal). */
    private fun syncPairing() {
        ioExec.execute {
            try {
                val snap = hub.snapshot()
                main.post {
                    _pairing.value = snap
                    publish() // cambió cuántos celulares hay: el reloj de 500 ms puede tener que arrancar o parar
                    if ((pairingUi || snap.lockedForSec > 0) && !pairTickPosted) {
                        pairTickPosted = true
                        main.postDelayed(pairTick, 1_000L)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "No pude leer el emparejado", e)
            }
        }
    }

    private val pairTick = Runnable {
        pairTickPosted = false
        ioExec.execute { try { hub.tick() } catch (_: Exception) {} }
        syncPairing()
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
        val tvName = "MusicTV-" + cid.replace("-", "").take(4).lowercase()
        hub = PairingHub(
            store = devices, core = this, tvName = tvName,
            lyrics = { id, f, t -> onPhoneLyrics(id, f, t) },
            onChange = { syncPairing() },
            onEvent = { _events.tryEmit(it) },
            stems = stemRx
        )
        // Un ratito después de abrir, se "calienta" YouTube en segundo plano para que la primera canción no salga con error
        main.postDelayed({
            if (!warmed) {
                warmed = true
                net.execute { YoutubeSource.warmUp() }
            }
        }, WARM_UP_DELAY_MS)
        // El servidor queda abierto mientras la app viva (así los celulares ya emparejados reconectan solos)
        ioExec.execute {
            val e = hub.start()
            if (e == null) nsd.register(tvName, hub.port())
            syncPairing()
        }
        trEnabled = prefs.getBoolean("tr_on", false)
        trKey = prefs.getString("gemini_key", null)?.takeIf { KEY_RE.matches(it) }
        trModel = prefs.getString("tr_model", null)?.takeIf { MODEL_RE.matches(it) }
        // Cada vez que cambia la letra de la pantalla, se revisa si hay que traducirla
        CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).launch {
            _lyrics.collect { onMain { refreshTranslation(false) } }
        }
        val lim = prefs.getInt("storage_mb", 0)
        storageLimitMb = if (lim in STORAGE_OPTIONS) lim else 0
        try {
            val ver = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "0"
            LyricsSource.userAgent = "MusicTV/$ver (Android TV)"
        } catch (e: Exception) {
            Log.w(TAG, "No pude leer la versión de la app", e)
        }
        onMain { refreshSaved() }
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
        val t = cur()
        if (t == null) { // sin canción: solo queda anotado para la próxima que tenga partes
            stemWanted = mode
            publish()
            return@onMain
        }
        if (mode != StemMode.BOTH && !hasStem(t.id, mode)) {
            emitError(Err.NOT_FOUND, "Esa canción no tiene la parte separada que pediste.")
            return@onMain
        }
        stemWanted = mode
        if (mode == stemActive) {
            publish()
            return@onMain
        }
        // Se cambia de archivo en el mismo punto de la canción y sin tocar play/pausa
        val tv = TvPlayer.peek()
        val pos = if (loaded && tv != null) tv.positionMs() else startMs
        startCurrent(pos, keepStreak = true, switching = true)
    }

    private fun hasStem(id: String, mode: StemMode): Boolean {
        val part = if (mode == StemMode.VOICE) "voice" else if (mode == StemMode.MUSIC) "music" else return true
        val f = savedStore.stemFile(id, part)
        return f.isFile && f.length() > 0L
    }

    private fun refreshStems() {
        val t = cur()
        curStems = t != null && hasStem(t.id, StemMode.VOICE) && hasStem(t.id, StemMode.MUSIC)
    }

    /** Terminó de llegar una parte separada desde el celular. */
    private fun onStemStored(id: String, both: Boolean) {
        if (cur()?.id == id) {
            refreshStems()
            publish()
        }
        if (both) _events.tryEmit(CoreEvent.StemsReceived(id))
        refreshSaved()
    }

    // ===================== guardadas (paso 3) =====================

    override fun playSaved(id: String) = onMain {
        if (!ID_RE.matches(id)) return@onMain badId()
        val it = savedStore.get(id)
        if (it == null) {
            emitError(Err.NOT_FOUND, "Esa canción ya no está guardada.")
            refreshSaved()
            return@onMain
        }
        items.clear()
        items.add(toTrack(it))
        index = 0
        startCurrent(0L)
    }

    override fun save(track: Track) = onMain {
        if (!valid(track)) return@onMain badId()
        val id = track.id
        if (tokens.containsKey(id)) return@onMain // ya se está bajando (o está en fila)
        if (_saved.value.any { it.track.id == id }) return@onMain // ya está guardada
        val st = _storage.value
        val free = try { StatFs(app.filesDir.path).availableBytes } catch (e: Exception) { Long.MAX_VALUE }
        if ((st.limitBytes > 0 && st.usedBytes >= st.limitBytes) || free - MIN_FREE_BYTES <= 0L) {
            return@onMain emitError(Err.STORAGE_FULL, "No hay espacio en Guardadas. Borra alguna canción o sube el límite.")
        }
        val token = SavedStore.CancelToken()
        tokens[id] = token
        _downloads.value = _downloads.value + (id to 0)
        dlExec.execute {
            var err: Throwable? = null
            try {
                token.check()
                val p = YoutubeSource.playable(id)
                var last = -1
                savedStore.download(track, p, token) { pct ->
                    if (pct != last) {
                        last = pct
                        main.post { if (tokens[id] === token) _downloads.value = _downloads.value + (id to pct) }
                    }
                }
            } catch (t: Throwable) {
                err = t
            }
            val e = err
            main.post { onSaveDone(id, token, e) }
        }
    }

    private fun onSaveDone(id: String, token: SavedStore.CancelToken, e: Throwable?) {
        if (tokens[id] !== token) { // se canceló o se borró mientras tanto: ya no cuenta
            refreshSaved()
            return
        }
        tokens.remove(id)
        _downloads.value = _downloads.value - id
        if (e == null) {
            _events.tryEmit(CoreEvent.Downloaded(id))
            refreshSaved()
            saveLyricsFor(id)
            return
        }
        refreshSaved()
        when (e) {
            is SavedStore.CancelledException -> {}
            is SavedStore.NoSpaceException -> emitError(Err.STORAGE_FULL, "No hay espacio en Guardadas. Borra alguna canción o sube el límite.")
            is YoutubeSource.YtException ->
                if (e.code == "YT_NETWORK") emitError(Err.NO_NETWORK, e.message ?: "No hay conexión.")
                else emitError(Err.DOWNLOAD_FAILED, e.message ?: "No pude leer YouTube para guardar.")
            else -> {
                Log.w(TAG, "Guardar falló: ${e.javaClass.simpleName}")
                emitError(Err.DOWNLOAD_FAILED, "No pude guardar la canción.")
            }
        }
    }

    /** Junto con el audio se guarda la letra (si la hay): la del celular, la de internet ya leída o, si no, se busca. */
    private fun saveLyricsFor(id: String) {
        val t = items.firstOrNull { it.id == id }
        val inFlight = cur()?.id == id && _lyrics.value.level == "loading"
        lyricsExec.execute {
            try {
                var r = store.getPhone(id) ?: store.getWeb(id)
                if (r == null) {
                    if (inFlight) return@execute // esa búsqueda ya guarda la letra cuando termina (ver loadLyrics)
                    val title = TitleClean.title(t?.title ?: "", t?.artist ?: "")
                    val sv = savedStore.get(id)
                    val q = LyricsSource.Query(
                        if (title.isNotBlank()) title else (sv?.title ?: ""), t?.artist ?: (sv?.artist ?: ""), "",
                        (sv?.durationSec ?: 0).toDouble(), id, clientId
                    )
                    r = LyricsSource.find(q) { }
                }
                if (r != null && store.putSaved(id, r)) refreshSaved()
            } catch (e: InterruptedException) {
                // cerrando
            } catch (e: Throwable) {
                Log.w(TAG, "Guardadas: no pude guardar la letra (${e.javaClass.simpleName})")
            }
        }
    }

    override fun cancelSave(id: String) = onMain {
        val token = tokens.remove(id) ?: return@onMain
        token.cancel()
        _downloads.value = _downloads.value - id
    }

    override fun deleteSaved(id: String) = onMain {
        if (!ID_RE.matches(id)) return@onMain badId()
        tokens.remove(id)?.cancel()
        _downloads.value = _downloads.value - id
        ioExec.execute {
            savedStore.delete(id)
            main.post { if (cur()?.id == id) { refreshStems(); publish() } }
        }
        refreshSaved() // corre después del borrado (mismo hilo de disco)
    }

    override fun setStorageLimitMb(mb: Int) = onMain {
        if (mb in STORAGE_OPTIONS) {
            storageLimitMb = mb
            app.getSharedPreferences("musictv_core", Context.MODE_PRIVATE).edit().putInt("storage_mb", mb).apply()
            refreshStorage()
        }
    }

    // ===================== emparejado (paso 4: todavía no) =====================

    override fun startPairing() = onMain {
        pairingUi = true
        ioExec.execute {
            val e = hub.start() // por si al arrancar no había red o se cerró
            if (e == null) nsd.register(hub.tvNameForNsd(), hub.port())
            hub.startPairing() // avisa por onChange
        }
    }

    override fun stopPairing() = onMain {
        pairingUi = false
        ioExec.execute { hub.stopPairing() }
    }

    override fun revokeDevice(id: String) = onMain { ioExec.execute { hub.revoke(id) } }
    override fun revokeAll() = onMain { ioExec.execute { hub.revokeAll() } }
    override fun unlockPairing() = onMain { ioExec.execute { hub.unlock() } }

    // ===================== búsqueda en YouTube =====================

    override suspend fun search(query: String): List<Track> = withContext(Dispatchers.IO) {
        val q = query.trim().take(200)
        if (q.isEmpty()) return@withContext emptyList<Track>()
        // Como Metrolist: primero las canciones de YouTube Music (con portada), después los videos normales.
        // Las dos búsquedas van a la vez; si una falla se muestra la otra; si fallan las dos, se avisa el error.
        coroutineScope {
            val songs = async { runCatching { YoutubeSource.searchSongs(q, MAX_SONGS) } }
            val videos = async { runCatching { YoutubeSource.search(q, MAX_VIDEOS) } }
            val s = songs.await()
            val v = videos.await()
            val sl = s.getOrNull()
            val vl = v.getOrNull()
            if ((sl == null && vl == null) || ((sl.isNullOrEmpty()) && (vl.isNullOrEmpty()) && (sl == null || vl == null))) {
                // nada que mostrar y alguna de las dos falló: es un error de verdad, no "sin resultados"
                val e = v.exceptionOrNull() ?: s.exceptionOrNull()
                if (e is CancellationException) throw e
                throw if (e is YoutubeSource.YtException) toCore(e) else CoreException(Err.YT_FAILED, "No pude buscar en YouTube.")
            }
            val out = ArrayList<Track>()
            val seen = HashSet<String>()
            for (t in sl ?: emptyList()) if (seen.add(t.id)) out.add(toApi(t, song = true))
            for (t in vl ?: emptyList()) if (seen.add(t.id)) out.add(toApi(t))
            out
        }
    }

    /** Id de la canción guardada que usa esa miniatura (para leerla del disco o guardársela). */
    private fun savedIdForCover(url: String): String? = _saved.value.firstOrNull { it.track.thumbnailUrl == url }?.track?.id

    /** Una miniatura recién bajada de una canción guardada que todavía no tiene la suya en disco: se guarda (cuenta en Guardadas). */
    private fun storeCoverIfSaved(url: String, bytes: ByteArray) {
        val id = savedIdForCover(url) ?: return
        if (!savedStore.hasCover(id) && savedStore.putCover(id, bytes)) refreshSaved()
    }

    override suspend fun cover(url: String, sizePx: Int): android.graphics.Bitmap? = thumbs.get(url, sizePx)

    override suspend fun related(track: Track): List<Track> = withContext(Dispatchers.IO) {
        if (!ID_RE.matches(track.id)) throw CoreException(Err.BAD_ID, "Id de video inválido.")
        try {
            YoutubeSource.related(track.id, 20, track.isSong).map { toApi(it) }
        } catch (e: YoutubeSource.YtException) {
            throw toCore(e)
        }
    }

    // ===================== ciclo de vida =====================

    override fun releaseUi() = onMain {
        uiVisible = false
        thumbs.clear() // pantalla oculta: se devuelven los ~6 MB de portadas
        publish() // apaga el reloj de 500 ms y, si no suena nada, programa soltar el reproductor
    }

    override fun resumeUi() = onMain {
        uiVisible = true
        publish()
    }

    override fun shutdown() = onMain {
        trGen++
        lyricsGen++
        lyricsJob?.cancel(true)
        gen++
        for (tk in tokens.values) tk.cancel() // al cerrar la app las descargas en curso se cortan y no queda nada a medias
        tokens.clear()
        _downloads.value = emptyMap()
        wantPlay = false
        resolving = false
        relating = false
        pairingUi = false
        ioExec.execute { hub.stop(); nsd.unregister() }
        releasePlayer()
        publish()
    }

    // ===================== traducción de letras (Gemini) =====================

    override fun sendPlaylist(name: String, tracks: List<Track>): Int {
        val nm = name.trim()
        if (nm.isEmpty() || nm.length > 100 || tracks.isEmpty() || tracks.size > PairingHub.MAX_PLAYLIST_TRACKS ||
            tracks.any { !ID_RE.matches(it.id) }
        ) {
            emitError(Err.BAD_MESSAGE, "La lista no es válida (nombre de 1 a 100 caracteres, de 1 a ${PairingHub.MAX_PLAYLIST_TRACKS} canciones con id de YouTube).")
            return 0
        }
        return hub.broadcastPlaylist(nm, tracks)
    }

    override fun setTranslationEnabled(enabled: Boolean) = onMain {
        trEnabled = enabled
        app.getSharedPreferences("musictv_core", Context.MODE_PRIVATE).edit().putBoolean("tr_on", enabled).apply()
        refreshTranslation(true)
    }

    override fun setTranslationKey(key: String?) = onMain {
        val k = key?.trim()?.takeIf { it.isNotEmpty() }
        if (k != null && !KEY_RE.matches(k)) return@onMain emitError(Err.BAD_MESSAGE, "Esa llave de Gemini no tiene un formato válido.")
        trKey = k
        val e = app.getSharedPreferences("musictv_core", Context.MODE_PRIVATE).edit()
        if (k == null) e.remove("gemini_key") else e.putString("gemini_key", k)
        e.apply()
        refreshTranslation(true)
    }

    override fun setTranslationModel(model: String?) = onMain {
        val m = model?.trim()?.takeIf { it.isNotEmpty() }
        if (m != null && !MODEL_RE.matches(m)) return@onMain emitError(Err.BAD_MESSAGE, "Ese nombre de modelo no es válido.")
        trModel = m
        val e = app.getSharedPreferences("musictv_core", Context.MODE_PRIVATE).edit()
        if (m == null) e.remove("tr_model") else e.putString("tr_model", m)
        e.apply()
        refreshTranslation(true)
    }

    override fun retryTranslation() = onMain { refreshTranslation(true) }

    /** Las líneas a traducir de esa letra (mismo orden que `LyricsState.lines`, o que `plain.split("\n")`), o null si no hay. */
    private fun translationSource(st: LyricsState): List<String>? = when (st.level) {
        "word", "line" -> if (st.lines.isEmpty()) null else st.lines.map { it.text.trim() }
        "plain" -> if (st.plain.isBlank()) null else st.plain.replace("\r", "").split("\n").map { it.trim() }
        else -> null
    }

    private fun setTr(status: String, trackId: String?, lines: List<String> = emptyList(), message: String? = null) {
        _translation.value = TranslationState(
            enabled = trEnabled, hasKey = trKey != null, status = status, trackId = trackId,
            lines = lines, message = message, model = trModel ?: DEFAULT_MODELS[0]
        )
    }

    /** Pone al día `translation` según la letra que se muestra. `force` = volver a pedir aunque ya esté lista (error, cambio de llave...). */
    private fun refreshTranslation(force: Boolean) {
        val st = _lyrics.value
        val tid = st.trackId
        if (!trEnabled) { trGen++; trWorkKey = null; return setTr("off", tid) }
        val key = trKey
        if (key == null) { trGen++; trWorkKey = null; return setTr("no_key", tid) }
        if (tid == null || st.level == "loading") { trGen++; trWorkKey = null; return setTr("waiting", tid) }
        val src = translationSource(st)
        if (src == null) { trGen++; trWorkKey = null; return setTr("none", tid) }
        if (src.size > MAX_TR_LINES) { trGen++; trWorkKey = null; return setTr("error", tid, message = "Esta letra es demasiado larga para traducirla.") }
        val work = tid + ":" + TranslationStore.hash(src)
        if (!force && work == trWorkKey && _translation.value.status.let { it == "loading" || it == "ready" }) {
            // ya se está haciendo / ya está hecha: solo se refrescan los flags (llave, encendido)
            return
        }
        trWorkKey = work
        val g = ++trGen
        val t = cur()?.takeIf { it.id == tid }
        val title = t?.title ?: ""
        val artist = t?.artist ?: ""
        val models = if (trModel != null) listOf(trModel!!) else DEFAULT_MODELS
        setTr("loading", tid)
        trExec.execute {
            try {
                val cached = trStore.get(tid, src)
                val out = cached ?: translator.translate(key, models, title, artist, src).also { trStore.put(tid, src, it) }
                onMain { if (g == trGen) setTr("ready", tid, out) }
            } catch (e: Translator.TranslateException) {
                Log.w(TAG, "Traducción falló: ${e.kind}")
                onMain {
                    if (g == trGen) {
                        trWorkKey = null // para que "reintentar" y el próximo cambio de letra sí vuelvan a pedir
                        setTr("error", tid, message = e.message)
                        emitError(
                            when (e.kind) { "KEY_BAD" -> Err.TRANSLATE_KEY_BAD; "LIMIT" -> Err.TRANSLATE_LIMIT; else -> Err.TRANSLATE_FAILED },
                            e.message ?: "No pude traducir la letra."
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Traducción falló: ${e.javaClass.simpleName}")
                onMain {
                    if (g == trGen) {
                        trWorkKey = null
                        setTr("error", tid, message = "Algo falló al traducir.")
                        emitError(Err.TRANSLATE_FAILED, "Algo falló al traducir la letra.")
                    }
                }
            }
        }
    }

    // ===================== motor interno =====================

    private fun cur(): Track? = items.getOrNull(index)

    /**
     * Empieza la canción `items[index]` desde `from` ms: lee YouTube (red), carga el audio y suena.
     * `keepStreak` = es un salto automático tras un fallo: se sigue contando los fallos seguidos; si no, es algo
     * que pidió el usuario (o terminó bien la anterior) y la cuenta empieza de cero.
     */
    private fun startCurrent(from: Long, keepStreak: Boolean = false, switching: Boolean = false) {
        val t = cur() ?: return
        if (!keepStreak) failStreak = 0
        gen++
        val g = gen
        error = null
        resolving = true
        loaded = false
        relating = false
        if (!switching) wantPlay = true
        cands = emptyList()
        candIdx = 0
        reResolved = false
        resolveRetried = false
        failNotes.clear()
        probeNote = ""
        probeStarted = false
        startMs = from
        playingLocal = false
        playingStem = false
        stemActive = StemMode.BOTH
        TvPlayer.peek()?.stopAndClear() // silencia la anterior de una vez
        if (!switching) {
            loadLyrics(t)
            publishQueue()
        }
        refreshStems()
        // Si el usuario eligió "solo voz" / "solo música" y esta canción tiene esa parte, suena esa
        if (stemWanted != StemMode.BOTH && hasStem(t.id, stemWanted)) {
            stemActive = stemWanted
            val part = if (stemWanted == StemMode.VOICE) "voice" else "music"
            loadFileSource(savedStore.stemFile(t.id, part), t, from, stem = true)
            return
        }
        // Si está guardada en la tele se toca desde el archivo, sin internet
        if (savedStore.get(t.id) != null) {
            loadFileSource(savedStore.audioFile(t.id), t, from, stem = false)
            return
        }
        publish()
        if (t.source == "offline") {
            failCurrent(Err.NOT_FOUND, "Esa canción ya no está guardada.", skip = true)
            refreshSaved()
            return
        }
        resolve(t.id, g)
    }

    private fun loadFileSource(file: File, t: Track, posMs: Long, stem: Boolean) {
        val tv = ensurePlayer()
        ensureService()
        startMs = posMs
        tv.loadFile(file, t.title, t.artist, posMs, wantPlay)
        playingLocal = true
        playingStem = stem
        resolving = false
        loaded = true
        publish()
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
        // Si el celular mandó solo el id (sin título), se completa con lo que dice YouTube
        val c0 = cur()
        if (c0 != null && c0.id == p.track.id && (c0.title.isBlank() || c0.artist.isBlank() || c0.durationSec <= 0)) {
            items[index] = c0.copy(
                title = c0.title.ifBlank { p.track.title },
                artist = c0.artist.ifBlank { p.track.artist },
                durationSec = if (c0.durationSec > 0) c0.durationSec else p.track.durationSec.toInt(),
                thumbnailUrl = c0.thumbnailUrl ?: p.track.thumbnailUrl.ifBlank { null }
            )
            publishQueue()
        }
        cands = p.candidates
        candIdx = 0
        loadCandidate(startMs)
    }

    private fun onResolveFailed(e: Throwable) {
        val ye = e as? YoutubeSource.YtException
        Log.w(TAG, "No pude leer YouTube: ${ye?.code} ${e.javaClass.simpleName}")
        // La primera lectura tras abrir la app suele fallar por lenta (conexiones frías, reproductor de YouTube sin bajar):
        // se reintenta UNA vez en silencio (sigue "cargando") antes de molestar con un error. Lo que no se arregla
        // esperando (verificación, video no disponible, sin audio) no se reintenta.
        val code = ye?.code
        if (!resolveRetried && code != "YT_BLOCKED" && code != "YT_UNAVAILABLE" && code != "YT_NO_AUDIO") {
            val t = cur()
            if (t != null && resolving) {
                resolveRetried = true
                val g = gen
                main.postDelayed({ if (g == gen && resolving) resolve(t.id, g) }, RESOLVE_RETRY_MS)
                return
            }
        }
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
        if (t == null || c == null) return failCurrent(Err.PLAYBACK_FAILED, "No pude reproducir esa canción." + detail(), skip = true)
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
        if (failNotes.size < 8) failNotes.add("${cands.getOrNull(candIdx)?.label ?: "?"}: ${message.replace("ERROR_CODE_IO_BAD_HTTP_STATUS HTTP ", "")}")
        // Primer 403 de esta canción: se prueba el mismo link de otras formas (en segundo plano) para saber por qué
        if (!probeStarted && message.contains("HTTP 403")) {
            val pc = cands.getOrNull(candIdx)
            if (pc != null) {
                probeStarted = true
                probeNote = "prueba pendiente"
                net.execute {
                    val r = try { StreamProbe.run(pc) } catch (e: Throwable) { "prueba falló" }
                    probeNote = r
                    Log.w(TAG, "Prueba 403: $r")
                }
            }
        }
        val tv = TvPlayer.peek()
        val pos = tv?.positionMs() ?: 0L
        val g = gen
        if (playingStem) {
            // La parte separada no se puede leer: se vuelve a la canción completa desde donde iba
            playingStem = false
            stemWanted = StemMode.BOTH
            emitError(Err.PLAYBACK_FAILED, "No pude reproducir esa parte separada. Sigo con la canción completa.")
            startCurrent(pos, keepStreak = true, switching = true)
            return
        }
        if (playingLocal) {
            playingLocal = false
            val t = cur()
            if (t == null || t.source == "offline") {
                failCurrent(Err.PLAYBACK_FAILED, "El archivo guardado no se pudo leer.", skip = true)
            } else {
                // Archivo dañado: se sigue por internet desde donde iba
                loaded = false
                resolving = true
                startMs = pos
                publish()
                resolve(t.id, g)
            }
            return
        }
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
        failCurrent(Err.PLAYBACK_FAILED, "No pude reproducir esa canción." + detail(), skip = true)
    }

    /** Resumen corto de qué falló (para diagnosticar con una foto de la pantalla): " [formato: motivo; ...]". */
    private fun detail(): String {
        if (failNotes.isEmpty()) return ""
        val probe = if (probeNote.isEmpty()) "" else "{" + probeNote + "} "
        return " [" + probe + failNotes.joinToString("; ").take(260) + "]"
    }

    /** Marca la canción actual como fallida: avisa, y salta a la siguiente (máximo 3 seguidas) si `skip`. */
    private fun failCurrent(code: String, message: String, skip: Boolean) {
        resolving = false
        loaded = false
        playingLocal = false
        playingStem = false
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
                found = YoutubeSource.related(t.id, 12, t.isSong)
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
                val sv = store.getSaved(t.id)
                if (sv != null) return@Runnable postLyrics(g, t.id, sv)
                val cached = store.getWeb(t.id)
                if (cached != null) return@Runnable postLyrics(g, t.id, cached)
                val q = LyricsSource.Query(title, t.artist, "", t.durationSec.toDouble(), t.id, clientId)
                val res = LyricsSource.find(q) { r -> postLyrics(g, t.id, r) }
                if (res != null) {
                    store.cacheWeb(t.id, res)
                    // Si la canción está guardada en la tele, la letra se guarda con ella
                    if (store.getSaved(t.id) == null && savedStore.get(t.id) != null && store.putSaved(t.id, res)) refreshSaved()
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
        onMain { applyChosenLyrics(id, r, announce = true) }
        return r.level
    }

    /** La letra `r` (del celular o elegida en la tele) pasa a ser LA letra de `id`; ya está guardada como "del celular". */
    private fun applyChosenLyrics(id: String, r: LyricsSource.Result, announce: Boolean) {
        if (cur()?.id == id) {
            lyricsGen++ // descarta lo que traiga la búsqueda en curso
            lyricsJob?.cancel(true)
            _lyrics.value = LyricsStore.toState(id, r)
        }
        if (announce) _events.tryEmit(CoreEvent.LyricsReceived(id))
        ioExec.execute { if (savedStore.get(id) != null) store.putSaved(id, r) }
        refreshSaved()
    }

    // ---------- elegir la letra a mano ----------
    private val optLock = Any()
    private var optTrackId: String? = null
    private var optResults: Map<String, LyricsSource.Result> = emptyMap()
    private var optTrack: Track? = null

    override suspend fun lyricsOptions(track: Track): List<LyricsOption> {
        if (!ID_RE.matches(track.id)) throw CoreException(Err.BAD_ID, "Id de canción inválido.")
        val q = LyricsSource.Query(
            TitleClean.title(track.title, track.artist), track.artist, "", track.durationSec.toDouble(), track.id, clientId
        )
        var hasOverride = false
        val found = runInterruptible(Dispatchers.IO) {
            hasOverride = store.hasPhone(track.id)
            LyricsSource.options(q)
        }
        val map = LinkedHashMap<String, LyricsSource.Result>()
        for (r in found) {
            var key = LyricsSource.sourceKey(r.source)
            if (key.isEmpty() || map.containsKey(key)) key += "_" + map.size
            map[key] = r
        }
        synchronized(optLock) {
            optTrackId = track.id
            optTrack = track
            optResults = map
        }
        val list = map.map { (k, r) -> LyricsOption(k, r.source, r.provider, r.level) }
        // "Automática" va PRIMERA, solo si hay algo que deshacer (una letra elegida a mano o mandada por el celular) o si hay otras
        // opciones; si no hay nada de nada la lista sigue vacía.
        return if (list.isNotEmpty() || hasOverride) listOf(LyricsOption(AUTO_ID, "Automática", null, "auto")) + list else list
    }

    /**
     * "Automática": se busca la letra de internet de siempre (la de la memoria si la hay) y SOLO si aparece se borra la
     * elegida a mano / la del celular de esa canción y se reemplaza la copia guardada. Si no aparece nada, todo queda como
     * estaba y se avisa con NOT_FOUND (así nunca se pierde la letra de una canción guardada por probar "Automática" sin internet).
     */
    private fun reloadAutomatic(trackId: String) {
        val t = cur()?.takeIf { it.id == trackId } ?: synchronized(optLock) { optTrack?.takeIf { it.id == trackId } }
        if (t == null) return emitError(Err.NOT_FOUND, "Esa letra ya no está en la lista. Vuelve a pedir las opciones.")
        lyricsExec.execute {
            try {
                var res = store.getWeb(t.id)
                if (res == null) {
                    val q = LyricsSource.Query(TitleClean.title(t.title, t.artist), t.artist, "", t.durationSec.toDouble(), t.id, clientId)
                    res = LyricsSource.find(q) { }
                    if (res != null) store.cacheWeb(t.id, res)
                }
                if (res == null) {
                    main.post { emitError(Err.NOT_FOUND, "No encontré una letra automática para esta canción. Se queda la que tenías.") }
                    return@execute
                }
                val found: LyricsSource.Result = res
                store.deletePhone(t.id)
                if (savedStore.get(t.id) != null) store.putSaved(t.id, found)
                main.post {
                    if (cur()?.id == t.id) {
                        lyricsGen++ // descarta lo que traiga una búsqueda en curso
                        lyricsJob?.cancel(true)
                        _lyrics.value = LyricsStore.toState(t.id, found)
                    }
                    refreshSaved()
                }
            } catch (e: InterruptedException) {
                // cerrando la app
            } catch (e: Throwable) {
                Log.w(TAG, "Letras: falló 'Automática' (${e.javaClass.simpleName})")
                main.post { emitError(Err.NOT_FOUND, "No encontré una letra automática para esta canción. Se queda la que tenías.") }
            }
        }
    }

    override fun chooseLyrics(trackId: String, optionId: String) = onMain {
        if (!ID_RE.matches(trackId)) return@onMain badId()
        if (optionId == AUTO_ID) return@onMain reloadAutomatic(trackId)
        val r = synchronized(optLock) { if (optTrackId == trackId) optResults[optionId] else null }
        if (r == null) {
            return@onMain emitError(Err.NOT_FOUND, "Esa letra ya no está en la lista. Vuelve a pedir las opciones.")
        }
        ioExec.execute {
            val ok = try { store.putPhone(trackId, r) } catch (e: Exception) { false }
            main.post {
                if (ok) applyChosenLyrics(trackId, r, announce = false)
                else emitError(Err.LYRICS_BAD, "No pude guardar esa letra.")
            }
        }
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
        val st = PlayerState(
            track = t,
            playing = t != null && wantPlay,
            buffering = t != null && (resolving || (tv?.isBuffering == true)),
            positionSec = posSec,
            updatedAtMs = System.currentTimeMillis(),
            durationSec = dur,
            volume = volume,
            stem = if (t == null) StemMode.BOTH else stemActive,
            stemsAvailable = t != null && curStems,
            queueIndex = index,
            queueSize = items.size,
            autoplay = autoplay,
            error = error
        )
        _state.value = st
        hub.publishState(st)
        syncTick()
        syncIdle()
    }

    private fun publishQueue() {
        val q = QueueState(items.toList(), index)
        _queue.value = q
        hub.publishQueue(q)
    }

    /** Reloj de 500 ms: solo con la pantalla a la vista y sonando. */
    private fun syncTick() {
        val need = (uiVisible || hub.clientCount() > 0) && wantPlay && loaded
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

    /** Lo que ocupan Guardadas + letras del celular (lee el disco: fuera del hilo principal). */
    private fun usedTotal(): Long = savedStore.usedBytes() + store.bytes()

    /** Límite de Guardadas: el que eligió el usuario o, en automático, el 20 % del espacio (libre + ya usado), tope 512 MB. */
    private fun limitBytes(): Long {
        val mb = storageLimitMb
        if (mb > 0) return mb * MB
        val free = StatFs(app.filesDir.path).availableBytes
        return minOf(512L * MB, (free + usedTotal()) / 5)
    }

    private fun computeStorage() =
        StorageInfo(usedTotal(), limitBytes(), StatFs(app.filesDir.path).availableBytes)

    private fun refreshStorage() {
        ioExec.execute {
            try {
                val st = computeStorage()
                main.post { _storage.value = st }
            } catch (e: Exception) {
                Log.w(TAG, "No pude leer el espacio libre", e)
            }
        }
    }

    /** Vuelve a leer la lista de guardadas y el espacio (en el hilo de disco) y lo publica. */
    private fun refreshSaved() {
        ioExec.execute {
            try {
                val list = savedStore.list().map {
                    SavedTrack(toTrack(it), it.totalBytes, it.hasLyrics || store.hasPhone(it.id), it.hasStems, it.savedAt)
                }
                val st = computeStorage()
                main.post {
                    _saved.value = list
                    _storage.value = st
                }
            } catch (e: Exception) {
                Log.w(TAG, "No pude leer Guardadas", e)
            }
        }
    }

    private fun toTrack(it: SavedStore.Item) = Track(
        source = "offline", id = it.id, title = it.title, artist = it.artist,
        durationSec = it.durationSec, thumbnailUrl = it.thumbnailUrl.ifBlank { null }
    )

    // ---------- utilidades ----------

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun valid(t: Track) = ID_RE.matches(t.id) && (t.source == "youtube" || t.source == "offline")

    private fun badId() = emitError(Err.BAD_ID, "Id de canción inválido.")

    private fun notReady(what: String) = emitError(Err.NOT_READY, "$what: todavía no está listo en esta versión.")

    private fun emitError(code: String, message: String) {
        _events.tryEmit(CoreEvent.Error(code, message))
        hub.broadcastError(code, message) // los celulares conectados también se enteran
    }

    private fun toApi(t: YoutubeSource.Track, song: Boolean = false) = Track(
        source = "youtube",
        id = t.id,
        title = t.title,
        artist = t.artist,
        durationSec = t.durationSec.toInt(),
        thumbnailUrl = t.thumbnailUrl.ifBlank { null },
        isSong = song || t.isSong
    )

    private fun toCore(e: YoutubeSource.YtException): CoreException =
        if (e.code == "YT_NETWORK") CoreException(Err.NO_NETWORK, e.message ?: "No hay conexión.")
        else CoreException(Err.YT_FAILED, e.message ?: "No pude leer YouTube.")

    private companion object {
        const val TAG = "MusicTV"
        const val AUTO_ID = "auto"
        const val MAX_QUEUE = 100
        const val MAX_FAIL_STREAK = 3
        const val MAX_TR_LINES = 400
        /** Modelos de Gemini a probar en orden (si uno no existe, 404, pasa al siguiente). Los dos primeros son los Flash-Lite que recomienda la documentación de Google. */
        val DEFAULT_MODELS = com.musictv.core.translate.TranslatePrompt.DEFAULT_MODELS
        val KEY_RE = Regex("^[\\x21-\\x7E]{16,200}$")
        val MODEL_RE = Regex("^[A-Za-z0-9._-]{3,60}$")
        const val TICK_MS = 500L
        const val IDLE_RELEASE_MS = 60_000L
        const val MB = 1_048_576L
        const val MAX_SONGS = 12
        const val RESOLVE_RETRY_MS = 700L
        const val WARM_UP_DELAY_MS = 1500L
        const val MAX_VIDEOS = 15
        const val MIN_FREE_BYTES = 600L * MB      // la tele nunca debe quedar con menos libre que esto
        val STORAGE_OPTIONS = intArrayOf(128, 256, 512, 1024)
        val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
