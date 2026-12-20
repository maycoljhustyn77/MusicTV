package com.musictv.core.api

/** Códigos de error (texto fijo). Mismos nombres en CONTRACT-TV.md. */
object Err {
    // emparejado
    const val BAD_CODE = "BAD_CODE"
    const val CODE_EXPIRED = "CODE_EXPIRED"
    const val LOCKED = "LOCKED"
    const val NOT_PAIRING = "NOT_PAIRING"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val BAD_TOKEN = "BAD_TOKEN"
    const val TOO_MANY_DEVICES = "TOO_MANY_DEVICES"
    const val NOT_LOCAL = "NOT_LOCAL"
    const val UNSUPPORTED_VERSION = "UNSUPPORTED_VERSION"
    const val NO_NETWORK = "NO_NETWORK"
    const val PORT_BUSY = "PORT_BUSY"
    /** Ya hay 2 celulares conectados a la vez (v0.10). */
    const val TOO_MANY_CLIENTS = "TOO_MANY_CLIENTS"

    // mensajes
    const val BAD_MESSAGE = "BAD_MESSAGE"
    const val BAD_ID = "BAD_ID"
    const val QUEUE_FULL = "QUEUE_FULL"
    const val TOO_BIG = "TOO_BIG"
    const val BUSY = "BUSY"
    const val NOT_FOUND = "NOT_FOUND"
    /** Esa función todavía no está hecha en esta versión del núcleo (letras, guardadas, emparejar: pasos 2 a 4). */
    const val NOT_READY = "NOT_READY"

    // reproducción y letras
    const val YT_FAILED = "YT_FAILED"
    const val PLAYBACK_FAILED = "PLAYBACK_FAILED"
    const val LYRICS_BAD = "LYRICS_BAD"

    // traducción de letras (v0.18)
    /** No se pudo traducir. El `message` dice por qué (llave mala, cupo agotado, sin internet...). */
    const val TRANSLATE_FAILED = "TRANSLATE_FAILED"
    /** La llave de Gemini no sirve. */
    const val TRANSLATE_KEY_BAD = "TRANSLATE_KEY_BAD"
    /** Se acabó el cupo gratis de Gemini (se renueva cada día). */
    const val TRANSLATE_LIMIT = "TRANSLATE_LIMIT"

    // guardadas y partes separadas
    const val STORAGE_FULL = "STORAGE_FULL"
    const val DOWNLOAD_FAILED = "DOWNLOAD_FAILED"
    const val STEM_BAD = "STEM_BAD"
    const val STEM_TOO_BIG = "STEM_TOO_BIG"
}

/** Error con código de `Err`. Lo lanzan solo `search` y `related`. */
class CoreException(val code: String, message: String) : Exception(message)
