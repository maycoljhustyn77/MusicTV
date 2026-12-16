package com.musictv.core.api

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * ÚNICA puerta que usa la interfaz. CONTRATO v0.1 (ver CONTRACT-TV.md).
 *
 * Reglas:
 *  - Se llama desde el hilo principal; nada bloquea (lo lento es `suspend` o corre dentro del núcleo).
 *  - Los `StateFlow` siempre tienen un valor; la UI solo los observa.
 *  - Los comandos nunca lanzan (solo `search` y `related`, que son `suspend`, lanzan CoreException): si algo falla, sale por `events` (CoreEvent.Error) y/o `state.error`.
 *  - onStop de la pantalla -> `releaseUi()`; onStart -> `resumeUi()`. Si no suena nada, el núcleo suelta el reproductor.
 */
interface MusicTvCore {
    val state: StateFlow<PlayerState>
    val lyrics: StateFlow<LyricsState>
    val pairing: StateFlow<PairingState>
    val queue: StateFlow<QueueState>
    val saved: StateFlow<List<SavedTrack>>
    val storage: StateFlow<StorageInfo>
    val downloads: StateFlow<Map<String, Int>> // id -> porcentaje, solo las que están bajando
    val events: SharedFlow<CoreEvent>

    /** true si Android dice que es un equipo de poca RAM (isLowRamDevice). La UI debe bajar la calidad (menos estrellas, sin sombras). */
    val lowRam: Boolean

    // ----- reproducción -----
    /** Suena esta canción YA y la cola pasa a ser solo ella. */
    fun play(track: Track)

    /** Suena una lista desde `startIndex`; la cola pasa a ser esa lista (máximo 100; si pasa, se recorta y sale QUEUE_FULL). */
    fun playList(tracks: List<Track>, startIndex: Int)

    fun setAutoplay(enabled: Boolean)

    // ----- cola -----
    /** Agrega al final. Si la cola está llena (100): evento QUEUE_FULL. */
    fun enqueue(track: Track)

    /** Pone la canción justo después de la que suena. */
    fun playNext(track: Track)

    /** Quita el elemento en `index`. Si era el que suena, pasa a la siguiente. */
    fun removeFromQueue(index: Int)

    /** Cambia de lugar un elemento (la que suena sigue sonando, su índice se ajusta). */
    fun moveInQueue(from: Int, to: Int)

    /** Salta a ese elemento de la cola. */
    fun playQueueIndex(index: Int)

    fun clearQueue() // deja solo la que suena
    fun pause()
    fun resume()
    fun seek(sec: Double)
    fun next()
    fun prev()
    fun setVolume(percent: Int)
    fun setStem(mode: StemMode)

    /** Reproduce una guardada (suena sin internet). */
    fun playSaved(id: String)

    // ----- guardadas -----
    fun save(track: Track)
    fun cancelSave(id: String)
    fun deleteSaved(id: String)
    fun setStorageLimitMb(mb: Int) // 128, 256, 512, 1024 (la tele tiene 8 GB en total)

    // ----- emparejar con el celular -----
    fun startPairing()
    fun stopPairing()
    fun revokeDevice(id: String)
    fun revokeAll()

    /** Quita el bloqueo LOCKED (hay que tener la tele en la mano: es un botón de la pantalla Emparejar). */
    fun unlockPairing()

    /**
     * Búsqueda en YouTube desde la propia tele (con el teclado en pantalla y el control), igual que desde el celular.
     * Devuelve hasta ~20 canciones; lista vacía si no hay nada. Si falla la red o YouTube, lanza `CoreException(code)`
     * con YT_FAILED o NO_NETWORK (es el único caso donde algo lanza; la UI lo atrapa y muestra un aviso).
     */
    suspend fun search(query: String): List<Track>

    /** Videos que YouTube sugiere a partir de esta canción (para el autoplay o la lista "Siguientes"). */
    suspend fun related(track: Track): List<Track>

    // ----- ciclo de vida -----
    fun releaseUi()
    fun resumeUi()
    fun shutdown()
}
