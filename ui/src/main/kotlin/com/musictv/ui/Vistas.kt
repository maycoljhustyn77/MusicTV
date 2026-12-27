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

/** Letra: varias líneas. Cada cantante a su lado (v1 izquierda, v2 derecha, sin cantante al centro), los coros más chicos y
 *  pintados, y si dos líneas suenan a la vez se ven las dos. Sin tiempos: la mueves tú. Nada se crea en onDraw. */
class Letra(c: Context, private val posicion: () -> Double, private val duracion: () -> Double, private val sonando: () -> Boolean) : View(c) {
    private class Bloque(val idx: Int, val tam: Float, val activo: Boolean, val lado: Int, val bg: Boolean, val color: Int) {
        var filas: List<String> = emptyList()
        var ini = IntArray(0); var anchos = FloatArray(0); var anchoFila = FloatArray(0)
        var textos: Array<String> = emptyArray()   // palabras tal como se dibujan (con su espacio)
        var nFilas = 1; var top = 0f
        var trad: List<String> = emptyList(); var anchoTrad = FloatArray(0); var tamT = 0f   // traducción debajo de la línea
        fun alto(): Float = nFilas * tam * 1.2f + (if (trad.isNotEmpty()) trad.size * tamT * 1.2f + tam * .08f else 0f)
    }
    var datos = LyricsState()
        set(v) { field = v; preparaDatos(v); clave = -2L; idx = -1; scroll = 0; hint() }
    var modoColor = 0
        set(v) { field = v; hint() }
    var ajuste = 0.0
        set(v) { field = v; hint() }
    var alGuardar: (Int, Double) -> Unit = { _, _ -> }
    var traduccion: List<String> = emptyList()   // la línea i de la letra se traduce en traduccion[i] (vacía = sin traducción)
        set(v) { if (v !== field) { field = v; clave = -2L; invalidate() } }
    var verHint = true   // false cuando la pantalla ya trae sus propios botones de sincronía
    fun ajustar(d: Double) { ajuste = Math.round((ajuste + d).coerceIn(-3.0, 3.0) * 10) / 10.0; alGuardar(modoColor, ajuste) }
    private var fin = DoubleArray(0)
    private var plainTexto: List<String> = emptyList()
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.LEFT }
    private val fondo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0xD9, 0x10, 0x0C, 0x30) }
    private val linea = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dens; color = Color.parseColor("#3A2F8F") }
    private val foco = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dens; color = Color.parseColor("#F2A6D8") }
    private val barra = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#8A82B8") }
    private val colHint = Color.parseColor("#D9D2FF")
    private val colTrad = Color.parseColor("#CFC8F5")
    private val pt = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT; textAlign = Paint.Align.LEFT }
    private val plainEsTrad = ArrayList<Boolean>()
    private val colPrev = Color.parseColor("#5F5798"); private val colNext = Color.parseColor("#8A82B8")
    private val colBg = Color.parseColor("#C9C2F2")
    private val marco = RectF()
    private val bloques = ArrayList<Bloque>()
    private val act = IntArray(3); private val tmp = IntArray(3); private var nAct = 0
    private var clave = -2L; private var idx = -1; private var rapido = false
    private var g = 0f; private var margen = 0f
    private var ultimaHuella = 0; private var ultimoDibujo = 0L
    private var hint = ""
    private val hsv = FloatArray(3)
    private val nombres = arrayOf("Amarillo", "Violeta y cian", "Rosa y ámbar", "Verde a magenta", "Arcoíris")
    private val alt = intArrayOf(0xFF2DE2E6.toInt(), 0xFFFF4D9D.toInt(), 0xFF3CFF8A.toInt())
    private val paletas = arrayOf(
        intArrayOf(0xFFFFD54A.toInt()), intArrayOf(0xFF7C5CFF.toInt(), 0xFF2DE2E6.toInt()),
        intArrayOf(0xFFFF4D9D.toInt(), 0xFFFFB454.toInt()),
        intArrayOf(0xFF3CFF3C.toInt(), 0xFF2DE2E6.toInt(), 0xFF8A4DFF.toInt(), 0xFFFF4DDC.toInt()), intArrayOf(0))
    // letra sin tiempos
    private var plainFilas = ArrayList<String>(); private var scroll = 0; private var visFilas = 8
    private val tick = Runnable {
        val ahora = SystemClock.uptimeMillis(); val h = huella()
        if (h != ultimaHuella || ahora - ultimoDibujo >= (if (rapido) 33L else 1000L)) invalidate()
        else if (sonando()) postOnAnimation(tickRef)
    }
    private val tickRef: Runnable get() = tick
    init { isFocusable = true }

    fun despertar() { if (sonando() && datos.level != "plain") { removeCallbacks(tick); postOnAnimation(tick) } }
    override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { clave = -2L }
    override fun onFocusChanged(gained: Boolean, dir: Int, r: Rect?) { super.onFocusChanged(gained, dir, r); hint(); invalidate() }
    private fun hint() {
        hint = if (datos.level == "plain") { if (isFocused) "▲ ▼ mover la letra · Atrás: salir" else "" }
        else if (isFocused) "OK: cambiar el color (${nombres[modoColor]})" else ""
        invalidate()
    }
    override fun onKeyDown(k: Int, e: KeyEvent): Boolean {
        if (datos.level == "plain") {
            val paso = if (e.repeatCount > 4) 3 else 1
            when (k) {
                KeyEvent.KEYCODE_DPAD_UP -> { if (scroll == 0) return super.onKeyDown(k, e); scroll = maxOf(0, scroll - paso); invalidate(); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { scroll = minOf(maxOf(0, plainFilas.size - visFilas + 2), scroll + paso); invalidate(); return true }
            }
            return super.onKeyDown(k, e)
        }
        when (k) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { modoColor = (modoColor + 1) % 5; alGuardar(modoColor, ajuste); return true }
        }
        return super.onKeyDown(k, e)
    }

    /** 0 izquierda (v1, M), 2 derecha (v2, F), 1 centro (sin cantante, dueto, grupo). */
    private fun lado(a: String?): Int {
        if (a == null) return 1
        val u = a.uppercase(); val n = u.filter { it.isDigit() }.toIntOrNull()
        return when { u == "M" -> 0; u == "F" -> 2; n == 1 -> 0; n == 2 -> 2; else -> 1 }
    }
    private fun preparaDatos(v: LyricsState) {
        val l = v.lines
        fin = DoubleArray(l.size) { i ->
            val w = l[i].words
            if (!w.isNullOrEmpty()) w.maxOf { it.t + it.d }
            else { var j = i + 1; while (j < l.size && (l[j].bg || l[j].t <= l[i].t)) j++; if (j < l.size) l[j].t else l[i].t + 4.0 }
        }
        plainTexto = v.plain.split("\n")
    }
    private fun colorPalabra(k: Int, n: Int, t: Double, ag: Int = 0): Int {
        if (ag > 0) return alt[(ag - 1) % 3]   // la voz 2 (derecha) con su propio color
        if (modoColor == 4) { hsv[0] = ((t * 40 + k * 28) % 360).toFloat(); hsv[1] = .65f; hsv[2] = 1f; return Color.HSVToColor(hsv) }
        val s = paletas[modoColor]; if (s.size == 1) return s[0]
        val f = (k + .5f) / n * (s.size - 1); val a = f.toInt().coerceAtMost(s.size - 2); val u = f - a
        val x = s[a]; val y = s[a + 1]
        return Color.rgb(((x shr 16 and 255) + ((y shr 16 and 255) - (x shr 16 and 255)) * u).toInt(),
            ((x shr 8 and 255) + ((y shr 8 and 255) - (x shr 8 and 255)) * u).toInt(), ((x and 255) + ((y and 255) - (x and 255)) * u).toInt())
    }
    /** Líneas que suenan ahora (hasta 3, las dos se ven si una empieza antes de que acabe la otra). Devuelve la "clave" del grupo. */
    private fun grupo(t: Double): Long {
        val l = datos.lines; val n = l.size
        var i = idx
        if (i < 0 || i >= n || t < l[i].t - 0.25 || (i + 1 < n && t >= l[i + 1].t)) i = l.indexOfLast { it.t <= t }
        idx = i
        var cnt = 0
        if (i >= 0) { var j = i; while (j >= 0 && j >= i - 4 && cnt < 3) { if (t < fin[j]) { tmp[cnt] = j; cnt++ }; j-- } }
        if (cnt == 0 && i >= 0) { tmp[0] = i; cnt = 1 }
        nAct = cnt; var c = 0L
        for (k in 0 until cnt) { act[k] = tmp[cnt - 1 - k]; c = c * 4096 + (act[k] + 1) }
        return c
    }
    private fun progreso(b: Bloque, t: Double): Float {
        val w = datos.lines[b.idx].words ?: return 0f
        var px = 0f
        for (k in w.indices) { val u = ((t - w[k].t) / maxOf(w[k].d, .05)).coerceIn(0.0, 1.0).toFloat(); px += b.anchos[k] * u; if (u < 1f) break }
        return px
    }
    private fun huella(): Int {
        if (datos.level == "plain") return 0
        val c = grupo(posicion() + ajuste)
        var h = (c % 1000003L).toInt()
        if (c != clave) return h
        val t = posicion() + ajuste
        for (i in 0 until bloques.size) { val b = bloques[i]; if (b.activo && b.anchos.isNotEmpty()) h += progreso(b, t).toInt() }
        return h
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
    private fun crear(j: Int, activo: Boolean, tam0: Float, color: Int): Bloque {
        val ln = datos.lines[j]
        val b = Bloque(j, if (ln.bg) tam0 * (if (activo) .9f else .78f) else tam0, activo, lado(ln.agent), ln.bg, color)
        val w = ln.words
        if (activo && datos.level == "word" && !w.isNullOrEmpty()) {
            p.textSize = b.tam; val ok = width - 2 * margen
            // Si ninguna palabra de la línea trae espacio (pasa con algunos coros), se lo pongo para que no salgan pegadas.
            val pegado = w.size > 1 && w.none { it.text.startsWith(" ") || it.text.endsWith(" ") }
            b.textos = Array(w.size) { if (pegado && it < w.size - 1) w[it].text + " " else w[it].text }
            b.anchos = FloatArray(w.size) { p.measureText(b.textos[it]) }
            val starts = ArrayList<Int>(); starts.add(0); var x = 0f
            for (k in w.indices) { if (x + b.anchos[k] > ok && x > 0) { starts.add(k); x = 0f }; x += b.anchos[k] }
            starts.add(w.size); b.ini = starts.toIntArray(); b.nFilas = b.ini.size - 1
            b.anchoFila = FloatArray(b.nFilas) { r -> var s = 0f; for (k in b.ini[r] until b.ini[r + 1]) s += b.anchos[k]; s }
        } else {
            b.filas = partir(ln.text, b.tam, if (activo) 4 else 2)
            p.textSize = b.tam
            b.anchoFila = FloatArray(b.filas.size) { p.measureText(b.filas[it]) }
            b.nFilas = maxOf(1, b.filas.size)
        }
        val tr = if (datos.level == "plain") null else traduccion.getOrNull(j)
        if (!tr.isNullOrBlank()) {
            b.tamT = b.tam * (if (activo) .66f else .62f); b.trad = partir(tr, b.tamT, 2)
            pt.textSize = b.tamT; b.anchoTrad = FloatArray(b.trad.size) { pt.measureText(b.trad[it]) }
        }
        return b
    }
    private fun preparar(c: Long) {
        clave = c; g = height * .072f; margen = width * .05f
        bloques.clear(); val l = datos.lines
        val a0 = if (nAct > 0) act[0] else idx + 1
        val aN = if (nAct > 0) act[nAct - 1] else idx
        val yc = height * .30f; var y = yc
        for (k in 0 until nAct) { val b = crear(act[k], true, g, 0); b.top = y; y += b.alto() + g * .25f; bloques.add(b) }
        var yp = yc - g * .35f
        for (j in a0 - 1 downTo maxOf(0, a0 - 2)) { val b = crear(j, false, g * .62f, colPrev); yp -= b.alto(); b.top = yp; yp -= g * .2f; bloques.add(b) }
        var yn = y + g * .35f
        for (j in aN + 1..minOf(l.size - 1, aN + 3)) { val b = crear(j, false, g * .62f, colNext); b.top = yn; yn += b.alto() + g * .2f; bloques.add(b) }
        rapido = false
        for (i in 0 until bloques.size) if (bloques[i].activo && bloques[i].anchos.isNotEmpty()) rapido = true
    }
    private fun xFila(lado: Int, ancho: Float) = when (lado) { 0 -> margen; 2 -> width - margen - ancho; else -> (width - ancho) / 2f }

    private fun dibujaBloques(c: Canvas, t: Double) {
        for (bi in 0 until bloques.size) {
            val b = bloques[bi]
            if (b.top > height || b.top + b.alto() < 0) continue
            val ln = datos.lines[b.idx]; p.textSize = b.tam
            if (!b.activo) {
                p.color = b.color
                for (r in b.filas.indices) c.drawText(b.filas[r], xFila(b.lado, b.anchoFila[r]), b.top + b.tam * (.95f + r * 1.2f), p)
            } else if (b.ini.isEmpty()) {
                p.color = colorPalabra(0, 1, t, if (b.lado == 2) 1 else 0)
                for (r in b.filas.indices) c.drawText(b.filas[r], xFila(b.lado, b.anchoFila[r]), b.top + b.tam * (.95f + r * 1.2f), p)
            } else {
                val w = ln.words!!; val ag = if (b.lado == 2) 1 else 0; val base = if (b.bg) colBg else Color.WHITE
                for (r in 0 until b.nFilas) {
                    var px = xFila(b.lado, b.anchoFila[r]); val y = b.top + b.tam * (.95f + r * 1.2f)
                    for (k in b.ini[r] until b.ini[r + 1]) {
                        val a = b.anchos[k]
                        p.color = base; c.drawText(b.textos[k], px, y, p)
                        val parte = ((t - w[k].t) / maxOf(w[k].d, .05)).coerceIn(0.0, 1.0).toFloat()
                        if (parte > 0f) {
                            val col = colorPalabra(k, w.size, t, ag)
                            c.save(); c.clipRect(px - g * .3f, y - b.tam * 1.1f, px + a * parte, y + b.tam * .5f)
                            p.color = col
                            if (parte < 1f) p.setShadowLayer(b.tam * .3f, 0f, 0f, (col and 0x00FFFFFF) or 0xA0000000.toInt())   // brillito solo en la palabra que se canta (barato)
                            c.drawText(b.textos[k], px, y, p); if (parte < 1f) p.clearShadowLayer(); c.restore()
                        }
                        px += a
                    }
                }
            }
            if (b.trad.isNotEmpty()) {
                pt.textSize = b.tamT; pt.color = if (b.activo) colTrad else b.color
                val y0 = b.top + b.nFilas * b.tam * 1.2f
                for (r in b.trad.indices) c.drawText(b.trad[r], xFila(b.lado, b.anchoTrad[r]), y0 + b.tamT * (.95f + r * 1.2f), pt)
            }
        }
    }
    private fun dibujaPlano(c: Canvas) {
        if (clave != -3L || g == 0f) {
            clave = -3L; g = height * .072f; margen = width * .05f; plainFilas.clear()
            plainEsTrad.clear()
            for ((n, s) in plainTexto.withIndex()) {
                if (s.isBlank()) { plainFilas.add(""); plainEsTrad.add(false) }
                else {
                    for (x in partir(s, g * .8f, 6)) { plainFilas.add(x); plainEsTrad.add(false) }
                    val tr = traduccion.getOrNull(n)
                    if (!tr.isNullOrBlank()) for (x in partir(tr, g * .66f, 3)) { plainFilas.add(x); plainEsTrad.add(true) }
                }
            }
            scroll = minOf(scroll, maxOf(0, plainFilas.size - 1))
        }
        val tam = g * .8f; val paso = tam * 1.25f; p.textSize = tam; p.color = Color.WHITE
        val libre = height - (if (!verHint) 46 * dens else 0f)
        visFilas = ((libre - 2 * 14 * dens) / paso).toInt()
        var y = 14 * dens + tam
        var r = scroll
        while (r < plainFilas.size && y < libre) { val s = plainFilas[r]
            if (s.isNotEmpty()) {
                if (plainEsTrad[r]) { pt.textSize = g * .66f; pt.color = colTrad; c.drawText(s, (width - pt.measureText(s)) / 2f, y, pt) }
                else c.drawText(s, (width - p.measureText(s)) / 2f, y, p)
            }
            y += paso; r++ }
        if (plainFilas.size > visFilas) {   // barrita que muestra en qué parte vas
            val tot = height - 28 * dens; val h = tot * visFilas / plainFilas.size
            val top = 14 * dens + (tot - h) * scroll / maxOf(1, plainFilas.size - visFilas)
            marco.set(width - 10 * dens, top, width - 6 * dens, top + h); c.drawRoundRect(marco, 2 * dens, 2 * dens, barra)
        }
    }

    override fun onDraw(c: Canvas) {
        marco.set(1f, 1f, width - 1f, height - 1f)
        c.drawRoundRect(marco, 14 * dens, 14 * dens, fondo); c.drawRoundRect(marco, 14 * dens, 14 * dens, if (isFocused) foco else linea)
        val d = datos; val plano = d.level == "plain"
        val reserva = if (!verHint) 46 * dens else 0f
        c.save(); c.clipRect(4 * dens, 4 * dens, width - 4 * dens, height - 4 * dens - reserva)
        if (d.level == "loading" || d.level == "none" || (!plano && d.lines.isEmpty())) {
            p.textSize = height * .06f; p.color = Color.LTGRAY
            c.drawText(if (d.level == "loading") "Buscando letra…" else "Sin letra", width * .05f, height * .5f, p)
        } else if (plano) dibujaPlano(c)
        else {
            val t = posicion() + ajuste; val cl = grupo(t)
            if (cl != clave || g == 0f) preparar(cl)
            dibujaBloques(c, t)
        }
        c.restore()
        if ((verHint || plano) && hint.isNotEmpty()) { p.textSize = height * .034f; p.color = colHint; c.drawText(hint, width * .05f, height - 10 * dens, p) }
        ultimoDibujo = SystemClock.uptimeMillis(); ultimaHuella = huella()
        if (sonando() && !plano) postOnAnimation(tick)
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
            3 -> { p.style = Paint.Style.STROKE; for (n in 0..2) c.drawLine(s * .12f, s * (.22f + n * .28f), s * (if (n == 2) .55f else .88f), s * (.22f + n * .28f), p) }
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
    private val src = Rect()   // recorte al cuadrado (los videos son 16:9)
    var img: Bitmap? = null
        set(v) { field = v; invalidate() }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); r.set(0f, 0f, w, w)
        clip.reset(); clip.addRoundRect(r, 14 * dens, 14 * dens, Path.Direction.CW)
        c.save(); c.clipPath(clip)
        val b = img
        if (b != null) { val m = minOf(b.width, b.height); src.set((b.width - m) / 2, (b.height - m) / 2, (b.width + m) / 2, (b.height + m) / 2); c.drawBitmap(b, src, r, p) } else {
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
