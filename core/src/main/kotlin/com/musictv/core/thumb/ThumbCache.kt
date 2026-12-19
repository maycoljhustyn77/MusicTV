package com.musictv.core.thumb

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Portadas y miniaturas para la interfaz. UNA sola caché para toda la app (la tele tiene 1 GB):
 * tope de ~6 MB de bitmaps (RGB_565, 2 bytes por píxel), bajadas de a 2, sin repetir la misma dos veces,
 * solo `https` de los servidores de imágenes de YouTube/Google, máximo 400 KB por imagen.
 *
 * `fetch` y `decode` se pueden cambiar (así se prueba en un PC sin Android ni internet).
 */
class ThumbCache(
    private val maxBytes: Int = 6 * 1024 * 1024,
    private val fetch: (String) -> ByteArray? = { download(it) },
    private val decode: (ByteArray, Int) -> Bitmap? = { b, px -> decodeSampled(b, px) },
    /** Portada guardada en el disco (Guardadas): se mira ANTES que internet. null = no hay. */
    private val local: (String) -> ByteArray? = { null },
    /** Se llama (en el hilo de bajadas) con los bytes de cada imagen recién bajada de internet. Aquí se guardan las de Guardadas. */
    private val onFetched: (String, ByteArray) -> Unit = { _, _ -> }
) {
    private val lru = object : LinkedHashMap<String, Bitmap>(64, 0.75f, true) {}
    private var bytes = 0
    private val inFlight = HashMap<String, CompletableDeferred<Bitmap?>>()
    private val failed = HashMap<String, Long>() // urls que fallaron: no se reintenta por un rato
    private val lock = Any()
    private val dispatcher = Executors.newFixedThreadPool(2) { r -> Thread(r, "tv-thumbs").apply { isDaemon = true } }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Devuelve la imagen (de la caché o bajándola). null si no hay, no es permitida o falla. Nunca lanza. */
    suspend fun get(url: String, sizePx: Int): Bitmap? {
        if (!allowed(url)) return null
        val px = sizePx.coerceIn(MIN_PX, MAX_PX)
        val key = "$url@${bucket(px)}"
        val wait: CompletableDeferred<Bitmap?>
        synchronized(lock) {
            lru[key]?.let { return it }
            val f = failed[key]
            if (f != null && System.currentTimeMillis() - f < RETRY_MS) return null
            val running = inFlight[key]
            if (running != null) {
                wait = running
            } else {
                wait = CompletableDeferred()
                inFlight[key] = wait
                scope.launch { load(key, url, px, wait) }
            }
        }
        return try { wait.await() } catch (e: Exception) { null }
    }

    private fun load(key: String, url: String, px: Int, out: CompletableDeferred<Bitmap?>) {
        var bmp: Bitmap? = null
        try {
            var data: ByteArray? = try { local(url) } catch (e: Throwable) { null }
            if (data == null || data.isEmpty()) {
                data = fetch(url)
                if (data != null && data.isNotEmpty()) {
                    try { onFetched(url, data) } catch (e: Throwable) { /* guardar la copia es un extra: nunca rompe la imagen */ }
                }
            }
            if (data != null && data.isNotEmpty()) bmp = decode(data, px)
        } catch (e: Throwable) {
            bmp = null
        }
        synchronized(lock) {
            inFlight.remove(key)
            if (bmp != null) {
                put(key, bmp)
            } else {
                if (failed.size > 200) failed.clear()
                failed[key] = System.currentTimeMillis()
            }
        }
        out.complete(bmp)
    }

    private fun put(key: String, b: Bitmap) {
        val size = b.byteCount
        if (size > maxBytes) return
        lru.remove(key)?.let { bytes -= it.byteCount }
        lru[key] = b
        bytes += size
        val it = lru.entries.iterator()
        while (bytes > maxBytes && it.hasNext()) { // el más viejo primero
            val e = it.next()
            bytes -= e.value.byteCount
            it.remove()
        }
    }

    /** Vacía todo (la pantalla se ocultó o hay poca memoria). */
    fun clear() {
        synchronized(lock) {
            lru.clear()
            bytes = 0
            failed.clear()
        }
    }

    fun usedBytes(): Int = synchronized(lock) { bytes }
    fun count(): Int = synchronized(lock) { lru.size }

    private fun bucket(px: Int) = (px + 31) / 32 * 32 // 100 y 110 comparten imagen

    companion object {
        const val MIN_PX = 32
        const val MAX_PX = 512
        private const val MAX_BYTES_IMG = 400 * 1024
        private const val RETRY_MS = 60_000L

        fun allowed(url: String): Boolean {
            if (!url.startsWith("https://") || url.length > 600) return false
            val host = url.substring(8).substringBefore('/').substringBefore('?').substringBefore(':').lowercase()
            return host.endsWith(".ytimg.com") || host == "ytimg.com" ||
                host.endsWith(".googleusercontent.com") || host.endsWith(".ggpht.com")
        }

        /** Baja una imagen (solo hosts permitidos, máx. 400 KB). null si no se pudo. Hace red: fuera del hilo principal. */
        fun download(url: String): ByteArray? {
            if (!allowed(url)) return null
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                if (c.responseCode != 200) return null
                if (c.contentLengthLong > MAX_BYTES_IMG) return null
                c.inputStream.use { inp ->
                    val out = ByteArrayOutputStream(32 * 1024)
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES_IMG) return null
                    }
                    return out.toByteArray()
                }
            } finally {
                c.disconnect()
            }
        }

        /** Decodifica ya reducida: el lado menor queda lo más cerca posible de `px` sin quedar menor (potencias de 2), en RGB_565. */
        private fun decodeSampled(data: ByteArray, px: Int): Bitmap? {
            val o = BitmapFactory.Options()
            o.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(data, 0, data.size, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return null
            var sample = 1
            val side = minOf(o.outWidth, o.outHeight)
            while (side / (sample * 2) >= px) sample *= 2
            val d = BitmapFactory.Options()
            d.inSampleSize = sample
            d.inPreferredConfig = Bitmap.Config.RGB_565
            return BitmapFactory.decodeByteArray(data, 0, data.size, d)
        }
    }
}
