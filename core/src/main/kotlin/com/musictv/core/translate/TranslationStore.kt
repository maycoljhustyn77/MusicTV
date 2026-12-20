package com.musictv.core.translate

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Traducciones ya hechas, en disco (`<filesDir>/translations/<id>-<huella>.json`). La huella cambia si cambia la letra
 * (otra fuente, otra opción) o las reglas (`TranslatePrompt.VERSION`), así nunca se muestra una traducción de otra letra.
 * Se guardan como mucho `MAX_FILES` (las más viejas se borran). Nunca lanza.
 */
class TranslationStore(private val dir: File) {

    fun get(id: String, lines: List<String>): List<String>? {
        val f = fileOf(id, lines) ?: return null
        return try {
            if (!f.isFile || f.length() > MAX_FILE) return null
            val a = JSONObject(f.readText(Charsets.UTF_8)).getJSONArray("t")
            if (a.length() != lines.size) return null
            val out = ArrayList<String>(a.length())
            for (i in 0 until a.length()) out.add(a.optString(i, ""))
            f.setLastModified(System.currentTimeMillis())
            out
        } catch (e: JSONException) {
            null
        } catch (e: IOException) {
            null
        }
    }

    fun put(id: String, lines: List<String>, tr: List<String>): Boolean {
        val f = fileOf(id, lines) ?: return false
        if (tr.size != lines.size) return false
        return try {
            dir.mkdirs()
            val a = JSONArray()
            for (s in tr) a.put(s)
            val json = JSONObject().put("t", a).toString()
            if (json.length > MAX_FILE) return false
            val tmp = File(dir, "${f.name}.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) { tmp.delete(); return false }
            }
            trim()
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun trim() {
        val files = dir.listFiles { x -> x.isFile && x.name.endsWith(".json") } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
    }

    private fun fileOf(id: String, lines: List<String>): File? {
        if (!ID_RE.matches(id)) return null
        return File(dir, "$id-${hash(lines)}.json")
    }

    companion object {
        const val MAX_FILES = 150
        const val MAX_FILE = 200_000
        private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")

        fun hash(lines: List<String>): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("v${TranslatePrompt.VERSION}\n".toByteArray(Charsets.UTF_8))
            for (l in lines) { md.update(l.toByteArray(Charsets.UTF_8)); md.update(10) }
            return md.digest().take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
