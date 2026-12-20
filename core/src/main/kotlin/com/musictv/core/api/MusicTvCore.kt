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

    /** Traducción de la letra al español con IA (v0.18). Ver `TranslationState`. */
    val translation: StateFlow<TranslationState>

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

    /**
     * Las letras que hay para esta canción, una por fuente que tenga (BetterLyrics, QQ Music, Unison, LiriQo, LrcLib,
     * KuGou, LyricsPlus y subtítulos de YouTube), consultadas a la vez. Solo vienen las que SÍ tienen letra, ordenadas:
     * primero palabra por palabra, luego por línea y al final sin tiempos (y dentro de cada nivel, por la prioridad
     * normal). Puede tardar hasta ~8 s (tope de espera por fuente) y devuelve lista vacía si no hay nada o no hay internet.
     * Es `suspend` y se puede cancelar. Lanza `CoreException(BAD_ID)` si el id no es válido. Los resultados quedan en
     * memoria (solo los de la ÚLTIMA canción consultada) para que `chooseLyrics` no tenga que volver a pedirlos.
     */
    suspend fun lyricsOptions(track: Track): List<LyricsOption>

    /**
     * Pone la letra de esa opción (`LyricsOption.id` de la última lista pedida para `trackId`) en `lyrics`, y la deja
     * guardada como si la hubiera mandado el celular: **gana sobre la automática** también en las próximas veces que
     * suene la canción (y sobre la de internet en memoria). Si esa canción es la que suena, `lyrics` cambia al instante.
     * Errores por `events`: `BAD_ID`, `NOT_FOUND` (la opción ya no está: se pidió la lista de otra canción o el núcleo se
     * reinició; vuelve a pedir `lyricsOptions`), `LYRICS_BAD` (no se pudo guardar). No emite `LyricsReceived`.
     */
    fun chooseLyrics(trackId: String, optionId: String)

    /**
     * Portada o miniatura (`Track.thumbnailUrl`) ya bajada y reducida a ~`sizePx` píxeles de lado (32..512), en RGB_565.
     * Sale de UNA caché de ~6 MB para toda la app; si no está, la baja. `null` si no hay imagen o falla (nunca lanza):
     * la interfaz dibuja entonces un cuadro vacío. Solo acepta direcciones https de YouTube/Google. Es `suspend`: llámala
     * desde una corrutina y NO guardes los bitmaps por tu cuenta (la caché ya lo hace).
     */
    suspend fun cover(url: String, sizePx: Int): android.graphics.Bitmap?

    // ----- listas entre la tele y el celular (v0.19) -----
    /**
     * Manda una lista a TODOS los celulares conectados (`{"t":"playlist",...}`, ver CONTRACT-TV §4.5b). Devuelve a cuántos celulares se les mandó
     * (0 = no hay ninguno conectado). Máx. 300 canciones, nombre de hasta 100 caracteres, ids de YouTube de 11 caracteres; si algo no cumple,
     * no manda nada, avisa con `CoreEvent.Error(BAD_MESSAGE)` y devuelve 0. Cuando el celular manda una lista, sale `CoreEvent.PlaylistReceived`.
     */
    fun sendPlaylist(name: String, tracks: List<Track>): Int

    // ----- traducción de letras con IA (Gemini) -----
    /** Prende o apaga la traducción (se recuerda). Prendida, traduce la letra que suena y la guarda para no volver a pedirla. */
    fun setTranslationEnabled(enabled: Boolean)

    /**
     * Guarda la llave de Gemini (de https://aistudio.google.com/apikey) en la tele; `null` o vacía la borra. Nunca se vuelve
     * a mostrar ni sale en el log: `translation.hasKey` dice si hay. Si falta, `status` es "no_key".
     */
    fun setTranslationKey(key: String?)

    /** Cambia el modelo de Gemini (avanzado); `null` vuelve al automático. Nombres como "gemini-3.5-flash-lite". */
    fun setTranslationModel(model: String?)

    /** Vuelve a intentar traducir la letra actual (después de un error). */
    fun retryTranslation()

    // ----- ciclo de vida -----
    fun releaseUi()
    fun resumeUi()
    fun shutdown()
}
