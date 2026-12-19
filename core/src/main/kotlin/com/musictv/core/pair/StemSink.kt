package com.musictv.core.pair

/**
 * Lo que el servidor de emparejado necesita para recibir las partes separadas (voz / música) que sube el celular.
 * `owner` identifica la conexión que sube (para que otra conexión no pise la subida). Cada función devuelve el
 * código de error de CONTRACT-TV (`BUSY`, `STEM_TOO_BIG`, `STORAGE_FULL`, `STEM_BAD`, `BAD_MESSAGE`) o null si salió bien.
 * Cuando una función devuelve un error, la subida ya quedó cancelada y sin restos.
 */
interface StemSink {
    fun begin(owner: Any, id: String, part: String, bytes: Long, sha256: String): String?
    fun chunk(owner: Any, id: String, part: String, seq: Int, data: ByteArray): String?
    fun end(owner: Any, id: String, part: String): String?
    /** La conexión se cortó: se tira lo recibido a medias (si esa conexión era la que subía). */
    fun abort(owner: Any)
}
