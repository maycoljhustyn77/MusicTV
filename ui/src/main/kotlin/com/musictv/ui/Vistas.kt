package com.musictv.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.os.SystemClock
import android.view.KeyEvent
import com.musictv.core.api.LyricsState
import com.musictv.core.api.PlayerState
import kotlin.random.Random

/** Fondo "Espacial": se dibuja UNA sola vez, opaco, en 16 bits. */
fun fondoEspacial(w: Int, h: Int): Bitmap {
    val b = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
    val c = Canvas(b)
    c.scale(w / 1280f, h / 720f) // medidas del dibujo aprobado
    val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    fun col(s: String) = Color.parseColor(s)
    p.shader = LinearGradient(0f, 0f, 0f, 580f,
        intArrayOf(col("#0B0A26"), col("#2A226C"), col("#7055B4"), col("#D195CD"), col("#5B489F")),
        floatArrayOf(0f, .56f, .75f, .9f, 1f), Shader.TileMode.CLAMP)
    c.drawRect(0f, 0f, 1280f, 720f, p)
    p.shader = RadialGradient(640f, 267f, 220f, intArrayOf(col("#CC9C86E8"), col("#999C86E8"), 0), floatArrayOf(0f, .75f, 1f), Shader.TileMode.CLAMP)
    c.drawCircle(640f, 267f, 220f, p)
    p.shader = RadialGradient(600f, 200f, 260f, col("#4A3CA6"), col("#141040"), Shader.TileMode.CLAMP)
    c.drawCircle(640f, 267f, 167f, p)
    p.shader = null
    p.style = Paint.Style.STROKE; p.strokeWidth = 2f; p.color = col("#B9B0E8")
    c.drawCircle(640f, 267f, 167f, p)
    p.style = Paint.Style.FILL; p.color = col("#DDD8FF")
    val r = Random(7)
    repeat(70) { c.drawCircle(r.nextInt(1280).toFloat(), r.nextInt(390).toFloat(), .5f + r.nextFloat(), p) }
    fun monte(color: String, vararg y: Int) {
        val path = Path().apply { moveTo(0f, 720f) }
        y.forEachIndexed { i, v -> path.lineTo(i * 1280f / (y.size - 1), v.toFloat()) }
        path.lineTo(1280f, 720f); p.color = col(color); c.drawPath(path, p)
    }
    monte("#65509C", 547, 544, 529, 511, 541, 536, 526, 533, 530, 542, 546, 529, 527, 531, 547)
    monte("#1D1646", 600, 589, 575, 563, 573, 572, 593, 599, 562, 574, 589, 555, 553, 563, 600)
    monte("#0F0B28", 660, 637, 641, 644, 616, 660, 603, 614, 656, 597, 660)
    return b
}

/** Vista pequeña: se mueve con translation, no se redibuja. */
class Meteoro(c: Context) : View(c) {
    var activo = true
    private var turno = 0
    private val esperas = longArrayOf(11000, 14000, 17000)
    var duracion = 1100L
    private val lanzar = Runnable { volar() }
    init {
        background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0, Color.WHITE))
        rotation = 25f; alpha = 0f
    }
    fun empezar() { parar(); if (activo) postDelayed(lanzar, esperas[turno % 3]) }
    fun parar() { removeCallbacks(lanzar); animate().cancel(); alpha = 0f }
    private fun volar() {
        val ancho = (parent as View).width
        translationX = ancho * floatArrayOf(.05f, .55f, .3f)[turno % 3]
        translationY = 20f + 40f * (turno % 3); alpha = 1f; turno++
        animate().translationXBy(ancho * .2f).translationYBy(ancho * .093f).setDuration(duracion)
            .withEndAction { alpha = 0f; empezar() }
    }
}

/** Reloj propio de la letra: se ACERCA poco a poco a la posición real (llega ~2 veces por segundo) para que no salte. */
class RelojLetra {
    private var base = 0.0; private var t0 = 0L; private var sonando = false; private var id: String? = null
    fun ahora(): Double = if (sonando) base + (SystemClock.elapsedRealtime() - t0) / 1000.0 else base
    fun saltar(x: Double) { base = x; t0 = SystemClock.elapsedRealtime() }
    fun actualizar(s: PlayerState) {
        val ahoraMs = SystemClock.elapsedRealtime()
        val edad = (System.currentTimeMillis() - s.updatedAtMs).coerceAtLeast(0) / 1000.0
        val real = s.positionSec + if (s.playing) edad else 0.0
        val mia = ahora()
        val otra = id != s.track?.id
        if (otra || !s.playing || !sonando || s.buffering || Math.abs(real - mia) > 0.3) { base = real; t0 = ahoraMs }
        else { base = mia + (real - mia) * 0.25; t0 = ahoraMs }
        sonando = s.playing && !s.buffering; id = s.track?.id
    }
}

/** Letra a la izquierda. Tamaño FIJO: las líneas largas bajan de renglón, no se achican. Nada se crea en onDraw. */
class Letra(c: Context, private val posicion: () -> Double, private val duracion: () -> Double, private val sonando: () -> Boolean) : View(c) {
    var datos = LyricsState()
        set(v) { field = v; plano = v.plain.lines().filter { it.isNotBlank() }; ags = v.lines.mapNotNull { it.agent }.distinct(); clave = -2; idx = -1; invalidate() }
    var modoColor = 0
        set(v) { field = v; hint() }
    var ajuste = 0.0
        set(v) { field = v; hint() }
    var alGuardar: (Int, Double) -> Unit = { _, _ -> }
    private var plano: List<String> = emptyList()
    private var ags: List<String> = emptyList()
    private val alt = intArrayOf(0xFF2DE2E6.toInt(), 0xFFFF4D9D.toInt(), 0xFF3CFF8A.toInt())
    private fun agIdx(a: String?) = if (a == null || ags.size < 2) 0 else ags.indexOf(a)
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.LEFT }
    private val fondo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0xD9, 0x10, 0x0C, 0x30) }
    private val linea = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dens; color = Color.parseColor("#3A2F8F") }
    private val foco = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dens; color = Color.parseColor("#F2A6D8") }
    private val colHint = Color.parseColor("#D9D2FF")
    private val marco = RectF()
    private val colores = intArrayOf(Color.parseColor("#4B4380"), Color.parseColor("#6D65A0"), 0, Color.parseColor("#8A82B8"), Color.parseColor("#6D65A0"), Color.parseColor("#4B4380"))
    private val factor = floatArrayOf(.6f, .66f, 1f, .66f, .6f, .55f)
    private val tx = Array(6) { "" }
    private var fil: Array<List<String>> = Array(6) { emptyList() }
    private val tam = FloatArray(6)
    private val yTop = FloatArray(6)
    private var clave = -2; private var idx = -1
    private var anchos = FloatArray(0); private var ini = IntArray(0)
    private var g = 0f; private var margen = 0f
    private var ultimaHuella = 0; private var ultimoDibujo = 0L
    private var hint = ""
    private val hsv = FloatArray(3)
    private val nombres = arrayOf("Amarillo", "Violeta y cian", "Rosa y ámbar", "Verde a magenta", "Arcoíris")
    private val paletas = arrayOf(
        intArrayOf(0xFFFFD54A.toInt()), intArrayOf(0xFF7C5CFF.toInt(), 0xFF2DE2E6.toInt()),
        intArrayOf(0xFFFF4D9D.toInt(), 0xFFFFB454.toInt()),
        intArrayOf(0xFF3CFF3C.toInt(), 0xFF2DE2E6.toInt(), 0xFF8A4DFF.toInt(), 0xFFFF4DDC.toInt()), intArrayOf(0))
    private val tick = Runnable {
        val ahora = SystemClock.uptimeMillis(); val h = huella()
        val cada = if (ini.isNotEmpty()) 33L else 1000L
        if (h != ultimaHuella || ahora - ultimoDibujo >= cada) invalidate()   // dibuja si cambió ≥1 px o pasó el tiempo
        else if (sonando()) postOnAnimation(tickRef)
    }
    private val tickRef: Runnable get() = tick
    init { isFocusable = true }

    fun despertar() { if (sonando()) { removeCallbacks(tick); postOnAnimation(tick) } }
    override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { clave = -2 }
    override fun onFocusChanged(gained: Boolean, dir: Int, r: Rect?) { super.onFocusChanged(gained, dir, r); hint(); invalidate() }
    private fun hint() {
        val s = "%+.1f s".format(ajuste)
        hint = if (isFocused) "OK: color (${nombres[modoColor]}) · ◀ ▶: sincronía $s" else if (ajuste != 0.0) "Sincronía $s" else ""
        invalidate()
    }
    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        when (k) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                ajuste = Math.round((ajuste + if (k == KeyEvent.KEYCODE_DPAD_LEFT) -.1 else .1).coerceIn(-3.0, 3.0) * 10) / 10.0
                alGuardar(modoColor, ajuste); return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { modoColor = (modoColor + 1) % 5; alGuardar(modoColor, ajuste); return true }
        }
        return super.onKeyDown(k, e)
    }

    private fun colorPalabra(k: Int, n: Int, t: Double, ag: Int = 0): Int {
        if (ag > 0) return alt[(ag - 1) % 3]   // dúo: cada cantante, su color
        if (modoColor == 4) { hsv[0] = ((t * 40 + k * 28) % 360).toFloat(); hsv[1] = .65f; hsv[2] = 1f; return Color.HSVToColor(hsv) }
        val s = paletas[modoColor]; if (s.size == 1) return s[0]
        val f = (k + .5f) / n * (s.size - 1); val a = f.toInt().coerceAtMost(s.size - 2); val u = f - a
        val x = s[a]; val y = s[a + 1]
        return Color.rgb(((x shr 16 and 255) + ((y shr 16 and 255) - (x shr 16 and 255)) * u).toInt(),
            ((x shr 8 and 255) + ((y shr 8 and 255) - (x shr 8 and 255)) * u).toInt(), ((x and 255) + ((y and 255) - (x and 255)) * u).toInt())
    }
    private fun lineaActual(t: Double): Int {
        val l = datos.lines; var i = idx
        if (i < 0 || i >= l.size || t < l[i].t - 0.25 || (i + 1 < l.size && t >= l[i + 1].t)) i = l.indexOfLast { it.t <= t && !it.bg }   // los coros (bg) no son la línea actual
        idx = i; return i
    }
    /** Sin tiempos: la letra baja repartida con la canción (sin moverse en los primeros ~8 s ni en los últimos ~15 s). */
    private fun lineaPlano(t: Double): Int {
        val n = plano.size; val d = duracion(); if (n <= 1 || d <= 0) return 0
        val a = minOf(8.0, d * .1); val b = minOf(15.0, d * .1)
        return (((t - a) / maxOf(d - a - b, 1.0)).coerceIn(0.0, 1.0) * (n - 1)).toInt()
    }
    private fun huella(): Int {
        val t = posicion() + ajuste
        val i = if (datos.level == "plain") lineaPlano(t) else lineaActual(t)
        if (i != clave || ini.isEmpty()) return i * 10000
        val w = datos.lines[i].words ?: return i * 10000
        var px = 0f
        for (k in w.indices) { val u = ((t - w[k].t) / maxOf(w[k].d, .05)).coerceIn(0.0, 1.0).toFloat(); px += anchos[k] * u; if (u < 1f) break }
        return i * 10000 + px.toInt()
    }

    private fun partir(s: String, t: Float, max: Int): List<String> {
        if (s.isEmpty()) return emptyList()
        p.textSize = t; val ok = width - 2 * margen
        val res = ArrayList<String>(); var fila = ""
        for (w in s.split(' ')) {
            val x = if (fila.isEmpty()) w else "$fila $w"
            if (fila.isNotEmpty() && p.measureText(x) > ok) { res.add(fila); fila = w } else fila = x
        }
        if (fila.isNotEmpty()) res.add(fila)
        if (res.size > max) { val r = ArrayList(res.subList(0, max)); r[max - 1] = r[max - 1] + "…"; return r }
        return res
    }

    private fun preparar(i: Int, modoPlano: Boolean) {
        clave = i; g = height * .072f; margen = width * .05f
        val l = datos.lines
        for (k in 0..5) { val j = i - 2 + k; tx[k] = if (modoPlano) plano.getOrElse(j) { "" } else (l.getOrNull(j)?.text ?: "") }
        val w = if (modoPlano) null else l.getOrNull(i)?.words
        val porPalabra = datos.level == "word" && w != null
        for (k in 0..5) { tam[k] = g * factor[k]; fil[k] = if (k == 2 && porPalabra) emptyList() else partir(tx[k], tam[k], if (k == 2) 4 else 2) }
        var filasAct = maxOf(1, fil[2].size)
        if (porPalabra) {
            p.textSize = g
            anchos = FloatArray(w!!.size) { p.measureText(w[it].text) }
            val starts = ArrayList<Int>(); starts.add(0)
            var x = 0f; val ok = width - 2 * margen
            for (k in w.indices) { if (x + anchos[k] > ok && x > 0) { starts.add(k); x = 0f }; x += anchos[k] }
            starts.add(w.size); ini = starts.toIntArray(); filasAct = ini.size - 1
        } else ini = IntArray(0)
        val yc = height * .34f; yTop[2] = yc
        var y = yc - g * .5f
        for (k in 1 downTo 0) { y -= fil[k].size * tam[k] * 1.2f; yTop[k] = y; y -= g * .25f }
        y = yc + filasAct * g * 1.2f + g * .45f
        for (k in 3..5) { yTop[k] = y; y += fil[k].size * tam[k] * 1.2f + g * .25f }
    }

    private fun filas(c: Canvas, k: Int) {
        val f = fil[k]; if (f.isEmpty()) return
        p.textSize = tam[k]
        for (r in f.indices) { val y = yTop[k] + tam[k] * (.95f + r * 1.2f); if (y > -tam[k] && y < height + tam[k]) c.drawText(f[r], margen, y, p) }
    }

    override fun onDraw(c: Canvas) {
        marco.set(1f, 1f, width - 1f, height - 1f)
        c.drawRoundRect(marco, 14 * dens, 14 * dens, fondo); c.drawRoundRect(marco, 14 * dens, 14 * dens, if (isFocused) foco else linea)
        val t = posicion() + ajuste; val d = datos
        c.save(); c.clipRect(4 * dens, 4 * dens, width - 4 * dens, height - 4 * dens)
        if (d.level == "loading" || d.level == "none" || (d.level != "plain" && d.lines.isEmpty())) {
            p.textSize = height * .06f; p.color = Color.LTGRAY
            c.drawText(if (d.level == "loading") "Buscando letra…" else "Sin letra", width * .05f, height * .5f, p)
        } else {
            val modoPlano = d.level == "plain"
            val i = if (modoPlano) lineaPlano(t) else lineaActual(t)
            if (i != clave || g == 0f) preparar(i, modoPlano)
            for (k in 0..5) if (k != 2) { p.color = colores[k]; filas(c, k) }
            if (ini.isEmpty()) { p.color = if (modoPlano) Color.WHITE else colorPalabra(0, 1, t, agIdx(d.lines.getOrNull(i)?.agent)); filas(c, 2) }
            else {
                val w = d.lines[i].words!!; p.textSize = g
                val ag = agIdx(d.lines[i].agent)
                for (r in 0 until ini.size - 1) {
                    var px = margen; val y = yTop[2] + g * (.95f + r * 1.2f)
                    for (k in ini[r] until ini[r + 1]) {
                        val a = anchos[k]
                        p.color = Color.WHITE; c.drawText(w[k].text, px, y, p)
                        val parte = ((t - w[k].t) / maxOf(w[k].d, .05)).coerceIn(0.0, 1.0).toFloat()
                        if (parte > 0f) { c.save(); c.clipRect(px, y - g, px + a * parte, y + g * .4f); p.color = colorPalabra(k, w.size, t, ag); c.drawText(w[k].text, px, y, p); c.restore() }
                        px += a
                    }
                }
            }
        }
        c.restore()
        if (hint.isNotEmpty()) { p.textSize = height * .034f; p.color = colHint; c.drawText(hint, width * .05f, height - 10 * dens, p) }
        ultimoDibujo = SystemClock.uptimeMillis(); ultimaHuella = huella()
        if (sonando()) postOnAnimation(tick)
    }
}
/** Iconos de las tarjetas del inicio, dibujados (sin imágenes). 0 lupa, 1 guardadas, 2 celular. */
class Icono(c: Context, private val tipo: Int, private val col: Int) : View(c) {
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ph = Path()
    override fun onMeasure(w: Int, h: Int) { val s = (dens * 52).toInt(); setMeasuredDimension(s, s) }
    override fun onDraw(c: Canvas) {
        val s = width.toFloat(); p.color = col; p.strokeWidth = 4 * dens; p.strokeCap = Paint.Cap.ROUND
        when (tipo) {
            0 -> { p.style = Paint.Style.STROKE; c.drawCircle(s * .42f, s * .42f, s * .26f, p); c.drawLine(s * .62f, s * .62f, s * .86f, s * .86f, p) }
            1 -> { p.style = Paint.Style.FILL; ph.reset(); ph.moveTo(s * .28f, s * .12f); ph.lineTo(s * .72f, s * .12f); ph.lineTo(s * .72f, s * .88f); ph.lineTo(s * .5f, s * .68f); ph.lineTo(s * .28f, s * .88f); ph.close(); c.drawPath(ph, p) }
            else -> { p.style = Paint.Style.STROKE; c.drawRoundRect(s * .3f, s * .08f, s * .7f, s * .92f, 6 * dens, 6 * dens, p); p.style = Paint.Style.FILL; c.drawCircle(s * .5f, s * .78f, 2.5f * dens, p) }
        }
    }
}
val ROSA = Color.parseColor("#F2A6D8")
/** Botón redondo con icono dibujado (sin imágenes). tipo: 0 anterior, 1 play, 2 pausa, 3 siguiente. */
class Redondo(c: Context, var tipo: Int, private val grande: Boolean) : View(c) {
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ph = Path()
    init { isFocusable = true; isClickable = true; setOnFocusChangeListener { v, f -> v.scaleX = if (f) 1.12f else 1f; v.scaleY = v.scaleX; v.invalidate() } }
    override fun onMeasure(w: Int, h: Int) { val s = (dens * (if (grande) 76 else 60)).toInt(); setMeasuredDimension(s, s) }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val r = cx - 8 * dens
        if (isFocused) { p.style = Paint.Style.STROKE; p.strokeWidth = 3 * dens; p.color = ROSA; c.drawCircle(cx, cx, r + 4 * dens, p) }
        p.style = Paint.Style.FILL
        p.color = if (grande) AMARILLO else if (isFocused) Color.parseColor("#5B48B0") else Color.parseColor("#1D1646")
        c.drawCircle(cx, cx, r, p)
        p.color = if (grande) Color.parseColor("#17123A") else Color.WHITE
        val s = r * .42f; ph.reset()
        when (tipo) {
            1 -> { ph.moveTo(cx - s * .7f, cx - s); ph.lineTo(cx - s * .7f, cx + s); ph.lineTo(cx + s, cx); ph.close(); c.drawPath(ph, p) }
            2 -> { c.drawRect(cx - s * .8f, cx - s, cx - s * .2f, cx + s, p); c.drawRect(cx + s * .2f, cx - s, cx + s * .8f, cx + s, p) }
            3 -> { ph.moveTo(cx - s, cx - s); ph.lineTo(cx - s, cx + s); ph.lineTo(cx + s * .6f, cx); ph.close(); c.drawPath(ph, p); c.drawRect(cx + s * .7f, cx - s, cx + s, cx + s, p) }
            else -> { ph.moveTo(cx + s, cx - s); ph.lineTo(cx + s, cx + s); ph.lineTo(cx - s * .6f, cx); ph.close(); c.drawPath(ph, p); c.drawRect(cx - s, cx - s, cx - s * .7f, cx + s, p) }
        }
    }
}
/** Barra de tiempo fina y redonda. Con el foco, izquierda/derecha adelanta o atrasa (más rápido si lo mantienes). */
class BarraT(c: Context) : View(c) {
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    var mover: ((Int) -> Unit)? = null
    var frac = 0f
        set(v) { if (v != field) { field = v; invalidate() } }
    init { isFocusable = true }
    override fun onFocusChanged(gained: Boolean, dir: Int, rect: Rect?) { super.onFocusChanged(gained, dir, rect); invalidate() }
    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) {
            val paso = if (e.repeatCount > 6) 15 else 5
            mover?.invoke(if (k == KeyEvent.KEYCODE_DPAD_LEFT) -paso else paso); return true
        }
        return super.onKeyDown(k, e)
    }
    override fun onDraw(c: Canvas) {
        val y = height / 2f; val w = width.toFloat(); val f = isFocused
        val h = (if (f) 5 else 3) * dens; val rad = (if (f) 10 else 7) * dens
        if (f) { p.style = Paint.Style.STROKE; p.strokeWidth = 2 * dens; p.color = ROSA; r.set(1f, 1f, w - 1f, height - 1f); c.drawRoundRect(r, 12 * dens, 12 * dens, p); p.style = Paint.Style.FILL }
        val x0 = 10 * dens; val ancho = w - 2 * x0
        p.color = Color.parseColor("#2A226C"); r.set(x0, y - h, x0 + ancho, y + h); c.drawRoundRect(r, h, h, p)
        p.color = AMARILLO; r.set(x0, y - h, x0 + ancho * frac, y + h); c.drawRoundRect(r, h, h, p)
        p.color = Color.WHITE; c.drawCircle(x0 + ancho * frac, y, rad, p)
    }
}
/** Carátula cuadrada con esquinas redondas; si no hay foto, dibuja el planeta. */
class Caratula(c: Context) : View(c) {
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clip = Path(); private val r = RectF()
    var img: Bitmap? = null
        set(v) { field = v; invalidate() }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); r.set(0f, 0f, w, w)
        clip.reset(); clip.addRoundRect(r, 14 * dens, 14 * dens, Path.Direction.CW)
        c.save(); c.clipPath(clip)
        val b = img
        if (b != null) c.drawBitmap(b, null, r, p) else {
            p.color = Color.parseColor("#2A226C"); c.drawRect(r, p)
            p.color = Color.parseColor("#3B2F8F"); c.drawCircle(w / 2, w * .45f, w * .35f, p)
            p.color = Color.parseColor("#4A3CA6"); c.drawCircle(w / 2, w * .45f, w * .28f, p)
            p.color = Color.parseColor("#1D1646"); c.drawRect(0f, w * .78f, w, w, p)
        }
        c.restore()
        p.style = Paint.Style.STROKE; p.strokeWidth = 2 * dens; p.color = Color.parseColor("#3A2F8F"); c.drawPath(clip, p); p.style = Paint.Style.FILL
    }
}
val AMARILLO = Color.parseColor("#FFD54A")
