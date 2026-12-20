package com.musictv.core.api

/**
 * Tipos que la interfaz (ui/) ve. CONTRATO: ver CONTRACT-TV.md. Solo Claude B cambia este paquete.
 * Sin dependencias de Android aquí, a propósito: C puede compilar su pantalla contra datos falsos.
 */

/**
 * Una canción. `source` hoy solo es "youtube" u "offline" (guardada en la tele).
 * `isSong` = true si vino de la búsqueda de **YouTube Music** (canción con portada cuadrada, artista limpio);
 * false = video normal de YouTube. Para dibujar la portada: `core.cover(thumbnailUrl, px)`.
 */
data class Track(
    val source: String,
    val id: String,
    val title: String,
    val artist: String,
    val durationSec: Int,
    val thumbnailUrl: String? = null,
    val isSong: Boolean = false
)

/** Qué parte suena. "both" = canción completa. voice/music solo existen si el celular mandó la separación. */
enum class StemMode { BOTH, VOICE, MUSIC }

data class PlayerState(
    val track: Track? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    /** Posición en el instante `updatedAtMs`. Para dibujar la letra, la UI calcula: positionSec + (ahora - updatedAtMs)/1000 si `playing`. */
    val positionSec: Double = 0.0,
    val updatedAtMs: Long = 0L,
    val durationSec: Double = 0.0,
    val volume: Int = 100, // 0..100
    val stem: StemMode = StemMode.BOTH,
    val stemsAvailable: Boolean = false,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    /** Si está activo, al terminar la cola el núcleo agrega canciones relacionadas y sigue. */
    val autoplay: Boolean = false,
    /** Código de error de la reproducción (ver CONTRACT-TV.md, "Códigos de error"), o null. */
    val error: String? = null
)

/** La cola de reproducción (máximo 100). `index` = la que suena (-1 si no hay). */
data class QueueState(val items: List<Track> = emptyList(), val index: Int = -1)

data class LyricsWord(val t: Double, val d: Double, val text: String)

/**
 * Una línea. `t` en segundos desde el inicio de la canción. `words` solo si el nivel es "word".
 * `agent` = quién canta (ids de TTML/Apple como "v1", "v2", "v1000", o "M"/"F"/"D" de algunos LRC), o null si no se sabe.
 * `bg` = true si es una línea de VOCES DE FONDO / coros: el núcleo la pone justo después de su línea principal
 * (mismo `agent`); la interfaz puede mostrarla más chica o en paralelo a la principal.
 */
data class LyricsLine(
    val t: Double,
    val text: String,
    val words: List<LyricsWord>? = null,
    val agent: String? = null,
    val bg: Boolean = false
)

/**
 * La letra de la canción que suena.
 * level: "word" (palabra por palabra) | "line" | "plain" (sin tiempos, solo `plain`) | "none" (no hay) | "loading".
 * source: fuente que respondió ("BetterLyrics", "LiriQo"...), o "phone" si la mandó el celular.
 */
data class LyricsState(
    val trackId: String? = null,
    val level: String = "none",
    val source: String = "",
    val provider: String? = null,
    val lines: List<LyricsLine> = emptyList(),
    val plain: String = ""
)

/**
 * Una letra disponible para la canción, de UNA fuente (ver `MusicTvCore.lyricsOptions`).
 * `id` es opaco: solo sirve para pasárselo a `chooseLyrics`. `source` = "BetterLyrics", "LrcLib", "LiriQo"...;
 * `provider` = proveedor real cuando la fuente es un agregador (LiriQo, LyricsPlus), o null;
 * `level` = "word" (palabra por palabra) | "line" | "plain" (sin tiempos).
 */
data class LyricsOption(val id: String, val source: String, val provider: String?, val level: String)

/**
 * Traducción de la letra al español con IA (Gemini). Es solo texto: sin karaoke.
 * `lines` tiene el mismo largo y el mismo orden que `LyricsState.lines` (las líneas de coro, `bg`, también vienen traducidas);
 * si el nivel de la letra es "plain", va una por cada línea de `LyricsState.plain.split("\n")`. Una línea que no tiene
 * qué traducir viene como "". Solo trae datos cuando `status == "ready"` y `trackId` es el de la letra que se muestra.
 * status: "off" (apagada) | "no_key" (falta la llave de Gemini) | "waiting" (esperando la letra) | "loading" (traduciendo)
 *   | "ready" | "none" (esta canción no tiene letra que traducir) | "error" (mira `message`).
 */
data class TranslationState(
    val enabled: Boolean = false,
    val hasKey: Boolean = false,
    val status: String = "off",
    val trackId: String? = null,
    val lines: List<String> = emptyList(),
    val message: String? = null,
    /** Modelo de Gemini en uso (el que se eligió, o el automático). */
    val model: String = ""
)

data class PairedDevice(val id: String, val name: String, val lastSeenMs: Long, val connected: Boolean)

/**
 * Estado del emparejado. La pantalla "Emparejar" muestra `code` (6 números) y dibuja `qrText` como QR.
 * `active` es false fuera de esa pantalla: el servidor sigue aceptando celulares YA emparejados, pero no códigos nuevos.
 */
data class PairingState(
    val active: Boolean = false,
    val code: String = "",
    val qrText: String = "",
    val host: String = "",
    val port: Int = 0,
    val expiresInSec: Int = 0,
    val lockedForSec: Int = 0,
    val devices: List<PairedDevice> = emptyList(),
    /** Si no hay red local o no se pudo abrir el puerto: código de error, o null. */
    val error: String? = null
)

data class SavedTrack(
    val track: Track,
    val bytes: Long,
    val hasLyrics: Boolean,
    val hasStems: Boolean,
    val savedAtMs: Long
)

data class DownloadProgress(val id: String, val percent: Int)

data class StorageInfo(
    val usedBytes: Long,
    val limitBytes: Long,
    val deviceFreeBytes: Long
)

/** Avisos sueltos para mostrar un cartelito (no son estado). */
sealed class CoreEvent {
    data class Error(val code: String, val message: String) : CoreEvent()
    data class PhoneConnected(val name: String) : CoreEvent()
    data class PhoneDisconnected(val name: String) : CoreEvent()
    data class Downloaded(val id: String) : CoreEvent()
    data class LyricsReceived(val trackId: String) : CoreEvent()
    data class StemsReceived(val trackId: String) : CoreEvent()
    /** (v0.19) El celular mandó una lista (`playlist`). `tracks` ya viene validada: ids de YouTube, textos recortados, `durationSec` si venía (si no, 0). */
    data class PlaylistReceived(val name: String, val tracks: List<Track>) : CoreEvent()
}
