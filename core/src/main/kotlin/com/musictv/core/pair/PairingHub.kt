package com.musictv.core.pair

import com.musictv.core.api.CoreEvent
import com.musictv.core.api.Err
import com.musictv.core.api.MusicTvCore
import com.musictv.core.api.PairedDevice
import com.musictv.core.api.PairingState
import com.musictv.core.api.PlayerState
import com.musictv.core.api.QueueState
import com.musictv.core.api.StemMode
import com.musictv.core.api.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Servidor de emparejado y control remoto (CONTRACT-TV sección 4): TCP, un mensaje JSON por línea.
 * Corre en hilos propios (uno de aceptar + dos por celular: lector y escritor); NO toca el hilo principal.
 * Los comandos del celular se pasan a `core` (que ya los manda al hilo principal por su cuenta).
 *
 * @param lyrics guarda la letra que manda el celular; devuelve el nivel o null si no se pudo leer.
 * @param onChange algo del estado de emparejado cambió (celulares, conexión, bloqueo): se vuelve a pedir `snapshot()`.
 * @param onEvent PhoneConnected / PhoneDisconnected.
 * @param stems recibe las partes separadas (voz/música) que sube el celular; si es null responde `NOT_READY`.
 * @param allowLoopback solo para pruebas en un PC: acepta conexiones desde 127.0.0.1.
 */
class PairingHub(
    private val store: DeviceStore,
    private val core: MusicTvCore,
    private val tvName: String,
    private val lyrics: (id: String, format: String, text: String) -> String?,
    private val onChange: () -> Unit,
    private val onEvent: (CoreEvent) -> Unit,
    private val allowLoopback: Boolean = testAllowLoopback,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val codeTtlMs: Long = 120_000L,
    private val hostProvider: () -> String? = { localHost() },
    private val preferredPort: Int = DEFAULT_PORT,
    private val stems: StemSink? = null
) {

    // ---------- estado (todo bajo `lock`) ----------
    private val lock = Any()
    private val rnd = SecureRandom()
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var port = 0
    private var startError: String? = null

    private var active = false
    private var code = ""
    private var prevCode = ""
    private var codeExpiresAt = 0L
    private var host: String? = null
    private var badCount = 0
    private var lockLevel = 0
    private var lockedUntil = 0L

    private val clients = ArrayList<Client>()

    private var lastStateKey = ""
    private var lastStateSentAt = 0L
    private var lastStateJson: String? = null
    private var lastQueueJson: String? = null

    // ===================== arranque =====================

    /** Abre el puerto (48750 o, si está ocupado, uno libre). Devuelve el código de error o null si todo bien. */
    fun start(): String? = synchronized(lock) {
        if (server != null) return null
        var s: ServerSocket? = null
        try {
            s = try {
                ServerSocket(preferredPort).also { it.reuseAddress = true }
            } catch (e: IOException) {
                ServerSocket(0)
            }
        } catch (e: IOException) {
            startError = Err.PORT_BUSY
            return startError
        }
        server = s
        port = s!!.localPort
        startError = null
        val srv: ServerSocket = s
        acceptThread = Thread({ acceptLoop(srv) }, "tv-pair-accept").apply { isDaemon = true; start() }
        null
    }

    fun port(): Int = synchronized(lock) { port }

    fun tvNameForNsd(): String = tvName

    fun stop() {
        val toClose: List<Client>
        synchronized(lock) {
            try { server?.close() } catch (_: IOException) {}
            server = null
            active = false
            code = ""
            toClose = clients.toList()
            clients.clear()
        }
        for (c in toClose) c.close()
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (!srv.isClosed) {
            val sock = try { srv.accept() } catch (e: IOException) { break }
            try {
                val addr = sock.inetAddress
                val total = synchronized(lock) { clients.size }
                if (total >= MAX_CONNECTIONS) { sock.close(); continue }
                val c = Client(sock)
                if (!isLocal(addr)) {
                    c.sendNow(err(Err.NOT_LOCAL, "Solo se acepta desde la red de la casa.", null))
                    c.close()
                    continue
                }
                synchronized(lock) { clients.add(c) }
                c.startThreads()
            } catch (e: Exception) {
                try { sock.close() } catch (_: IOException) {}
            }
        }
    }

    private fun isLocal(a: InetAddress): Boolean {
        if (a.isLoopbackAddress) return allowLoopback
        if (a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        if (a is Inet6Address) return (a.address[0].toInt() and 0xFE) == 0xFC // fc00::/7
        return false
    }

    // ===================== pantalla "Emparejar" =====================

    fun startPairing() {
        synchronized(lock) {
            active = true
            badCount = 0 // el bloqueo (si hay) sigue: solo unlock() lo quita
            newCode()
        }
        onChange()
    }

    fun stopPairing() {
        synchronized(lock) {
            active = false
            code = ""
            prevCode = ""
        }
        onChange()
    }

    /** Se llama cada segundo mientras la pantalla está abierta: renueva el código que caducó. */
    fun tick() {
        var changed = false
        synchronized(lock) {
            if (active && now() >= codeExpiresAt) { newCode(); changed = true }
        }
        if (changed) onChange()
    }

    private fun newCode() {
        prevCode = code
        var c: String
        do { c = "%06d".format(rnd.nextInt(1_000_000)) } while (c == prevCode)
        code = c
        codeExpiresAt = now() + codeTtlMs
        host = hostProvider()
    }

    fun unlock() {
        synchronized(lock) {
            lockedUntil = 0L
            lockLevel = 0
            badCount = 0
        }
        onChange()
    }

    fun snapshot(): PairingState = synchronized(lock) {
        val t = now()
        val locked = if (lockedUntil > t) ((lockedUntil - t + 999) / 1000).toInt() else 0
        val connectedIds = clients.filter { it.authed }.mapNotNull { it.devId }.toSet()
        val devs = store.list().map { PairedDevice(it.id, it.name, it.lastSeenMs, it.id in connectedIds) }
        val h = host
        val err = when {
            server == null -> startError ?: Err.NO_NETWORK
            active && h == null -> Err.NO_NETWORK
            else -> null
        }
        if (!active) {
            PairingState(false, "", "", h ?: "", port, 0, locked, devs, err)
        } else {
            val exp = ((codeExpiresAt - t + 999) / 1000).toInt().coerceIn(0, (codeTtlMs / 1000).toInt())
            PairingState(
                active = true,
                code = code,
                qrText = if (h != null) "musictv://$h:$port?code=$code" else "",
                host = h ?: "",
                port = port,
                expiresInSec = exp,
                lockedForSec = locked,
                devices = devs,
                error = err
            )
        }
    }

    fun clientCount(): Int = synchronized(lock) { clients.count { it.authed } }

    // ===================== revocar =====================

    fun revoke(id: String) {
        val victims = synchronized(lock) { clients.filter { it.devId == id } }
        store.remove(id)
        for (c in victims) c.close()
        onChange()
    }

    fun revokeAll() {
        val victims = synchronized(lock) { clients.filter { it.authed } }
        store.clear()
        for (c in victims) c.close()
        onChange()
    }

    // ===================== lo que la tele manda al celular =====================

    fun publishState(s: PlayerState) {
        val nowMs = now()
        val t = s.track
        val key = "${s.playing}|${s.buffering}|${t?.id}|${s.volume}|${s.stem}|${s.stemsAvailable}|${s.durationSec.toInt()}|${s.autoplay}|${s.error}|${s.queueIndex}"
        val json: String
        val targets: List<Client>
        synchronized(lock) {
            if (clients.none { it.authed }) {
                lastStateKey = ""
                lastStateJson = stateJson(s)
                return
            }
            val same = key == lastStateKey
            if (same && nowMs - lastStateSentAt < MIN_STATE_GAP_MS) return
            lastStateKey = key
            lastStateSentAt = nowMs
            json = stateJson(s)
            lastStateJson = json
            targets = clients.filter { it.authed }
        }
        for (c in targets) c.offerState(json)
    }

    fun publishQueue(q: QueueState) {
        val json = queueJson(q)
        val targets: List<Client>
        synchronized(lock) {
            if (json == lastQueueJson) return
            lastQueueJson = json
            targets = clients.filter { it.authed }
        }
        for (c in targets) c.offerQueue(json)
    }

    /** Manda una lista a todos los celulares conectados. Devuelve a cuántos. */
    fun broadcastPlaylist(name: String, tracks: List<Track>): Int {
        val a = org.json.JSONArray()
        for (t in tracks) {
            val o = JSONObject().put("id", t.id).put("title", t.title).put("artist", t.artist)
            if (t.durationSec > 0) o.put("durationSec", t.durationSec)
            a.put(o)
        }
        val line = JSONObject().put("t", "playlist").put("v", 1).put("name", name).put("tracks", a).toString()
        val targets = synchronized(lock) { clients.filter { it.authed } }
        for (c in targets) c.send(line)
        return targets.size
    }

    fun broadcastError(code: String, message: String) {
        val line = err(code, message, null)
        val targets = synchronized(lock) { clients.filter { it.authed } }
        for (c in targets) c.send(line)
    }

    private fun stateJson(s: PlayerState): String {
        val t = s.track
        val o = JSONObject()
        o.put("t", "state")
        o.put("playing", s.playing)
        o.put("positionSec", Math.round(s.positionSec * 100.0) / 100.0)
        o.put("durationSec", Math.round(s.durationSec * 100.0) / 100.0)
        o.put("title", t?.title ?: "")
        o.put("artist", t?.artist ?: "")
        o.put("id", t?.id ?: "")
        o.put("volume", s.volume)
        o.put("stem", s.stem.name.lowercase())
        o.put("stemsAvailable", s.stemsAvailable)
        o.put("buffering", s.buffering)
        o.put("autoplay", s.autoplay)
        o.put("queueIndex", s.queueIndex)
        if (s.error != null) o.put("error", s.error)
        return o.toString()
    }

    private fun queueJson(q: QueueState): String {
        val a = JSONArray()
        for (t in q.items.take(100)) {
            a.put(JSONObject().put("id", t.id).put("title", t.title.take(200)).put("artist", t.artist.take(200)).put("durationSec", t.durationSec))
        }
        return JSONObject().put("t", "queue").put("index", q.index).put("items", a).toString()
    }

    private fun err(code: String, message: String, n: Any?, retryAfterSec: Int = 0): String {
        val o = JSONObject().put("t", "error").put("code", code).put("message", message)
        if (n != null) o.put("n", n)
        if (retryAfterSec > 0) o.put("retryAfterSec", retryAfterSec)
        return o.toString()
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    // ===================== un celular =====================

    private inner class Client(val sock: Socket) {
        @Volatile var authed = false
        @Volatile var devId: String? = null
        @Volatile var name = ""
        @Volatile private var closed = false
        private val q = LinkedBlockingQueue<String>(64)
        private val pendState = AtomicReference<String?>(null)
        private val pendQueue = AtomicReference<String?>(null)
        @Volatile private var writing = false
        @Volatile private var writeStart = 0L
        private var badMsgs = 0
        private var winStart = 0L
        private var winCount = 0

        fun startThreads() {
            Thread({ readLoop() }, "tv-pair-read").apply { isDaemon = true; start() }
            Thread({ writeLoop() }, "tv-pair-write").apply { isDaemon = true; start() }
        }

        fun send(line: String) {
            if (closed) return
            if (!q.offer(line)) close() // el celular no lee: se corta
        }

        fun offerState(json: String) { pendState.set(json); q.offer("") }
        fun offerQueue(json: String) { pendQueue.set(json); q.offer("") }

        /** Escritura directa (solo para el rechazo inicial, antes de arrancar los hilos). */
        fun sendNow(line: String) {
            try {
                sock.soTimeout = 2000
                sock.getOutputStream().write((line + "\n").toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
            } catch (_: IOException) {}
        }

        fun close() {
            if (closed) return
            closed = true
            try { sock.close() } catch (_: IOException) {}
            q.offer("")
            var wasAuthed = false
            synchronized(lock) {
                clients.remove(this)
                wasAuthed = authed
            }
            stems?.abort(this) // si estaba subiendo una parte, se tira lo recibido
            if (wasAuthed) {
                authed = false
                devId?.let { store.touch(it, now()) }
                onEvent(CoreEvent.PhoneDisconnected(name))
                onChange()
            }
        }

        private fun writeLoop() {
            try {
                val out = sock.getOutputStream()
                while (!closed) {
                    val m = q.poll(500, TimeUnit.MILLISECONDS)
                    if (closed) break
                    if (m != null && m.isNotEmpty()) write(out, m)
                    // se vacía la cola de mensajes sueltos antes de mirar cola/estado
                    while (true) {
                        val x = q.poll() ?: break
                        if (x.isNotEmpty()) write(out, x)
                    }
                    pendQueue.getAndSet(null)?.let { write(out, it) }
                    pendState.getAndSet(null)?.let { write(out, it) }
                }
            } catch (e: Exception) {
                // socket cerrado
            } finally {
                close()
            }
        }

        private fun write(out: java.io.OutputStream, line: String) {
            writeStart = now()
            writing = true
            try {
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            } finally {
                writing = false
            }
        }

        private fun readLoop() {
            try {
                sock.soTimeout = PRE_AUTH_TIMEOUT_MS
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream(), 8192)
                val buf = ByteArrayOutputStream(1024)
                while (!closed) {
                    buf.reset()
                    var tooBig = false
                    while (true) {
                        val b = input.read()
                        if (b < 0) return
                        if (b == '\n'.code) break
                        if (!tooBig) {
                            buf.write(b)
                            val lim = if (authed) MAX_LYRICS_LINE else MAX_PRE_AUTH_LINE
                            if (buf.size() > lim) tooBig = true
                        }
                    }
                    if (tooBig) {
                        send(err(Err.TOO_BIG, "El mensaje es demasiado grande.", null))
                        flushAndClose()
                        return
                    }
                    if (!rateOk()) {
                        send(err(Err.BAD_MESSAGE, "Demasiados mensajes seguidos.", null))
                        flushAndClose()
                        return
                    }
                    if (writing && now() - writeStart > WRITE_STUCK_MS) return // el celular no lee desde hace rato
                    handleLine(String(buf.toByteArray(), Charsets.UTF_8).trim(), buf.size())
                }
            } catch (e: IOException) {
                // se cortó o se agotó el tiempo
            } catch (e: Throwable) {
                // nada de lo que mande el celular debe tumbar la app
            } finally {
                close()
            }
        }

        private fun flushAndClose() {
            // da un momento a que el escritor mande el último aviso
            try { Thread.sleep(150) } catch (_: InterruptedException) {}
            close()
        }

        private fun rateOk(): Boolean {
            val t = now()
            if (t - winStart > 1000) { winStart = t; winCount = 0 }
            winCount++
            return winCount <= MAX_MSGS_PER_SEC
        }

        private fun handleLine(line: String, size: Int) {
            if (line.isEmpty()) return
            val j = try { JSONObject(line) } catch (e: Exception) { null }
            if (j == null) {
                send(err(Err.BAD_MESSAGE, "Mensaje ilegible.", null))
                if (++badMsgs >= 5) close()
                return
            }
            val t = (j.opt("t") as? String) ?: ""
            val n = echoOf(j)
            if (size > MAX_LINE && t != "lyrics" && t != "playlist") {
                send(err(Err.TOO_BIG, "El mensaje es demasiado grande.", n))
                flushAndClose()
                return
            }
            if (!authed) {
                when (t) {
                    "pair" -> doPair(j, n)
                    "hello" -> doHello(j, n)
                    else -> send(err(Err.UNAUTHORIZED, "Primero hay que emparejar o saludar con el token.", n))
                }
                return
            }
            handleAuthed(t, j, n)
        }

        private fun versionOk(j: JSONObject, n: Any?): Boolean {
            val v = j.opt("v")
            if (v is Number && v.toInt() == 1) return true
            send(err(Err.UNSUPPORTED_VERSION, "Esta tele habla la versión 1.", n))
            return false
        }

        private fun doPair(j: JSONObject, n: Any?) {
            if (!versionOk(j, n)) return
            val given = (j.opt("code") as? String) ?: ""
            val phoneName = cleanText(j.opt("name") as? String, 40).ifBlank { "Celular" }
            val wantedId = (j.opt("deviceId") as? String)?.takeIf { DeviceStore.validId(it) }
            var reply: String? = null
            var welcomeToken: String? = null
            var changed = false
            synchronized(lock) {
                val t = now()
                if (!active) {
                    reply = err(Err.NOT_PAIRING, "La tele no está en la pantalla de emparejar.", n)
                } else if (lockedUntil > t) {
                    reply = err(Err.LOCKED, "Demasiados códigos malos. Espera.", n, ((lockedUntil - t + 999) / 1000).toInt())
                } else {
                    val ok = given.length == 6 && MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), code.toByteArray(Charsets.UTF_8))
                    val wasPrev = !ok && prevCode.isNotEmpty() && given == prevCode
                    if (wasPrev) {
                        reply = err(Err.CODE_EXPIRED, "Ese código caducó. Mira el nuevo en la tele.", n) // no cuenta como malo
                    } else if (!ok) {
                        badCount++
                        if (badCount >= MAX_BAD_CODES) {
                            lockLevel++
                            val secs = minOf(MAX_LOCK_SEC, BASE_LOCK_SEC shl (lockLevel - 1).coerceAtMost(10))
                            lockedUntil = t + secs * 1000L
                            badCount = 0
                            reply = err(Err.LOCKED, "Demasiados códigos malos. Espera.", n, secs)
                        } else {
                            reply = err(Err.BAD_CODE, "Código incorrecto.", n)
                        }
                        changed = true
                    } else {
                        val id = wantedId ?: randomId()
                        if (!store.canAdd(id)) {
                            reply = err(Err.TOO_MANY_DEVICES, "Ya hay 5 celulares. Desvincula uno en la tele.", n)
                        } else if (authedCountLocked() >= MAX_CLIENTS) {
                            reply = err(Err.TOO_MANY_CLIENTS, "Ya hay 2 celulares conectados.", n)
                        } else {
                            val token = randomHex(32)
                            if (!store.add(id, phoneName, sha256Hex(token), t)) {
                                reply = err(Err.BAD_MESSAGE, "No pude guardar el emparejado.", n)
                            } else {
                                badCount = 0
                                lockLevel = 0
                                devId = id
                                name = phoneName
                                authed = true
                                welcomeToken = token
                                newCode() // el código es de un solo uso
                                changed = true
                            }
                        }
                    }
                }
            }
            val tok = welcomeToken
            if (tok != null) {
                send(welcome(n, tok))
                afterAuth()
            } else {
                send(reply!!)
                if (changed) onChange()
            }
        }

        private fun doHello(j: JSONObject, n: Any?) {
            if (!versionOk(j, n)) return
            val token = (j.opt("token") as? String) ?: ""
            if (!TOKEN_RE.matches(token)) {
                send(err(Err.BAD_TOKEN, "Token inválido.", n))
                return
            }
            val dev = store.findByHash(sha256Hex(token))
            if (dev == null) {
                send(err(Err.BAD_TOKEN, "Esta tele ya no te conoce. Empareja otra vez.", n))
                return
            }
            var tooMany = false
            synchronized(lock) {
                if (authedCountLocked() >= MAX_CLIENTS) tooMany = true
                else {
                    devId = dev.id
                    name = cleanText(j.opt("name") as? String, 40).ifBlank { dev.name }
                    authed = true
                }
            }
            if (tooMany) {
                send(err(Err.TOO_MANY_CLIENTS, "Ya hay 2 celulares conectados.", n))
                return
            }
            send(welcome(n, null))
            afterAuth()
        }

        private fun authedCountLocked(): Int = clients.count { it.authed && it !== this }

        private fun afterAuth() {
            try { sock.soTimeout = AUTH_TIMEOUT_MS } catch (_: IOException) {}
            val st: String?
            val qu: String?
            synchronized(lock) { st = lastStateJson; qu = lastQueueJson }
            if (qu != null) pendQueue.set(qu)
            if (st != null) pendState.set(st)
            q.offer("")
            onEvent(CoreEvent.PhoneConnected(name))
            onChange()
        }

        private fun welcome(n: Any?, token: String?): String {
            val o = JSONObject().put("t", "welcome").put("v", 1).put("tvName", tvName)
            if (token != null) o.put("token", token)
            if (n != null) o.put("n", n)
            return o.toString()
        }

        // ---------- comandos ----------

        private fun handleAuthed(t: String, j: JSONObject, n: Any?) {
            when (t) {
                "ping" -> send(JSONObject().put("t", "pong").also { if (n != null) it.put("n", n) }.toString())
                "pause" -> core.pause()
                "resume" -> core.resume()
                "next" -> core.next()
                "prev" -> core.prev()
                "clearQueue" -> core.clearQueue()
                "play", "enqueue", "playNext" -> {
                    val tr = trackOf(j, n) ?: return
                    when (t) {
                        "play" -> core.play(tr)
                        "enqueue" -> core.enqueue(tr)
                        else -> core.playNext(tr)
                    }
                }
                "seek" -> {
                    val s = (j.opt("sec") as? Number)?.toDouble()
                    if (s == null || s.isNaN() || s.isInfinite() || s < 0.0 || s > 1_000_000.0) return bad(n, "sec fuera de rango")
                    core.seek(s)
                }
                "volume" -> {
                    val v = intOf(j, "v", 0, 100) ?: return bad(n, "v debe ser 0 a 100")
                    core.setVolume(v)
                }
                "autoplay" -> {
                    val on = j.opt("on") as? Boolean ?: return bad(n, "on debe ser true o false")
                    core.setAutoplay(on)
                }
                "playlist" -> {
                    val name = cleanText(j.opt("name") as? String, 100).trim()
                    if (name.isEmpty()) return bad(n, "name no puede estar vacío")
                    val arr = j.opt("tracks") as? org.json.JSONArray ?: return bad(n, "tracks debe ser una lista")
                    if (arr.length() == 0 || arr.length() > MAX_PLAYLIST_TRACKS) return bad(n, "tracks: de 1 a $MAX_PLAYLIST_TRACKS canciones")
                    val list = ArrayList<Track>(arr.length())
                    for (i in 0 until arr.length()) {
                        val o = arr.opt(i) as? JSONObject ?: return bad(n, "tracks[$i] debe ser un objeto")
                        val id = o.opt("id") as? String
                        if (id == null || !ID_RE.matches(id)) { send(err(Err.BAD_ID, "tracks[$i]: id de canción inválido.", n)); return }
                        val d = (o.opt("durationSec") as? Number)?.toDouble() ?: 0.0
                        if (d.isNaN() || d < 0.0 || d > 86_400.0) return bad(n, "tracks[$i].durationSec fuera de rango")
                        list.add(Track("youtube", id, cleanText(o.opt("title") as? String, 200), cleanText(o.opt("artist") as? String, 200), d.toInt(), null))
                    }
                    onEvent(CoreEvent.PlaylistReceived(name, list))
                    send(JSONObject().put("t", "playlistOk").put("name", name).put("count", list.size).also { if (n != null) it.put("n", n) }.toString())
                }
                "translate" -> {
                    val on = j.opt("on") as? Boolean ?: return bad(n, "on debe ser true o false")
                    core.setTranslationEnabled(on)
                    send(JSONObject().put("t", "translateOk").put("on", on).also { if (n != null) it.put("n", n) }.toString())
                }
                "translateKey" -> {
                    // key = "" (o null) borra la llave. La llave NUNCA se devuelve ni se escribe en el log.
                    val k = j.opt("key")
                    if (k != null && k !is String && k != JSONObject.NULL) return bad(n, "key debe ser texto")
                    val key = (k as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    if (key != null && key.length > 200) return bad(n, "key demasiado larga")
                    core.setTranslationKey(key)
                    send(JSONObject().put("t", "translateKeyOk").put("hasKey", key != null).also { if (n != null) it.put("n", n) }.toString())
                }
                "dequeue" -> core.removeFromQueue(intOf(j, "index", 0, 1000) ?: return bad(n, "index fuera de rango"))
                "playIndex" -> core.playQueueIndex(intOf(j, "index", 0, 1000) ?: return bad(n, "index fuera de rango"))
                "move" -> {
                    val a = intOf(j, "from", 0, 1000) ?: return bad(n, "from fuera de rango")
                    val b = intOf(j, "to", 0, 1000) ?: return bad(n, "to fuera de rango")
                    core.moveInQueue(a, b)
                }
                "stem" -> {
                    val m = when (j.opt("mode") as? String) {
                        "both" -> StemMode.BOTH
                        "voice" -> StemMode.VOICE
                        "music" -> StemMode.MUSIC
                        else -> return bad(n, "mode debe ser both, voice o music")
                    }
                    core.setStem(m)
                }
                "lyrics" -> {
                    val id = j.opt("id") as? String
                    if (id == null || !ID_RE.matches(id)) return send(err(Err.BAD_ID, "Id de canción inválido.", n))
                    val fmt = j.opt("format") as? String
                    val text = j.opt("text") as? String
                    if ((fmt != "json" && fmt != "lrc") || text == null) return bad(n, "falta format o text")
                    val level = lyrics(id, fmt, text)
                    if (level == null) send(err(Err.LYRICS_BAD, "No pude leer esa letra.", n))
                    else send(JSONObject().put("t", "lyricsOk").put("id", id).put("level", level).also { if (n != null) it.put("n", n) }.toString())
                }
                "unpair" -> {
                    devId?.let { store.remove(it) }
                    close()
                }
                "stemBegin", "stemChunk", "stemEnd" -> handleStem(t, j, n)
                "stemAbort" -> {
                    // el celular canceló la subida: se tira lo recibido y la tele queda libre para otra subida al instante
                    stems?.abort(this)
                    send(JSONObject().put("t", "stemAborted").also { if (n != null) it.put("n", n) }.toString())
                }
                "pair", "hello" -> bad(n, "ya estás conectado")
                else -> bad(n, "tipo de mensaje desconocido")
            }
        }

        // ---------- partes separadas (voz / música) ----------

        private fun stemReply(t: String, id: String, part: String, n: Any?, seq: Int? = null): String {
            val o = JSONObject().put("t", t).put("id", id).put("part", part)
            if (seq != null) o.put("seq", seq)
            if (n != null) o.put("n", n)
            return o.toString()
        }

        private fun handleStem(t: String, j: JSONObject, n: Any?) {
            val sink = stems ?: return send(err(Err.NOT_READY, "Las partes separadas no están disponibles.", n))
            val id = j.opt("id") as? String
            if (id == null || !ID_RE.matches(id)) return send(err(Err.BAD_ID, "Id de canción inválido.", n))
            val part = j.opt("part") as? String
            if (part != "voice" && part != "music") return bad(n, "part debe ser voice o music")
            when (t) {
                "stemBegin" -> {
                    val bytes = (j.opt("bytes") as? Number)?.toDouble()
                    val sha = j.opt("sha256") as? String
                    if (bytes == null || bytes.isNaN() || bytes != Math.floor(bytes) || bytes < 1.0 || bytes > 4.0e9 || sha == null) return bad(n, "faltan bytes o sha256")
                    val e = sink.begin(this, id, part, bytes.toLong(), sha)
                    if (e == null) send(stemReply("stemReady", id, part, n)) else send(err(e, stemMessage(e), n))
                }
                "stemChunk" -> {
                    val seq = intOf(j, "seq", 0, 1_000_000)
                    val b64 = j.opt("data") as? String
                    if (seq == null || b64 == null || b64.length > 48 * 1024) { sink.abort(this); return bad(n, "faltan seq o data") }
                    val raw = try { java.util.Base64.getDecoder().decode(b64) } catch (e: IllegalArgumentException) { sink.abort(this); return bad(n, "data no es base64") }
                    val e = sink.chunk(this, id, part, seq, raw)
                    if (e == null) send(stemReply("stemAck", id, part, n, seq)) else send(err(e, stemMessage(e), n))
                }
                else -> {
                    val e = sink.end(this, id, part)
                    if (e == null) send(stemReply("stemOk", id, part, n)) else send(err(e, stemMessage(e), n))
                }
            }
        }

        private fun stemMessage(code: String) = when (code) {
            Err.BUSY -> "Ya hay otra parte subiéndose."
            Err.STEM_TOO_BIG -> "Ese archivo pasa de 25 MB."
            Err.STORAGE_FULL -> "No hay espacio en la tele para esa parte."
            Err.STEM_BAD -> "El archivo no llegó completo o está dañado."
            else -> "Mensaje de parte separada inválido."
        }

        private fun bad(n: Any?, msg: String) = send(err(Err.BAD_MESSAGE, msg, n))

        private fun intOf(j: JSONObject, k: String, lo: Int, hi: Int): Int? {
            val v = j.opt(k) as? Number ?: return null
            val d = v.toDouble()
            if (d.isNaN() || d != Math.floor(d) || d < lo || d > hi) return null
            return d.toInt()
        }

        private fun trackOf(j: JSONObject, n: Any?): Track? {
            val id = j.opt("id") as? String
            if (id == null || !ID_RE.matches(id)) { send(err(Err.BAD_ID, "Id de canción inválido.", n)); return null }
            val srcRaw = j.opt("source")
            val src = if (srcRaw == null || j.isNull("source")) "youtube" else srcRaw as? String
            if (src == null || (src != "youtube" && src != "offline")) { bad(n, "source debe ser youtube u offline"); return null }
            return Track(src, id, cleanText(j.opt("title") as? String, 200), cleanText(j.opt("artist") as? String, 200), 0, null)
        }

        private fun echoOf(j: JSONObject): Any? {
            val v = j.opt("n")
            return when (v) {
                is Int, is Long -> v
                is Double -> if (v == Math.floor(v) && Math.abs(v) < 1e9) v.toLong() else null
                is String -> if (v.length <= 32) cleanText(v, 32) else null
                else -> null
            }
        }
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        rnd.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun randomId(): String = "tv" + randomHex(8)

    companion object {
        const val DEFAULT_PORT = 48750

        /** SOLO para pruebas en un PC (nunca se activa en la app): deja entrar conexiones desde 127.0.0.1. */
        @Volatile
        internal var testAllowLoopback = false
        private const val MAX_CONNECTIONS = 6          // conexiones abiertas (con o sin emparejar)
        private const val MAX_CLIENTS = 2              // celulares ya identificados a la vez
        private const val MAX_PRE_AUTH_LINE = 4 * 1024 // antes de identificarse
        private const val MAX_LINE = 64 * 1024
        private const val MAX_LYRICS_LINE = 512 * 1024
        /** Canciones por lista (en los dos sentidos). */
        const val MAX_PLAYLIST_TRACKS = 300
        private const val PRE_AUTH_TIMEOUT_MS = 10_000
        private const val AUTH_TIMEOUT_MS = 60_000
        private const val WRITE_STUCK_MS = 10_000L
        private const val MAX_MSGS_PER_SEC = 500 // una subida de partes manda cientos de trozos por segundo en una red buena
        private const val MAX_BAD_CODES = 5
        private const val BASE_LOCK_SEC = 60
        private const val MAX_LOCK_SEC = 600
        private const val MIN_STATE_GAP_MS = 400L
        private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
        private val TOKEN_RE = Regex("^[0-9a-f]{64}$")

        /** Texto de afuera: sin caracteres de control y con tope de largo. */
        fun cleanText(s: String?, max: Int): String {
            if (s == null) return ""
            val sb = StringBuilder()
            for (ch in s) {
                if (ch.code < 32 || ch.code == 127) continue
                sb.append(ch)
                if (sb.length >= max) break
            }
            return sb.toString().trim()
        }

        /** IPv4 privada de esta tele (Wi-Fi o cable), o null si no hay red. */
        fun localHost(): String? {
            try {
                val best = ArrayList<Pair<Int, String>>()
                val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
                for (ni in ifs) {
                    if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                    for (a in ni.inetAddresses) {
                        if (a is Inet4Address && a.isSiteLocalAddress) {
                            val n = ni.name.lowercase()
                            val rank = if (n.startsWith("wlan") || n.startsWith("eth")) 0 else 1
                            best.add(rank to (a.hostAddress ?: continue))
                        }
                    }
                }
                return best.minByOrNull { it.first }?.second
            } catch (e: Exception) {
                return null
            }
        }
    }
}
