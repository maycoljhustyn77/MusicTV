package com.musictv.core.pair

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Celulares emparejados (máximo 5). En disco SOLO se guarda el hash SHA-256 del token (nunca el token), el nombre y
 * la última vez visto. Todo es rápido (archivo chico) y está protegido con un candado: se puede llamar desde cualquier hilo.
 */
class DeviceStore(private val file: File) {

    data class Dev(val id: String, val name: String, val hash: String, val lastSeenMs: Long)

    private val lock = Any()
    private val list = ArrayList<Dev>()

    init {
        synchronized(lock) {
            try {
                if (file.isFile && file.length() < 64 * 1024) {
                    val a = JSONArray(file.readText(Charsets.UTF_8))
                    for (i in 0 until a.length()) {
                        val o = a.optJSONObject(i) ?: continue
                        val id = o.optString("id", "")
                        val h = o.optString("hash", "")
                        if (!ID_RE.matches(id) || !HASH_RE.matches(h) || list.size >= MAX) continue
                        list.add(Dev(id, o.optString("name", "Celular").take(40), h, o.optLong("lastSeenMs", 0L)))
                    }
                }
            } catch (e: Exception) {
                list.clear() // archivo dañado: se empieza de cero (los celulares tendrán que emparejar otra vez)
            }
        }
    }

    fun list(): List<Dev> = synchronized(lock) { list.toList() }

    fun get(id: String): Dev? = synchronized(lock) { list.firstOrNull { it.id == id } }

    /** ¿Se puede agregar este id? (ya existe = se reemplaza; si no, hace falta lugar). */
    fun canAdd(id: String): Boolean = synchronized(lock) { list.any { it.id == id } || list.size < MAX }

    /** Agrega (o reemplaza) un celular. false si no hay lugar o no se pudo escribir. */
    fun add(id: String, name: String, tokenHash: String, nowMs: Long): Boolean = synchronized(lock) {
        if (!ID_RE.matches(id) || !HASH_RE.matches(tokenHash)) return false
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0 && list.size >= MAX) return false
        val d = Dev(id, name.take(40), tokenHash, nowMs)
        val before = list.toList()
        if (idx >= 0) list[idx] = d else list.add(d)
        if (!save()) { list.clear(); list.addAll(before); return false }
        true
    }

    /** Busca por el hash del token (comparación de tiempo constante sobre todos). */
    fun findByHash(hash: String): Dev? = synchronized(lock) {
        var found: Dev? = null
        val h = hash.toByteArray(Charsets.US_ASCII)
        for (d in list) {
            if (MessageDigest.isEqual(h, d.hash.toByteArray(Charsets.US_ASCII))) found = d
        }
        found
    }

    fun touch(id: String, nowMs: Long) = synchronized(lock) {
        val i = list.indexOfFirst { it.id == id }
        if (i >= 0) { list[i] = list[i].copy(lastSeenMs = nowMs); save() }
        Unit
    }

    fun remove(id: String): Boolean = synchronized(lock) {
        val r = list.removeAll { it.id == id }
        if (r) save()
        r
    }

    fun clear() = synchronized(lock) {
        list.clear()
        save()
        Unit
    }

    private fun save(): Boolean {
        return try {
            val a = JSONArray()
            for (d in list) {
                a.put(JSONObject().put("id", d.id).put("name", d.name).put("hash", d.hash).put("lastSeenMs", d.lastSeenMs))
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(a.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) { tmp.delete(); return false }
            }
            true
        } catch (e: IOException) {
            false
        }
    }

    companion object {
        const val MAX = 5
        private val ID_RE = Regex("^[A-Za-z0-9_.:-]{1,64}$")
        private val HASH_RE = Regex("^[0-9a-f]{64}$")
        fun validId(id: String) = ID_RE.matches(id)
    }
}
