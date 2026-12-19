package com.musictv.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.os.*
import android.view.*
import android.content.pm.PackageManager
import android.text.TextUtils
import android.view.inputmethod.EditorInfo
import java.net.HttpURLConnection
import java.net.URL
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
    private var reactivarMeteoro = 0L
    private val relojLetra = RelojLetra()
    private var seekObjetivo: Double? = null
    private var letraRef: Letra? = null
    private var tabLetra: View? = null
    private var ultimoEstadoMs = 0L
    private var nE = 0; private var nR = 0; private var nB = 0   // diagnóstico: estados recibidos, refrescos de pantalla, ciclos de la barra
    private var errorUi: String? = null
    /** Si algo de la pantalla falla, no se rompe todo: se anota el error en el medidor y se sigue. */
    private fun seguro(nombre: String, f: () -> Unit) {
        try { f() } catch (e: Throwable) {
            val l = e.stackTrace.firstOrNull { it.className.startsWith("com.musictv") } ?: e.stackTrace.firstOrNull()
            errorUi = "$nombre: ${e.javaClass.simpleName} ${e.message ?: ""} @${l?.fileName}:${l?.lineNumber}"
        }
    }
    /** Botón "Fuentes": consulta todas las fuentes de letra y deja elegir; solo salen las que SÍ tienen esa canción. */
    private fun fuentes(t: Track) {
        var listo = false; var job: Job? = null
        val espera = AlertDialog.Builder(this).setTitle("Fuentes de letra").setMessage("Buscando en todas las fuentes…")
            .setNegativeButton("Cerrar", null).setOnDismissListener { if (!listo) job?.cancel() }.show()
        job = scope.launch {
            val ops = try { core.lyricsOptions(t) } catch (e: CoreException) { aviso(textoError(e.code, "No se pudieron consultar las fuentes")); emptyList() }
            listo = true; espera.dismiss()
            if (ops.isEmpty()) { aviso("Ninguna fuente tiene letra para esta canción"); return@launch }
            val ahora = core.lyrics.value
            val nombres = ops.map { o ->
                if (o.level == "auto") return@map "↺ Automática (la letra de internet de siempre)"
                val nivel = when (o.level) { "word" -> "Palabra por palabra"; "line" -> "Por línea"; else -> "Sin tiempos" }
                (if (o.source == ahora.source && o.provider == ahora.provider) "✓ " else "") + nivel + " · " + o.source + (o.provider?.let { " ($it)" } ?: "")
            }.toTypedArray()
            AlertDialog.Builder(this@MainActivity).setTitle("Elige la letra").setItems(nombres) { _, i -> core.chooseLyrics(t.id, ops[i].id); aviso("Cargando la letra de " + ops[i].source) }
                .setNegativeButton("Cerrar", null).show()
        }
    }
    private fun refrescar() { nR++; seguro("pantalla") { alCambiar() } }
    private val limpiarSeek = Runnable { seekObjetivo = null }
    private var atrasDialogo: AlertDialog? = null
    private var ultimoLento = 0L
    private var cuadros = 0
    private var nanos = 0L
    private val reloj = Handler(Looper.getMainLooper())
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private val diag = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val medir = object : Runnable {
        override fun run() {
            val cuad = cuadros; val ns = nanos; cuadros = 0; nanos = 0
            val ms = if (cuad > 0) ns / cuad / 1_000_000 else 0
            val extra = (if (meteoro.activo) "" else " · meteoro apagado") + " · estado hace ${(SystemClock.uptimeMillis() - ultimoEstadoMs) / 1000}s · e$nE r$nR b$nB" + (errorUi?.let { " | ERR: $it" } ?: "")
            // Debug.getMemoryInfo es pesado (decenas de ms): va en otro hilo para no dar tirones en la letra
            diag.execute {
                val mi = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
                fun mb(k: String) = (mi.getMemoryStat(k)?.toInt() ?: 0) / 1024
                val txt = "UI-C14 · Total ${mi.totalPss / 1024} MB · Java+nativo ${mb("summary.java-heap") + mb("summary.native-heap")} MB · ${cuad / 5} c/s · $ms ms" + extra
                runOnUiThread { medidor.text = txt }
            }
            if (!meteoro.activo && SystemClock.uptimeMillis() > reactivarMeteoro) { meteoro.activo = true; lentos = 0; meteoro.empezar() }
            if (SystemClock.uptimeMillis() - ultimoLento > 10_000) lentos = 0 // 10 s sin cuadros lentos: se perdona
            refrescar()
            reloj.postDelayed(this, 5000)
        }
    }
    private val barra = object : Runnable {
        var accion: () -> Unit = {}
        override fun run() { nB++; seguro("barra") { accion() }; reloj.postDelayed(this, 500) }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        core = CoreProvider.get(applicationContext)
        val dm = resources.displayMetrics
        window.setBackgroundDrawable(BitmapDrawable(resources, fondoEspacial(dm.widthPixels, dm.heightPixels)))
        raiz = FrameLayout(this)
        meteoro = Meteoro(this)
        caja = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(48), dp(27), dp(48), dp(27)); clipChildren = false }
        medidor = TextView(this).apply { textSize = 11f; maxLines = 3; maxWidth = dp(700); setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK) }
        raiz.addView(meteoro, FrameLayout.LayoutParams(dp(180), dp(3)))
        raiz.addView(caja)
        raiz.addView(medidor, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
        setContentView(raiz)
        // Cuadros realmente dibujados; si el meteoro coincide con cuadros lentos, se apaga.
        window.addOnFrameMetricsAvailableListener({ _, f, _ ->
            val d = f.getMetric(FrameMetrics.TOTAL_DURATION)
            cuadros++; nanos += d
            if (meteoro.alpha > 0 && d > 50_000_000) { ultimoLento = SystemClock.uptimeMillis(); if (++lentos >= 25) { meteoro.activo = false; meteoro.parar(); reactivarMeteoro = SystemClock.uptimeMillis() + 60_000 } }
        }, reloj)
        scope.launch { core.state.collect { ultimoEstadoMs = SystemClock.uptimeMillis(); nE++; seguro("reloj") { relojLetra.actualizar(it) }; raiz.keepScreenOn = it.playing; refrescar() } }
        scope.launch { core.lyrics.collect { refrescar() } }
        scope.launch { core.pairing.collect { refrescar() } }
        scope.launch { core.queue.collect { refrescar() } }
        scope.launch { core.storage.collect { refrescar() } }
        scope.launch { core.downloads.collect { refrescar() } }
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
    private fun textoError(c: String, m: String) = textoBase(c, m) + " ($c)"
    private fun textoBase(c: String, m: String) = when (c) {
        "STORAGE_FULL" -> "No hay espacio. Borra alguna guardada."
        "QUEUE_FULL" -> "La cola está llena (100)."
        "TOO_MANY_CLIENTS" -> "Ya hay 2 celulares conectados."
        "BAD_ID" -> "Esa canción no se reconoce."
        "NOT_READY" -> "Esa función todavía no está lista."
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
        setColor(Color.parseColor(color)); cornerRadius = dp(12).toFloat(); if (borde > 0) setStroke(dp(borde), ROSA)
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
    private fun lista(ok: (Int, Track) -> Unit, largo: (Int, Track) -> Unit, en: ViewGroup? = null): (List<Track>) -> Unit {
        var datos = listOf<Track>()
        val ad = object : BaseAdapter() {
            override fun getCount() = datos.size
            override fun getItem(i: Int) = datos[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, v: View?, g: ViewGroup): View {
                val fila = v as? LinearLayout ?: LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(6), dp(10), dp(6))
                    addView(Caratula(context), dp(48), dp(48))
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(context).apply { textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }, -1, -2)
                        addView(TextView(context).apply { textSize = 13f; setTextColor(Color.parseColor("#B9B0E8")); isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }, -1, -2)
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
                }
                val t = datos[i]; val col = fila.getChildAt(1) as LinearLayout
                (col.getChildAt(0) as TextView).text = t.title; (col.getChildAt(1) as TextView).text = if (!t.isSong && t.source == "youtube") t.artist + " · video" else t.artist
                miniatura(fila.getChildAt(0) as Caratula, t.thumbnailUrl)
                return fila
            }
        }
        val lv = ListView(this).apply {
            adapter = ad; background = borde(); setPadding(dp(8), dp(8), dp(8), dp(8)); setSelector(marco("#5B48B0", 3)); isDrawSelectorOnTop = false
            setOnItemClickListener { _, _, i, _ -> ok(i, datos[i]) }
            setOnItemLongClickListener { _, _, i, _ -> largo(i, datos[i]); true }
        }
        ultimaLista = lv
        if (en == null) caja.addView(lv, LinearLayout.LayoutParams(-1, 0, 1f)) else en.addView(lv, ViewGroup.LayoutParams(-1, -1))
        return { n -> if (n != datos) { datos = n; ad.notifyDataSetChanged() } }
    }

    private var imgActual: Bitmap? = null
    private var urlCaratula: String? = null
    private var carView: Caratula? = null
    private var tabInicial = 1
    private var volverA = P.INICIO
    private var ultimaBusqueda = ""
    private var ultimosResultados = listOf<Track>()
    private var relId: String? = null
    private var relItems = listOf<Track>()
    private var ultimaLista: ListView? = null

    private fun borde() = GradientDrawable().apply { setColor(Color.argb(0xD9, 0x10, 0x0C, 0x30)); cornerRadius = dp(14).toFloat(); setStroke(dp(2), Color.parseColor("#3A2F8F")) }
    private fun estadosTab() = StateListDrawable().apply { addState(intArrayOf(android.R.attr.state_focused), marco("#5B48B0", 3)); addState(intArrayOf(), ColorDrawable(0)) }
    private fun chip(s: String, en: ViewGroup, accion: () -> Unit) = boton(s, en, accion).apply {
        textSize = 13f; minWidth = 0; minHeight = 0; minimumWidth = 0; minimumHeight = 0
        setPadding(dp(12), dp(6), dp(12), dp(6)); (layoutParams as ViewGroup.MarginLayoutParams).setMargins(dp(3), dp(4), dp(3), dp(4))
    }
    private fun tarjeta(en: ViewGroup, t: String, sub: String, icono: Int, col: Int, accion: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = estados(); isFocusable = true; isClickable = true
        addView(Icono(context, icono, col), LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
        addView(TextView(context).apply { text = t; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER }, -2, -2)
        addView(TextView(context).apply { text = sub; textSize = 13f; setTextColor(Color.parseColor("#B9B0E8")); gravity = Gravity.CENTER }, -2, -2)
        setOnFocusChangeListener { v, f -> v.scaleX = if (f) 1.07f else 1f; v.scaleY = v.scaleX }
        setOnClickListener { accion() }
        en.addView(this, LinearLayout.LayoutParams(dp(210), dp(150)).apply { setMargins(dp(10), dp(8), dp(10), dp(8)) })
    }

    /** Portadas: las baja el núcleo (core.cover, UNA caché compartida de ~6 MB); aquí no se guarda ninguna. */
    private fun cargarCaratula(url: String?) {
        if (url == urlCaratula) return
        urlCaratula = url; carView?.img = null
        if (url == null) return
        scope.launch { val b = core.cover(url, 360); if (url == urlCaratula) carView?.img = b }
    }
    private fun miniatura(car: Caratula, url: String?) {
        car.tag = url; car.img = null
        if (url == null) return
        scope.launch { val b = core.cover(url, 120); if (car.tag == url) car.img = b }
    }
    private fun relacionadas(t: Track?) {
        if (t == null || t.id == relId) return
        relId = t.id; relItems = emptyList()
        scope.launch {
            try { relItems = core.related(t) } catch (e: CoreException) { aviso("No se pudieron cargar las relacionadas") }
            alCambiar()
        }
    }

    private fun ir(p: P) {
        carView = null; urlCaratula = null; letraRef = null; tabLetra = null
        if (p == P.REPRODUCTOR && pantalla != P.REPRODUCTOR) volverA = pantalla
        if (pantalla == P.CELULAR) core.stopPairing()
        pantalla = p; alCambiar = {}; barra.accion = {}; caja.removeAllViews()
        when (p) {
            P.INICIO -> {
                texto("MusicTV", 40f)
                val ahora = texto("Música con letra karaoke", 15f).apply { setTextColor(Color.parseColor("#B9B0E8")); setPadding(0, 0, 0, dp(10)) }
                val fila = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                caja.addView(fila, -2, -2)
                tarjeta(fila, "Buscar", "Encuentra canciones", 0, ROSA) { ir(P.BUSCAR) }.requestFocus()
                tarjeta(fila, "Guardadas", "Para oír sin internet", 1, AMARILLO) { ir(P.GUARDADAS) }
                tarjeta(fila, "Conectar celular", "Letra y control remoto", 2, Color.parseColor("#2DE2E6")) { ir(P.CELULAR) }
                val f2 = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                caja.addView(f2, -2, -2)
                boton("Cola", f2) { ir(P.COLA) }
                boton("Sonando ahora", f2) { if (core.state.value.track != null) { tabInicial = 1; ir(P.REPRODUCTOR) } else aviso("No suena nada") }
                alCambiar = { val s = core.state.value; ahora.text = if (s.track != null) (if (s.playing) "▶ " else "❚❚ ") + s.track!!.title + " — " + s.track!!.artist else "Música con letra karaoke" }
            }
            P.BUSCAR -> {
                val campo = EditText(this).apply {
                    hint = "Escribe una canción y pulsa Buscar"; isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEARCH
                    setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); background = estados(); setPadding(dp(16), dp(10), dp(16), dp(10))
                }
                val filaB = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
                caja.addView(filaB, -1, -2)
                filaB.addView(campo, LinearLayout.LayoutParams(0, -2, 1f))
                campo.setText(ultimaBusqueda)
                texto("OK: escuchar · OK apretado: más opciones", 14f)
                val poner = lista({ _, t -> tocar { core.play(t) } }, { _, t -> menu(t.title,
                    "Escuchar ahora" to { tocar { core.play(t) } },
                    "Agregar a la cola" to { core.enqueue(t); aviso("Agregada") },
                    "Poner siguiente" to { core.playNext(t); aviso("Va después de la que suena") },
                    "Guardar para oír sin internet" to { core.save(t); aviso("Guardando…") }) })
                poner(ultimosResultados)
                boton("Borrar", filaB) { campo.setText(""); ultimaBusqueda = ""; ultimosResultados = emptyList(); poner(emptyList()); campo.requestFocus() }
                var trabajo: Job? = null
                campo.setOnEditorActionListener { _, _, _ ->
                    trabajo?.cancel()
                    trabajo = scope.launch {
                        try { val q = campo.text.toString().trim(); val r = core.search(q); ultimaBusqueda = q; ultimosResultados = r; poner(r); if (r.isEmpty()) aviso("Sin resultados") }
                        catch (e: CoreException) { aviso(textoError(e.code, "No se pudo buscar")) }
                    }
                    false
                }
                if (ultimosResultados.isEmpty()) campo.requestFocus() else ultimaLista?.requestFocus()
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
                val hor = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
                caja.addView(hor, LinearLayout.LayoutParams(-1, -1))
                val izq = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
                hor.addView(izq, LinearLayout.LayoutParams(dp(270), -1))
                val der = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
                hor.addView(der, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = dp(36) })
                Caratula(this).also { carView = it; izq.addView(it, LinearLayout.LayoutParams(dp(240), dp(240)).apply { gravity = Gravity.CENTER_HORIZONTAL }) }
                val titulo = texto("", 20f, izq).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.START; setPadding(0, dp(8), 0, 0) }
                val artista = texto("", 15f, izq).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.START; setTextColor(Color.parseColor("#B9B0E8")) }
                val bar = BarraT(this); izq.addView(bar, LinearLayout.LayoutParams(-1, dp(24)).apply { topMargin = dp(6) })
                bar.mover = { dx ->
                    val s = core.state.value
                    val nuevo = ((seekObjetivo ?: relojLetra.ahora()) + dx).coerceIn(0.0, maxOf(0.0, s.durationSec - 1))
                    seekObjetivo = nuevo; relojLetra.saltar(nuevo); core.seek(nuevo)
                    reloj.removeCallbacks(limpiarSeek); reloj.postDelayed(limpiarSeek, 1500)
                }
                val tiempo = texto("", 13f, izq).apply { gravity = Gravity.START }
                val ctl = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                izq.addView(ctl, LinearLayout.LayoutParams(-1, -2))
                fun red(t: Int, g: Boolean, a: () -> Unit) = Redondo(this, t, g).also { it.setOnClickListener { a() }; ctl.addView(it) }
                red(0, false) { core.prev() }
                val play = red(2, true) { if (core.state.value.playing) core.pause() else core.resume() }
                red(3, false) { core.next() }
                val chips = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                izq.addView(chips, LinearLayout.LayoutParams(-1, -2))
                chip("Vol −", chips) { core.setVolume((core.state.value.volume - 10).coerceAtLeast(0)) }
                chip("Vol +", chips) { core.setVolume((core.state.value.volume + 10).coerceAtMost(100)) }
                val dl = chip("Descargar", chips) {
                    val tr = core.state.value.track
                    if (tr == null) { aviso("No suena nada") }
                    else if (core.saved.value.any { it.track.id == tr.id }) { menu("Ya está guardada", "Borrar de Guardadas" to { core.deleteSaved(tr.id) }) }
                    else if (core.downloads.value.containsKey(tr.id)) { menu("Se está bajando", "Cancelar descarga" to { core.cancelSave(tr.id) }) }
                    else { core.save(tr); aviso("Descargando…") }
                }
                val chips2 = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                izq.addView(chips2, LinearLayout.LayoutParams(-1, -2))
                val stem = chip("", chips2) { core.setStem(when (core.state.value.stem) { StemMode.BOTH -> StemMode.VOICE; StemMode.VOICE -> StemMode.MUSIC; StemMode.MUSIC -> StemMode.BOTH }) }
                // derecha: tres pestañas
                val filaT = LinearLayout(this).apply { clipChildren = false }
                der.addView(filaT, LinearLayout.LayoutParams(-1, -2))
                val panel = FrameLayout(this)
                der.addView(panel, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
                val pos = { relojLetra.ahora() }
                val pSig = lista({ i, _ -> core.playQueueIndex(i) }, { i, t -> menu(t.title.removePrefix("▶ "),
                    "Quitar" to { core.removeFromQueue(i) }, "Subir" to { if (i > 0) core.moveInQueue(i, i - 1) },
                    "Bajar" to { if (i < core.queue.value.items.size - 1) core.moveInQueue(i, i + 1) }) }, panel)
                val lvSig = ultimaLista!!
                val letra = Letra(this, pos, { core.state.value.durationSec }) { core.state.value.playing }
                val pr = getSharedPreferences("ui", MODE_PRIVATE)
                letra.modoColor = pr.getInt("color", 0); letra.ajuste = pr.getFloat("sinc", 0f).toDouble()
                letra.alGuardar = { c, a -> pr.edit().putInt("color", c).putFloat("sinc", a.toFloat()).apply() }
                panel.addView(letra, FrameLayout.LayoutParams(-1, -1))
                val pRel = lista({ _, t -> core.play(t) }, { _, t -> menu(t.title,
                    "Escuchar ahora" to { core.play(t) }, "Agregar a la cola" to { core.enqueue(t); aviso("Agregada") },
                    "Poner siguiente" to { core.playNext(t); aviso("Va después de la que suena") }) }, panel)
                val lvRel = ultimaLista!!
                letraRef = letra
                val filaChips = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                der.addView(filaChips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
                val sync = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                val lbl = TextView(this).apply { textSize = 13f; setTextColor(Color.parseColor("#D9D2FF")); setPadding(dp(10), 0, dp(10), 0) }
                fun etiqueta() { lbl.text = "Sincronía %+.1f s".format(letra.ajuste) }
                chip("Sinc −", sync) { letra.ajustar(-0.1); etiqueta() }
                sync.addView(lbl, -2, -2)
                chip("Sinc +", sync) { letra.ajustar(0.1); etiqueta() }
                filaChips.addView(sync, -2, -2)
                val fuentesBox = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
                chip("Fuentes", fuentesBox) { val tr = core.state.value.track; if (tr == null) aviso("No suena nada") else fuentes(tr) }
                filaChips.addView(fuentesBox, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(18) })
                val vistas = arrayOf<View>(lvSig, letra, lvRel)
                val nombres = arrayOf("SIGUIENTES", "LETRA", "RELACIONADAS")
                val tabs = arrayOfNulls<TextView>(3); val rayas = arrayOfNulls<View>(3)
                var activa = -1
                fun pestana(i: Int) {
                    activa = i
                    sync.visibility = if (i == 1 && letra.datos.level != "plain") View.VISIBLE else View.GONE
                    filaChips.visibility = if (i == 1) View.VISIBLE else View.GONE
                    for (k in 0..2) {
                        vistas[k].visibility = if (k == i) View.VISIBLE else View.GONE
                        rayas[k]!!.visibility = if (k == i) View.VISIBLE else View.INVISIBLE
                        tabs[k]!!.setTextColor(if (k == i) Color.WHITE else Color.parseColor("#B9B0E8"))
                    }
                    alCambiar()
                }
                for (i in 0..2) {
                    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
                    val t = TextView(this).apply {
                        text = nombres[i]; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                        isFocusable = true; isClickable = true; background = estadosTab(); setPadding(0, dp(10), 0, dp(10))
                        setOnClickListener { pestana(i); if (i == 1 && letra.datos.level == "plain") letra.requestFocus() }   // se elige con OK; si la letra es sin tiempos, OK entra a moverla
                    }
                    val r = View(this).apply { setBackgroundColor(AMARILLO) }
                    col.addView(t, -1, -2); col.addView(r, LinearLayout.LayoutParams(-1, dp(3)).apply { setMargins(dp(20), dp(2), dp(20), 0) })
                    filaT.addView(col, LinearLayout.LayoutParams(0, -2, 1f)); tabs[i] = t; rayas[i] = r
                }
                tabLetra = tabs[1]
                fun mmss(s: Double) = "%d:%02d".format(s.toInt() / 60, s.toInt() % 60)
                barra.accion = {
                    val s = core.state.value; val x = pos().coerceAtMost(s.durationSec)
                    bar.frac = if (s.durationSec > 0) (x / s.durationSec).toFloat() else 0f
                    tiempo.text = "${mmss(x)} / ${mmss(s.durationSec)} · Vol ${s.volume}"
                }
                alCambiar = {
                    val s = core.state.value; val l0 = core.lyrics.value; val q = core.queue.value
                    // letra de otra canción (justo al cambiar): se muestra "Buscando letra…" hasta que llegue la de esta
                    val l = if (l0.trackId != null && l0.trackId != s.track?.id) LyricsState(level = "loading") else l0
                    titulo.text = s.track?.title ?: ""
                    artista.text = listOfNotNull(s.track?.artist, if (q.items.size > 1) "${q.index + 1}/${q.items.size}" else null, l.source.ifEmpty { null }, l.provider).joinToString(" · ")
                    val er = s.error
                    artista.setTextColor(Color.parseColor(if (er != null) "#FF8A80" else "#B9B0E8"))
                    if (er != null) artista.text = textoError(er, er)
                    if (play.tipo != (if (s.playing) 2 else 1)) { play.tipo = if (s.playing) 2 else 1; play.invalidate() }
                    stem.visibility = if (s.stemsAvailable) View.VISIBLE else View.GONE
                    stem.text = when (s.stem) { StemMode.BOTH -> "Completo"; StemMode.VOICE -> "Solo voz"; StemMode.MUSIC -> "Solo música" }
                    val tr0 = s.track; val pc = if (tr0 != null) core.downloads.value[tr0.id] else null
                    dl.text = when { tr0 == null -> "Descargar"; core.saved.value.any { it.track.id == tr0.id } -> "Guardada ✓"; pc != null -> "Bajando $pc%"; else -> "Descargar" }
                    etiqueta()
                    cargarCaratula(s.track?.thumbnailUrl)
                    if (letra.datos != l) letra.datos = l
                    sync.visibility = if (activa == 1 && letra.datos.level != "plain") View.VISIBLE else View.GONE
                    letra.despertar()
                    pSig(q.items.mapIndexed { i, t -> if (i == q.index) t.copy(title = "▶ " + t.title) else t })
                    if (activa == 2) { relacionadas(s.track); pRel(relItems) }
                }
                play.requestFocus()
                pestana(tabInicial); tabInicial = 1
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
        refrescar(); seguro("barra") { barra.accion() }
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
    override fun onBackPressed() {
        if (pantalla == P.REPRODUCTOR && letraRef?.isFocused == true && letraRef?.datos?.level == "plain") { tabLetra?.requestFocus(); return }
        if (pantalla != P.INICIO) { ir(if (pantalla == P.REPRODUCTOR) volverA else P.INICIO); return }
        if (atrasDialogo?.isShowing == true) { salir(); return }
        atrasDialogo = AlertDialog.Builder(this).setTitle("¿Salir de MusicTV?").setMessage("Se va a detener la música. Pulsa Atrás otra vez para salir.")
            .setPositiveButton("Salir") { _, _ -> salir() }.setNegativeButton("Quedarme", null)
            .setOnKeyListener { _, k, e -> if (k == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) { salir(); true } else false }.show()
    }
    /** Para la música, cierra la app y la mata, para que no quede nada en segundo plano. */
    private fun salir() {
        core.shutdown(); finishAndRemoveTask()
        reloj.postDelayed({ Process.killProcess(Process.myPid()) }, 300)
    }
    override fun onStart() {
        super.onStart()
        core.resumeUi(); if (pantalla == P.CELULAR) core.startPairing()
        meteoro.empezar(); reloj.post(medir); reloj.post(barra)
    }
    override fun onStop() {
        reloj.removeCallbacks(medir); reloj.removeCallbacks(barra); meteoro.parar(); urlCaratula = null; carView?.img = null
        if (pantalla == P.CELULAR) core.stopPairing()
        core.releaseUi()
        super.onStop()
    }
    override fun onDestroy() { diag.shutdown(); scope.cancel(); super.onDestroy() }
}
