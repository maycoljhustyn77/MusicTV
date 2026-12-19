package com.musictv.core.saved

import com.musictv.core.api.Err
import com.musictv.core.pair.StemSink
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * Recibe las partes separadas (`voice` y `music`, .m4a de 3–5 MB, tope 25 MB) que sube el celular, UNA a la vez.
 * Escribe a un archivo temporal `<id>.<part>.part`, va calculando el SHA-256 y, al terminar, comprueba tamaño y hash
 * antes de dejarlo como `<id>.<part>`. Si algo falla, no queda ningún resto. Todo lo que llega de afuera se valida aquí.
 *
 * @param onStored se llama (en el hilo de la conexión) al guardar una parte completa; `both` = ya están las dos.
 */
class StemReceiver(
    private val store: SavedStore,
    private val onStored: (id: String, part: String, both: Boolean) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() }
) : StemSink {

    private class Up(
        val owner: Any, val id: String, val part: String, val bytes: Long, val sha: String,
        val tmp: File, val out: FileOutputStream, val digest: MessageDigest, var lastAt: Long
    ) {
        var got = 0L
        var nextSeq = 0
    }

    private var cur: Up? = null

    @Synchronized
    override fun begin(owner: Any, id: String, part: String, bytes: Long, sha256: String): String? {
        val c = cur
        if (c != null) {
            // Una subida que lleva 30 s sin moverse (el celular se colgó sin cerrar) no bloquea a las demás
            if (now() - c.lastAt > STALE_MS) abortLocked() else return Err.BUSY
        }
        if (!ID_RE.matches(id) || (part != "voice" && part != "music") || !SHA_RE.matches(sha256) || bytes <= 0L) return Err.BAD_MESSAGE
        if (bytes > MAX_BYTES) return Err.STEM_TOO_BIG
        if (!store.hasRoom(bytes)) return Err.STORAGE_FULL
        val tmp = store.stemPartFile(id, part)
        return try {
            tmp.delete()
            cur = Up(owner, id, part, bytes, sha256.lowercase(), tmp, FileOutputStream(tmp), MessageDigest.getInstance("SHA-256"), now())
            null
        } catch (e: IOException) {
            tmp.delete()
            Err.STORAGE_FULL
        }
    }

    @Synchronized
    override fun chunk(owner: Any, id: String, part: String, seq: Int, data: ByteArray): String? {
        val c = cur
        if (c == null || c.owner !== owner || c.id != id || c.part != part) return Err.BAD_MESSAGE // sin stemBegin
        if (seq != c.nextSeq || data.isEmpty() || data.size > MAX_CHUNK || c.got + data.size > c.bytes) {
            abortLocked()
            return Err.BAD_MESSAGE
        }
        return try {
            c.out.write(data)
            c.digest.update(data)
            c.got += data.size
            c.nextSeq++
            c.lastAt = now()
            null
        } catch (e: IOException) {
            abortLocked()
            Err.STORAGE_FULL
        }
    }

    @Synchronized
    override fun end(owner: Any, id: String, part: String): String? {
        val c = cur
        if (c == null || c.owner !== owner || c.id != id || c.part != part) return Err.BAD_MESSAGE
        try {
            c.out.flush()
            c.out.close()
        } catch (e: IOException) {
            abortLocked()
            return Err.STORAGE_FULL
        }
        val hex = c.digest.digest().joinToString("") { "%02x".format(it) }
        if (c.got != c.bytes || hex != c.sha) {
            cur = null
            c.tmp.delete()
            return Err.STEM_BAD
        }
        val dst = store.stemFile(id, part)
        dst.delete()
        if (!c.tmp.renameTo(dst)) {
            cur = null
            c.tmp.delete()
            return Err.STORAGE_FULL
        }
        cur = null
        store.trimOrphanStems(KEEP_ORPHAN_SONGS)
        val both = store.stemFile(id, "voice").isFile && store.stemFile(id, "music").isFile
        onStored(id, part, both)
        return null
    }

    @Synchronized
    override fun abort(owner: Any) {
        val c = cur ?: return
        if (c.owner === owner) abortLocked()
    }

    private fun abortLocked() {
        val c = cur ?: return
        cur = null
        try { c.out.close() } catch (_: IOException) {}
        c.tmp.delete()
    }

    companion object {
        const val MAX_BYTES = 25L * 1024 * 1024
        const val MAX_CHUNK = 32 * 1024
        private const val STALE_MS = 30_000L
        /** Cuántas canciones SIN guardar pueden conservar sus partes separadas (las más recientes). */
        const val KEEP_ORPHAN_SONGS = 6
        private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
        private val SHA_RE = Regex("^[0-9a-fA-F]{64}$")
    }
}
