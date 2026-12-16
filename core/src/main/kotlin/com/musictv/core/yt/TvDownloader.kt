package com.musictv.core.yt

import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Cliente HTTP que NewPipeExtractor necesita (`NewPipe.init(Downloader)`).
 * Usa HttpURLConnection del sistema, así no sumamos otra librería.
 * Siempre se llama fuera del hilo principal (el núcleo lo corre en su propio executor).
 */
class TvDownloader : Downloader() {

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val conn = URL(request.url()).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = request.httpMethod()
            conn.connectTimeout = 15_000
            conn.readTimeout = 25_000
            conn.instanceFollowRedirects = true

            // Los headers que manda el extractor mandan; el user-agent de respaldo solo si no vino ninguno
            for ((name, values) in request.headers()) {
                if (values.isEmpty()) continue
                // Accept-Encoding lo negocia Android solo (así también descomprime); si lo forzáramos, nos llegaría comprimido
                if (name.equals("Accept-Encoding", ignoreCase = true)) continue
                conn.setRequestProperty(name, values[0])
                for (i in 1 until values.size) conn.addRequestProperty(name, values[i])
            }
            if (conn.getRequestProperty("User-Agent") == null) {
                conn.setRequestProperty("User-Agent", WEB_USER_AGENT)
            }

            val data = request.dataToSend()
            if (data != null && data.isNotEmpty()) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(data.size)
                conn.outputStream.use { it.write(data) }
            }

            val code = conn.responseCode
            if (code == 429) {
                // YouTube pide verificación: demasiadas consultas desde esta conexión
                throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            }

            var stream: InputStream? = if (code >= 400) conn.errorStream else conn.inputStream
            if (stream != null && "gzip".equals(conn.contentEncoding, ignoreCase = true)) {
                stream = GZIPInputStream(stream)
            }
            val body = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""

            val headers = HashMap<String, List<String>>()
            for ((k, v) in conn.headerFields) {
                if (k != null) headers[k] = v
            }
            return Response(code, conn.responseMessage ?: "", headers, body, conn.url.toString())
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** User-agent "de navegador" para las páginas web de YouTube. */
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    }
}
