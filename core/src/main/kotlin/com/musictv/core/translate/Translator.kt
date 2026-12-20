package com.musictv.core.translate

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Traduce líneas de letra al español con la API de Gemini (REST `generateContent`, llave en el header `x-goog-api-key`).
 * Solo lógica: la red entra por `Transport` para poder probarla sin internet. Corre SIEMPRE fuera del hilo principal.
 */
class Translator(private val transport: Transport) {

    fun interface Transport {
        /** POST de JSON. Devuelve código HTTP y cuerpo (también en errores 4xx/5xx). Lanza IOException si no hay red. */
        fun post(url: String, apiKey: String, body: String): Reply
    }

    class Reply(val code: Int, val body: String)

    /** Falla con código para la interfaz: KEY_BAD, LIMIT, NO_NETWORK, BLOCKED, BAD_ANSWER, MODEL, FAILED. */
    class TranslateException(val kind: String, message: String) : Exception(message)

    /**
     * Devuelve exactamente `lines.size` textos (las líneas vacías quedan vacías). `models` = modelos a probar en orden
     * (si uno no existe — 404 — se pasa al siguiente). Un solo pedido por canción; si la IA devuelve otra cantidad de
     * líneas se pide UNA vez más avisándole.
     */
    fun translate(apiKey: String, models: List<String>, title: String, artist: String, lines: List<String>): List<String> {
        if (lines.none { it.isNotBlank() }) return lines.map { "" }
        var lastModelErr: TranslateException? = null
        for (m in models) {
            try {
                return translateWith(apiKey, m, title, artist, lines)
            } catch (e: TranslateException) {
                if (e.kind == "MODEL") { lastModelErr = e; continue }
                throw e
            }
        }
        throw lastModelErr ?: TranslateException("FAILED", "No hay modelo para traducir.")
    }

    private fun translateWith(apiKey: String, model: String, title: String, artist: String, lines: List<String>): List<String> {
        var strict = false
        var attempt = 0
        while (true) {
            val out = askOnce(apiKey, model, TranslatePrompt.userMessage(title, artist, lines, strict))
            if (out.size == lines.size) {
                // Una línea que venía vacía vuelve vacía pase lo que pase (la IA a veces rellena)
                return out.mapIndexed { i, s -> if (lines[i].isBlank()) "" else s.trim() }
            }
            if (++attempt >= 2) throw TranslateException("BAD_ANSWER", "La IA devolvió ${out.size} líneas y eran ${lines.size}.")
            strict = true
        }
    }

    private fun askOnce(apiKey: String, model: String, userText: String): List<String> {
        val body = buildRequest(userText)
        val reply = try {
            transport.post(urlOf(model), apiKey, body)
        } catch (e: java.io.IOException) {
            throw TranslateException("NO_NETWORK", "No hay conexión para traducir.")
        }
        when {
            reply.code == 404 -> throw TranslateException("MODEL", "El modelo \"$model\" no existe.")
            reply.code == 429 -> throw TranslateException("LIMIT", "Se acabó el cupo gratis de Gemini por ahora (se renueva cada día).")
            reply.code == 401 || reply.code == 403 -> throw TranslateException("KEY_BAD", "La llave de Gemini no sirve (o no tiene permiso).")
            reply.code == 400 -> {
                // 400 también es "API key not valid" en Gemini
                if (reply.body.contains("API key", ignoreCase = true) || reply.body.contains("API_KEY_INVALID"))
                    throw TranslateException("KEY_BAD", "La llave de Gemini no sirve.")
                throw TranslateException("FAILED", "Gemini rechazó el pedido (400).")
            }
            reply.code !in 200..299 -> throw TranslateException("FAILED", "Gemini respondió ${reply.code}.")
        }
        return parseResponse(reply.body)
    }

    companion object {
        const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"

        fun urlOf(model: String) = "$ENDPOINT$model:generateContent"

        fun buildRequest(userText: String): String {
            val o = JSONObject()
            o.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", TranslatePrompt.SYSTEM))))
            o.put(
                "contents",
                JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", userText))))
            )
            o.put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.4)
                    .put("maxOutputTokens", 8192)
                    .put("responseMimeType", "application/json")
                    .put("responseSchema", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
            )
            // Las letras traen groserías: sin esto Gemini a veces bloquea la canción entera
            val cats = listOf("HARM_CATEGORY_HARASSMENT", "HARM_CATEGORY_HATE_SPEECH", "HARM_CATEGORY_SEXUALLY_EXPLICIT", "HARM_CATEGORY_DANGEROUS_CONTENT")
            val ss = JSONArray()
            for (c in cats) ss.put(JSONObject().put("category", c).put("threshold", "BLOCK_NONE"))
            o.put("safetySettings", ss)
            return o.toString()
        }

        /** Saca el arreglo de textos de la respuesta de Gemini. Lanza TranslateException si vino bloqueada o mal. */
        fun parseResponse(body: String): List<String> {
            val root = try { JSONObject(body) } catch (e: JSONException) {
                throw TranslateException("BAD_ANSWER", "Respuesta ilegible de Gemini.")
            }
            val block = root.optJSONObject("promptFeedback")?.optString("blockReason", "") ?: ""
            if (block.isNotEmpty()) throw TranslateException("BLOCKED", "Gemini no quiso traducir esta letra ($block).")
            val cand = root.optJSONArray("candidates")?.optJSONObject(0)
                ?: throw TranslateException("BLOCKED", "Gemini no devolvió traducción.")
            val parts = cand.optJSONObject("content")?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                sb.append(p.optString("text", ""))
            }
            val text = sb.toString().trim()
            if (text.isEmpty()) {
                val fr = cand.optString("finishReason", "")
                throw TranslateException("BLOCKED", "Gemini no devolvió traducción${if (fr.isNotEmpty()) " ($fr)" else ""}.")
            }
            return parseArray(text)
        }

        /** Acepta el arreglo limpio; si vino envuelto en ``` lo desenvuelve (por si la IA no obedece). */
        fun parseArray(text: String): List<String> {
            var t = text.trim()
            if (t.startsWith("```")) {
                t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```").trim().removeSuffix("```").trim()
            }
            val arr = try { JSONArray(t) } catch (e: JSONException) {
                throw TranslateException("BAD_ANSWER", "La IA no devolvió una lista válida.")
            }
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val v = arr.opt(i)
                out.add(if (v is String) v else v?.toString() ?: "")
            }
            return out
        }
    }
}

/** Transporte real (HttpURLConnection, sin librerías nuevas). */
class HttpTransport : Translator.Transport {
    override fun post(url: String, apiKey: String, body: String): Translator.Reply {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            val data = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(data.size)
            conn.outputStream.use { it.write(data) }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
            return Translator.Reply(code, text)
        } finally {
            conn.disconnect()
        }
    }
}
