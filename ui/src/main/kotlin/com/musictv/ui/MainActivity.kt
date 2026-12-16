package com.musictv.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.os.*
import android.view.*
import android.content.pm.PackageManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.musictv.core.CoreProvider
import com.musictv.core.api.*
import kotlinx.coroutines.*

private enum class P { INICIO, BUSCAR, GUARDADAS, REPRODUCTOR, COLA, CELULAR }

class MainActivity : Activity() {
    private lateinit var core: MusicTvCore
    private val scope = MainScope()
    private lateinit var raiz: FrameLayout
    private lateinit var caja: LinearLayout
    private lateinit var meteoro: Meteoro
    private lateinit var medidor: TextView
    private var pantalla = P.INICIO
    private var alCambiar: () -> Unit = {}
    private var lentos = 0
    private var ultimoLento = 0L
    private var cuadros = 0
    private var nanos = 0L
    private val reloj = Handler(Looper.getMainLooper())
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private val medir = object : Runnable {
        override fun run() {
            val m = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            fun mb(k: String) = (m.getMemoryStat(k)?.toInt() ?: 0) / 1024
            val ms = if (cuadros > 0) nanos / cuadros / 1_000_000 else 0
            medidor.text = "Total ${m.totalPss / 1024} MB · Java+nativo ${mb("summary.java-heap") + mb("summary.native-heap")} MB · ${cuadros / 2} c/s · $ms ms" +
                if (meteoro.activo) "" else " · meteoro apagado"
            cuadros = 0; nanos = 0
            if (SystemClock.uptimeMillis() - ultimoLento > 10_000) lentos = 0 // 10 s sin cuadros lentos: se perdona
            alCambiar()
            reloj.postDelayed(this, 2000)
        }
    }
    private val barra = object : Runnable {
        var accion: () -> Unit = {}
        override fun run() { accion(); reloj.postDelayed(this, 500) }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        core = CoreProvider.get(applicationContext)
        val dm = resources.displayMetrics
        window.setBackgroundDrawable(BitmapDrawable(resources, fondoEspacial(dm.widthPixels, dm.heightPixels)))
        raiz = FrameLayout(this)
        meteoro = Meteoro(this)
        caja = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(48), dp(27), dp(48), dp(27)); clipChildren = false }
        medidor = TextView(this).apply { textSize = 11f; setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK) }
        raiz.addView(meteoro, FrameLayout.LayoutParams(dp(110), dp(2)))
        raiz.addView(caja)
        raiz.addView(medidor, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        setContentView(raiz)
        // Cuadros realmente dibujados; si el meteoro coincide con cuadros lentos, se apaga.
        window.addOnFrameMetricsAvailableListener({ _, f, _ ->
            val d = f.getMetric(FrameMetrics.TOTAL_DURATION)
            cuadros++; nanos += d
            if (meteoro.alpha > 0 && d > 40_000_000) { ultimoLento = SystemClock.uptimeMillis(); if (++lentos >= 8) { meteoro.activo = false; meteoro.parar() } }
        }, reloj)
        scope.launch { core.state.collect { raiz.keepScreenOn = it.playing; alCambiar() } }
        scope.launch { core.lyrics.collect { alCambiar() } }
        scope.launch { core.pairing.collect { alCambiar() } }
        scope.launch { core.queue.collect { alCambiar() } }
        scope.launch { core.storage.collect { alCambiar() } }
        scope.launch { core.downloads.collect { alCambiar() } }
        scope.launch { core.saved.collect { alCambiar() } }
        scope.launch { core.events.collect {
            when (it) {
                is CoreEvent.Error -> aviso(textoError(it.code, it.message))
                is CoreEvent.StemsReceived -> aviso("Llegaron voz y música")
                is CoreEvent.LyricsReceived -> aviso("Letra recibida del celular")
                is CoreEvent.PhoneConnected -> aviso("Conectado: ${it.name}")
                is CoreEvent.Downloaded -> aviso("Canción guardada")
                else -> {}
            }
        } }
        ir(P.INICIO)
    }

    private fun aviso(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun textoError(c: String, m: String) = when (c) {
        "STORAGE_FULL" -> "No hay espacio. Borra alguna guardada."
        "QUEUE_FULL" -> "La cola está llena (100)."
        "NO_NETWORK" -> "La tele no tiene internet."
        "YT_FAILED" -> "No se pudo abrir ese video."
        "PLAYBACK_FAILED" -> "Falló la reproducción."
        "DOWNLOAD_FAILED" -> "Falló la descarga."
        else -> m
    }
    private fun menu(t: String, vararg o: Pair<String, () -> Unit>) =
        AlertDialog.Builder(this).setTitle(t).setItems(o.map { it.first }.toTypedArray()) { _, i -> o[i].second() }.show()
    /** Pide el permiso de avisos UNA sola vez, en el primer play; si lo niegan, la música suena igual. */
    private fun tocar(accion: () -> Unit) {
        val pr = getSharedPreferences("ui", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && !pr.getBoolean("notif", false)) {
            pr.edit().putBoolean("notif", true).apply()
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        accion(); ir(P.REPRODUCTOR)
    }

    private fun marco(color: String, borde: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(color)); cornerRadius = dp(12).toFloat(); if (borde > 0) setStroke(dp(borde), Color.WHITE)
    }
    private fun estados() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), marco("#5B48B0", 3))
        addState(intArrayOf(), marco("#1D1646", 0))
    }
    private fun texto(s: String, tam: Float, en: ViewGroup = caja) = TextView(this).apply {
        text = s; textSize = tam; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setShadowLayer(4f, 0f, 2f, Color.BLACK); en.addView(this, -2, -2)
    }
    private fun boton(s: String, en: ViewGroup = caja, accion: () -> Unit) = Button(this).apply {
        text = s; textSize = 18f; isAllCaps = false; setTextColor(Color.WHITE); background = estados(); stateListAnimator = null
        setPadding(dp(24), dp(8), dp(24), dp(8))
        setOnFocusChangeListener { v, f -> v.scaleX = if (f) 1.08f else 1f; v.scaleY = v.scaleX }
        setOnClickListener { accion() }
        en.addView(this, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(8), dp(6), dp(8), dp(6)) })
    }

    /** ListView recicla las filas. OK = tocar; dejar OK apretado = largo. */
    private fun lista(ok: (Int, Track) -> Unit, largo: (Int, Track) -> Unit): (List<Track>) -> Unit {
        var datos = listOf<Track>()
        val ad = object : BaseAdapter() {
            override fun getCount() = datos.size
            override fun getItem(i: Int) = datos[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, g: ViewGroup) = (v as? TextView ?: TextView(this@MainActivity).apply {
                textSize = 18f; setTextColor(Color.WHITE); setPadding(dp(16), dp(10), dp(16), dp(10)); isSingleLine = true
            }).apply { text = "${datos[i].title}  —  ${datos[i].artist}" }
        }
        val lv = ListView(this).apply {
            adapter = ad; setBackgroundColor(Color.parseColor("#100C30")); setSelector(marco("#5B48B0", 3)); isDrawSelectorOnTop = false
            setOnItemClickListener { _, _, i, _ -> ok(i, datos[i]) }
            setOnItemLongClickListener { _, _, i, _ -> largo(i, datos[i]); true }
        }
        caja.addView(lv, LinearLayout.LayoutParams(-1, 0, 1f))
        return { n -> if (n != datos) { datos = n; ad.notifyDataSetChanged() } }
    }

    private fun ir(p: P) {
        if (pantalla == P.CELULAR) core.stopPairing()
        pantalla = p; alCambiar = {}; barra.accion = {}; caja.removeAllViews()
        when (p) {
            P.INICIO -> {
                texto("MusicTV", 40f)
                boton("Buscar") { ir(P.BUSCAR) }.requestFocus()
                boton("Guardadas") { ir(P.GUARDADAS) }
                boton("Cola") { ir(P.COLA) }
                boton("Conectar celular") { ir(P.CELULAR) }
                boton("Sonando ahora") { if (core.state.value.track != null) ir(P.REPRODUCTOR) else aviso("No suena nada") }
            }
            P.BUSCAR -> {
                val campo = EditText(this).apply {
                    hint = "Escribe una canción y pulsa Buscar"; isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEARCH
                    setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); background = estados(); setPadding(dp(16), dp(10), dp(16), dp(10))
                }
                caja.addView(campo, -1, -2)
                texto("OK: escuchar · OK apretado: más opciones", 14f)
                val poner = lista({ _, t -> tocar { core.play(t) } }, { _, t -> menu(t.title,
                    "Escuchar ahora" to { tocar { core.play(t) } },
                    "Agregar a la cola" to { core.enqueue(t); aviso("Agregada") },
                    "Poner siguiente" to { core.playNext(t); aviso("Va después de la que suena") },
                    "Guardar para oír sin internet" to { core.save(t); aviso("Guardando…") }) })
                var trabajo: Job? = null
                campo.setOnEditorActionListener { _, _, _ ->
                    trabajo?.cancel()
                    trabajo = scope.launch {
                        try { val r = core.search(campo.text.toString()); poner(r); if (r.isEmpty()) aviso("Sin resultados") }
                        catch (e: CoreException) { aviso("No se pudo buscar. Revisa el internet.") }
                    }
                    false
                }
                campo.requestFocus()
            }
            P.GUARDADAS -> {
                texto("Guardadas", 28f)
                val st = texto("", 14f)
                val poner = lista({ _, t -> tocar { core.playSaved(t.id) } }, { _, t -> menu(t.title, "Borrar" to { core.deleteSaved(t.id) }) })
                val fila = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                caja.addView(fila, -1, -2)
                val lim = boton("", fila) {
                    val o = intArrayOf(128, 256, 512, 1024); val a = core.storage.value.limitBytes / 1048576
                    core.setStorageLimitMb(o.firstOrNull { it > a } ?: o[0])
                }
                boton("Borrar la más antigua", fila) { core.saved.value.minByOrNull { it.savedAtMs }?.let { core.deleteSaved(it.track.id) } }
                alCambiar = {
                    val s = core.storage.value; val d = core.downloads.value
                    st.text = "Usado ${s.usedBytes / 1048576} de ${s.limitBytes / 1048576} MB · libre en la tele ${s.deviceFreeBytes / 1048576} MB" +
                        if (d.isEmpty()) "" else " · bajando ${d.size} (${d.values.first()}%)"
                    lim.text = "Límite: ${s.limitBytes / 1048576} MB"
                    poner(core.saved.value.map { it.track })
                }
            }
            P.COLA -> {
                texto("Cola", 28f)
                texto("OK: saltar a esa · OK apretado: quitar o mover", 14f)
                val poner = lista({ i, _ -> core.playQueueIndex(i); ir(P.REPRODUCTOR) }, { i, t -> menu(t.title.removePrefix("▶ "),
                    "Quitar" to { core.removeFromQueue(i) },
                    "Subir" to { if (i > 0) core.moveInQueue(i, i - 1) },
                    "Bajar" to { if (i < core.queue.value.items.size - 1) core.moveInQueue(i, i + 1) }) })
                val fila = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                caja.addView(fila, -1, -2)
                val auto = boton("", fila) { core.setAutoplay(!core.state.value.autoplay) }
                boton("Vaciar cola", fila) { core.clearQueue() }
                alCambiar = {
                    val q = core.queue.value
                    poner(q.items.mapIndexed { i, t -> if (i == q.index) t.copy(title = "▶ " + t.title) else t })
                    auto.text = if (core.state.value.autoplay) "Autoplay: sí" else "Autoplay: no"
                }
            }
            P.REPRODUCTOR -> {
                val titulo = texto("", 22f).apply { isSingleLine = true }
                val artista = texto("", 16f)
                val pos = { val s = core.state.value; s.positionSec + if (s.playing) (System.currentTimeMillis() - s.updatedAtMs) / 1000.0 else 0.0 }
                val letra = Letra(this, pos) { core.state.value.playing }
                caja.addView(letra, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(0, dp(8), 0, dp(8)) })
                val tiempo = texto("", 14f)
                val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
                caja.addView(pb, -1, dp(8))
                val fila = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                caja.addView(fila, -1, -2)
                boton("Anterior", fila) { core.prev() }
                val pausa = boton("Pausa", fila) { if (core.state.value.playing) core.pause() else core.resume() }
                boton("Siguiente", fila) { core.next() }
                val fila2 = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                caja.addView(fila2, -1, -2)
                boton("Vol −", fila2) { core.setVolume((core.state.value.volume - 10).coerceAtLeast(0)) }
                boton("Vol +", fila2) { core.setVolume((core.state.value.volume + 10).coerceAtMost(100)) }
                val stem = boton("", fila2) { core.setStem(when (core.state.value.stem) { StemMode.BOTH -> StemMode.VOICE; StemMode.VOICE -> StemMode.MUSIC; StemMode.MUSIC -> StemMode.BOTH }) }
                boton("Cola", fila2) { ir(P.COLA) }
                pausa.requestFocus()
                fun mmss(s: Double) = "%d:%02d".format(s.toInt() / 60, s.toInt() % 60)
                barra.accion = {
                    val s = core.state.value; val x = pos().coerceAtMost(s.durationSec)
                    pb.progress = if (s.durationSec > 0) (x * 1000 / s.durationSec).toInt() else 0
                    tiempo.text = "${mmss(x)} / ${mmss(s.durationSec)} · Vol ${s.volume}"
                }
                alCambiar = {
                    val s = core.state.value
                    titulo.text = s.track?.title ?: ""
                    val l = core.lyrics.value
                    artista.text = listOfNotNull(s.track?.artist, if (s.queueSize > 1) "${s.queueIndex + 1}/${s.queueSize}" else null, l.source.ifEmpty { null }, l.provider).joinToString(" · ")
                    pausa.text = if (s.playing) "Pausa" else "Seguir"
                    stem.visibility = if (s.stemsAvailable) View.VISIBLE else View.GONE
                    stem.text = when (s.stem) { StemMode.BOTH -> "Sonido: completo"; StemMode.VOICE -> "Sonido: solo voz"; StemMode.MUSIC -> "Sonido: solo música" }
                    if (letra.datos != l) letra.datos = l else letra.invalidate()
                }
            }
            P.CELULAR -> {
                texto("Conectar celular", 24f)
                val lado = dp(240)
                val qr = ImageView(this).also { it.scaleType = ImageView.ScaleType.FIT_XY; caja.addView(it, lado, lado) }
                val codigo = texto("", 36f)
                val info = texto("", 16f)
                val f = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                caja.addView(f, -1, -2)
                boton("Desvincular todos", f) { core.revokeAll() }.requestFocus()
                boton("Quitar bloqueo", f) { core.unlockPairing() }
                core.startPairing()
                var ultimo = ""
                alCambiar = {
                    val s = core.pairing.value
                    codigo.text = s.code
                    info.text = s.error?.let { "No hay conexión ($it)" }
                        ?: "${s.host}:${s.port}\nCelulares guardados: ${s.devices.size} · conectados: ${s.devices.count { it.connected }}" +
                            if (s.lockedForSec > 0) "\nBloqueado ${s.lockedForSec} s por códigos malos" else "\nEl código caduca en ${s.expiresInSec} s"
                    if (s.qrText.isNotEmpty() && s.qrText != ultimo) {
                        ultimo = s.qrText
                        // al tamaño final en píxeles: cada módulo mide un número entero de píxeles, sin escalar
                        val n = lado
                        val mx = QRCodeWriter().encode(s.qrText, BarcodeFormat.QR_CODE, n, n)
                        val px = IntArray(n * n) { if (mx.get(it % n, it / n)) Color.BLACK else Color.WHITE }
                        qr.setImageDrawable(BitmapDrawable(resources, Bitmap.createBitmap(px, n, n, Bitmap.Config.RGB_565)).apply { isFilterBitmap = false })
                    }
                }
            }
        }
        alCambiar(); barra.accion()
    }

    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (core.state.value.playing) core.pause() else core.resume(); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { core.next(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { core.prev(); return true }
        }
        return super.onKeyDown(k, e)
    }
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (pantalla != P.INICIO) ir(P.INICIO) else super.onBackPressed() }

    override fun onStart() {
        super.onStart()
        core.resumeUi(); if (pantalla == P.CELULAR) core.startPairing(); meteoro.empezar(); reloj.post(medir); reloj.post(barra)
    }
    override fun onStop() {
        reloj.removeCallbacks(medir); reloj.removeCallbacks(barra); meteoro.parar()
        if (pantalla == P.CELULAR) core.stopPairing()
        core.releaseUi()
        super.onStop()
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
