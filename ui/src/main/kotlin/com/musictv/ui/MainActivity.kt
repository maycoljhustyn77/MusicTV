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
    private val limpiarSeek = Runnable { seekObjetivo = null }
    private var atrasDialogo: AlertDialog? = null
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
            medidor.text = "UI-C8 · Total ${m.totalPss / 1024} MB · Java+nativo ${mb("summary.java-heap") + mb("summary.native-heap")} MB · ${cuadros / 2} c/s · $ms ms" +
                if (meteoro.activo) "" else " · meteoro apagado"
            cuadros = 0; nanos = 0
            if (!meteoro.activo && SystemClock.uptimeMillis() > reactivarMeteoro) { meteoro.activo = true; lentos = 0; meteoro.empezar() }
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
        raiz.addView(caja)
        raiz.addView(meteoro, FrameLayout.LayoutParams(dp(180), dp(3)))
        raiz.addView(medidor, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        setContentView(raiz)
        // Cuadros realmente dibujados; si el meteoro coincide con cuadros lentos, se apaga.
        window.addOnFrameMetricsAvailableListener({ _, f, _ ->
            val d = f.getMetric(FrameMetrics.TOTAL_DURATION)
            cuadros++; nanos += d
            if (meteoro.alpha > 0 && d > 50_000_000) { ultimoLento = SystemClock.uptimeMillis(); if (++lentos >= 25) { meteoro.activo = false; meteoro.parar(); reactivarMeteoro = SystemClock.uptimeMillis() + 60_000 } }
        }, reloj)
        scope.launch { core.state.collect { relojLetra.actualizar(it); raiz.keepScreenOn = it.playing; alCambiar() } }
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
    private fun textoError(c: String, m: String) = textoBase(c, m) + " ($c)"
    private fun textoBase(c: String, m: String) = when (c) {
        "STORAGE_FULL" -> "No hay espacio. Borra alguna guardada."
        "QUEUE_FULL" -> "La cola está llena (100)."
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
                (col.getChildAt(0) as TextView).text = t.title; (col.getChildAt(1) as TextView).text = t.artist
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

    /** Una sola carátula en memoria (≤ 360×360, 16 bits ≈ 0,26 MB); sin librerías. */
    private fun cargarCaratula(url: String?) {
        if (url == urlCaratula) return
        urlCaratula = url; imgActual = null; carView?.img = null
        if (url == null) return
        scope.launch {
            val b = withContext(Dispatchers.IO) { try { descargar(url) } catch (e: Exception) { null } }
            if (url == urlCaratula) { imgActual = b; carView?.img = b }
        }
    }
    private fun descargar(u: String, lado: Int = 360): Bitmap? {
        val cx = URL(u).openConnection() as HttpURLConnection
        cx.connectTimeout = 8000; cx.readTimeout = 8000
        val bytes = cx.inputStream.use { it.readBytes() }
        if (bytes.size > 3_000_000) return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var s = 1
        while (minOf(o.outWidth, o.outHeight) / (s * 2) >= lado) s *= 2
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s; inPreferredConfig = Bitmap.Config.RGB_565 }) ?: return null
        val m = minOf(b.width, b.height)
        return if (b.width == b.height) b else Bitmap.createBitmap(b, (b.width - m) / 2, (b.height - m) / 2, m, m).also { b.recycle() }
    }
    /** Miniaturas de las listas: 2 descargas a la vez y máximo 40 en memoria (≈ 1 MB). */
    private val mini = android.util.LruCache<String, Bitmap>(40)
    private val hilos = java.util.concurrent.Executors.newFixedThreadPool(2)
    private fun miniatura(car: Caratula, url: String?) {
        car.tag = url
        val c = if (url == null) null else mini.get(url)
        car.img = c
        if (url == null || c != null) return
        hilos.execute {
            if (car.tag != url) return@execute // la fila ya muestra otra canción
            val b = try { descargar(url, 120) } catch (e: Exception) { null }
            if (b != null) runOnUiThread { mini.put(url, b); if (car.tag == url) car.img = b }
        }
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
        carView = null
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
                        catch (e: CoreException) { aviso(textoError(e.code, "No se pudo buscar")) }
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
                val hor = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
                caja.addView(hor, LinearLayout.LayoutParams(-1, -1))
                val izq = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
                hor.addView(izq, LinearLayout.LayoutParams(dp(270), -1))
                val der = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
                hor.addView(der, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = dp(36) })
                Caratula(this).also { it.img = imgActual; carView = it; izq.addView(it, LinearLayout.LayoutParams(dp(240), dp(240)).apply { gravity = Gravity.CENTER_HORIZONTAL }) }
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
                val vistas = arrayOf<View>(lvSig, letra, lvRel)
                val nombres = arrayOf("SIGUIENTES", "LETRA", "RELACIONADAS")
                val tabs = arrayOfNulls<TextView>(3); val rayas = arrayOfNulls<View>(3)
                var activa = -1
                fun pestana(i: Int) {
                    activa = i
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
                        setOnClickListener { pestana(i) }   // se elige con OK, no al pasar el foco
                    }
                    val r = View(this).apply { setBackgroundColor(AMARILLO) }
                    col.addView(t, -1, -2); col.addView(r, LinearLayout.LayoutParams(-1, dp(3)).apply { setMargins(dp(20), dp(2), dp(20), 0) })
                    filaT.addView(col, LinearLayout.LayoutParams(0, -2, 1f)); tabs[i] = t; rayas[i] = r
                }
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
                    cargarCaratula(s.track?.thumbnailUrl)
                    if (letra.datos != l) letra.datos = l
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
    override fun onBackPressed() {
        if (pantalla != P.INICIO) { ir(P.INICIO); return }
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
    override fun onStop() {
        reloj.removeCallbacks(medir); reloj.removeCallbacks(barra); meteoro.parar(); imgActual = null; urlCaratula = null; carView?.img = null
        if (pantalla == P.CELULAR) core.stopPairing()
        core.releaseUi()
        super.onStop()
    }
    override fun onDestroy() { hilos.shutdown(); scope.cancel(); super.onDestroy() }
}
