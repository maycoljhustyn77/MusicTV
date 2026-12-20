package com.musictv.core.fake

import com.musictv.core.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Núcleo FALSO para que la interfaz (Claude C) avance sin esperar al de verdad.
 * No toca red, ni disco, ni audio: solo mueve el reloj y devuelve datos de ejemplo
 * (los textos de la letra son inventados, no son de ninguna canción).
 * Se cambia por el verdadero (`MusicTvCoreImpl`) sin tocar la interfaz, porque ambos cumplen `MusicTvCore`.
 */
class FakeMusicTvCore(override val lowRam: Boolean = true) : MusicTvCore {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ticker: Job? = null

    private val tracks = listOf(
        Track("youtube", "fake0000001", "Canción de ejemplo uno", "Artista de ejemplo", 200),
        Track("youtube", "fake0000002", "Canción de ejemplo dos", "Otro artista", 185),
        Track("youtube", "fake0000003", "Una tercera canción con un título bastante largo para probar el recorte", "Artista con nombre largo", 241)
    )
    private var index = 0

    private val _state = MutableStateFlow(PlayerState())
    private val _lyrics = MutableStateFlow(LyricsState())
    private val _pairing = MutableStateFlow(PairingState())
    private val _queue = MutableStateFlow(QueueState(tracks, 0))
    private val _saved = MutableStateFlow(
        listOf(SavedTrack(tracks[0], 4_200_000L, hasLyrics = true, hasStems = false, savedAtMs = 0L))
    )
    private val _storage = MutableStateFlow(StorageInfo(4_200_000L, 1_073_741_824L, 3_500_000_000L))
    private val _downloads = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val _events = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 8)

    override val state: StateFlow<PlayerState> = _state
    override val lyrics: StateFlow<LyricsState> = _lyrics
    override val pairing: StateFlow<PairingState> = _pairing
    override val queue: StateFlow<QueueState> = _queue
    override val saved: StateFlow<List<SavedTrack>> = _saved
    override val storage: StateFlow<StorageInfo> = _storage
    override val downloads: StateFlow<Map<String, Int>> = _downloads
    override val events: SharedFlow<CoreEvent> = _events

    private val _translation = MutableStateFlow(TranslationState())
    override val translation: StateFlow<TranslationState> = _translation
    private var trOn = false
    private var trKey = false

    private fun refreshTr() {
        val l = _lyrics.value
        _translation.value = when {
            !trOn -> TranslationState(false, trKey, "off", l.trackId)
            !trKey -> TranslationState(true, false, "no_key", l.trackId)
            l.lines.isEmpty() -> TranslationState(true, true, "none", l.trackId)
            else -> TranslationState(true, true, "ready", l.trackId, l.lines.mapIndexed { i, _ -> "Traducción de ejemplo ${i + 1}" }, null, "fake")
        }
    }

    override fun sendPlaylist(name: String, tracks: List<Track>): Int = 0
    override fun setTranslationEnabled(enabled: Boolean) { trOn = enabled; refreshTr() }
    override fun setTranslationKey(key: String?) { trKey = !key.isNullOrBlank(); refreshTr() }
    override fun setTranslationModel(model: String?) {}
    override fun retryTranslation() { refreshTr() }

    private fun now() = System.currentTimeMillis()

    private fun fakeLyrics(t: Track): LyricsState {
        val lines = ArrayList<LyricsLine>()
        var time = 4.0
        for (i in 1..12) {
            val words = listOf("Línea", "de", "ejemplo", "número", i.toString()).mapIndexed { k, w -> LyricsWord(time + k * 0.5, 0.45, "$w ") }
            lines.add(LyricsLine(time, "Línea de ejemplo número $i", words))
            time += 4.0
        }
        return LyricsState(t.id, "word", "Falso", null, lines, "")
    }

    override fun play(track: Track) {
        index = tracks.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        start(track)
    }

    override fun playList(tracks: List<Track>, startIndex: Int) { if (tracks.isNotEmpty()) play(tracks[startIndex.coerceIn(0, tracks.size - 1)]) }
    override fun setAutoplay(enabled: Boolean) { _state.value = _state.value.copy(autoplay = enabled) }
    override fun enqueue(track: Track) { _queue.value = _queue.value.copy(items = _queue.value.items + track) }
    override fun playNext(track: Track) {
        val q = _queue.value
        val at = (q.index + 1).coerceIn(0, q.items.size)
        _queue.value = q.copy(items = q.items.toMutableList().also { it.add(at, track) })
    }
    override fun removeFromQueue(index: Int) {
        val q = _queue.value
        if (index !in q.items.indices) return
        val newIndex = if (index < q.index) q.index - 1 else q.index
        _queue.value = QueueState(q.items.filterIndexed { i, _ -> i != index }, newIndex)
    }
    override fun moveInQueue(from: Int, to: Int) {
        val q = _queue.value
        if (from !in q.items.indices || to !in q.items.indices) return
        val list = q.items.toMutableList()
        val x = list.removeAt(from)
        list.add(to, x)
        val newIndex = when {
            q.index == from -> to
            from < q.index && to >= q.index -> q.index - 1
            from > q.index && to <= q.index -> q.index + 1
            else -> q.index
        }
        _queue.value = QueueState(list, newIndex)
    }
    override fun playQueueIndex(index: Int) {
        val t = _queue.value.items.getOrNull(index) ?: return
        this.index = index
        _queue.value = _queue.value.copy(index = index)
        start(t)
    }
    override fun clearQueue() { val cur = _state.value.track; _queue.value = QueueState(if (cur != null) listOf(cur) else emptyList(), if (cur != null) 0 else -1) }

    private fun start(t: Track) {
        _state.value = PlayerState(
            track = t, playing = true, positionSec = 0.0, updatedAtMs = now(), durationSec = t.durationSec.toDouble(),
            volume = _state.value.volume, stem = StemMode.BOTH, stemsAvailable = false, queueIndex = index, queueSize = tracks.size
        )
        _lyrics.value = fakeLyrics(t)
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(500)
                val s = _state.value
                if (s.playing) {
                    val pos = s.positionSec + (now() - s.updatedAtMs) / 1000.0
                    _state.value = if (pos >= s.durationSec) s.copy(positionSec = 0.0, updatedAtMs = now(), playing = false)
                    else s.copy(positionSec = pos, updatedAtMs = now())
                }
            }
        }
    }

    private fun current(): PlayerState {
        val s = _state.value
        return if (s.playing) s.copy(positionSec = s.positionSec + (now() - s.updatedAtMs) / 1000.0, updatedAtMs = now()) else s
    }

    override fun pause() { _state.value = current().copy(playing = false) }
    override fun resume() { _state.value = current().copy(playing = true, updatedAtMs = now()) }
    override fun seek(sec: Double) { _state.value = current().copy(positionSec = sec.coerceIn(0.0, current().durationSec), updatedAtMs = now()) }
    override fun next() { index = (index + 1) % tracks.size; start(tracks[index]) }
    override fun prev() { index = (index - 1 + tracks.size) % tracks.size; start(tracks[index]) }
    override fun setVolume(percent: Int) { _state.value = _state.value.copy(volume = percent.coerceIn(0, 100)) }
    override fun setStem(mode: StemMode) { _state.value = _state.value.copy(stem = mode) }
    override fun playSaved(id: String) { _saved.value.firstOrNull { it.track.id == id }?.let { play(it.track) } }

    override fun save(track: Track) {
        scope.launch {
            for (p in 0..100 step 10) { _downloads.value = mapOf(track.id to p); delay(200) }
            _downloads.value = emptyMap()
            _saved.value = _saved.value + SavedTrack(track, 4_000_000L, false, false, now())
            _events.tryEmit(CoreEvent.Downloaded(track.id))
        }
    }
    override fun cancelSave(id: String) { _downloads.value = emptyMap() }
    override fun deleteSaved(id: String) { _saved.value = _saved.value.filter { it.track.id != id } }
    override fun setStorageLimitMb(mb: Int) { _storage.value = _storage.value.copy(limitBytes = mb * 1024L * 1024L) }

    override fun startPairing() {
        _pairing.value = PairingState(
            active = true, code = "123456", qrText = "musictv://192.168.1.50:48750?code=123456",
            host = "192.168.1.50", port = 48750, expiresInSec = 120,
            devices = listOf(PairedDevice("dev1", "Celular de ejemplo", now(), connected = false))
        )
    }
    override fun stopPairing() { _pairing.value = _pairing.value.copy(active = false, code = "", qrText = "") }
    override fun revokeDevice(id: String) { _pairing.value = _pairing.value.copy(devices = _pairing.value.devices.filter { it.id != id }) }
    override fun revokeAll() { _pairing.value = _pairing.value.copy(devices = emptyList()) }
    override fun unlockPairing() { _pairing.value = _pairing.value.copy(lockedForSec = 0) }

    override suspend fun search(query: String): List<Track> = tracks.filter { it.title.contains(query, ignoreCase = true) || query.isBlank() }

    override suspend fun related(track: Track): List<Track> = tracks.filter { it.id != track.id }

    override suspend fun lyricsOptions(track: Track): List<LyricsOption> = emptyList()

    override fun chooseLyrics(trackId: String, optionId: String) {}

    override suspend fun cover(url: String, sizePx: Int): android.graphics.Bitmap? = null

    override fun releaseUi() { /* nada que soltar en el falso */ }
    override fun resumeUi() {}
    override fun shutdown() { scope.cancel() }
}
