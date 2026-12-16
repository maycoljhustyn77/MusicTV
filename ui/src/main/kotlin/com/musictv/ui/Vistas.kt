package com.musictv.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.View
import com.musictv.core.api.LyricsState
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
        animate().translationXBy(ancho * .2f).translationYBy(ancho * .093f).setDuration(900)
            .withEndAction { alpha = 0f; empezar() }
    }
}

/** Letra a la izquierda, varias líneas (como YouTube Music). Medidas y renglones: UNA vez por línea (preparar). */
class Letra(c: Context, private val posicion: () -> Double, private val sonando: () -> Boolean) : View(c) {
    var datos = LyricsState()
        set(v) { field = v; plano = v.plain.lines(); clave = -2; invalidate() }
    private var plano: List<String> = emptyList()
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.LEFT }
    private val fondo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#100C30") }
    private val linea = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dens; color = Color.parseColor("#3A2F8F") }
    private val marco = RectF()
    private val colores = intArrayOf(Color.parseColor("#4B4380"), Color.parseColor("#6D65A0"), 0, Color.parseColor("#8A82B8"), Color.parseColor("#6D65A0"), Color.parseColor("#4B4380"))
    private val factor = floatArrayOf(.58f, .65f, 1f, .65f, .58f, .52f)
    private val tx = Array(6) { "" }
    private val tam = FloatArray(6)
    private var clave = -2
    private var anchos = FloatArray(0); private var ini = IntArray(0); private var anchoFila = FloatArray(0)
    private var g = 0f; private var margen = 0f; private var altoAct = 0f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { clave = -2 }

    private fun ajustar(s: String, t: Float): Float {
        p.textSize = t
        val m = p.measureText(s); val ok = width - 2 * margen
        return if (m > ok) t * ok / m else t
    }

    private fun preparar(i: Int, modoPlano: Boolean) {
        clave = i; g = height * .082f; margen = width * .05f
        val l = datos.lines
        for (k in 0..5) { val j = i - 2 + k; tx[k] = if (modoPlano) plano.getOrElse(j) { "" } else (l.getOrNull(j)?.text ?: "") }
        val w = if (modoPlano) null else l.getOrNull(i)?.words
        val porPalabra = datos.level == "word" && w != null
        for (k in 0..5) tam[k] = if (k == 2 && porPalabra) g else ajustar(tx[k], g * factor[k])
        if (porPalabra) {
            p.textSize = g
            anchos = FloatArray(w!!.size) { p.measureText(w[it].text) }
            val starts = ArrayList<Int>(); starts.add(0)
            var x = 0f; val ok = width - 2 * margen
            for (k in w.indices) { if (x + anchos[k] > ok && x > 0) { starts.add(k); x = 0f }; x += anchos[k] }
            starts.add(w.size); ini = starts.toIntArray()
            anchoFila = FloatArray(ini.size - 1) { r -> var s = 0f; for (k in ini[r] until ini[r + 1]) s += anchos[k]; s }
            altoAct = (ini.size - 1) * g * 1.2f
        } else { ini = IntArray(0); altoAct = g * 1.2f }
    }

    private fun lin(c: Canvas, k: Int, y: Float) {
        if (tx[k].isEmpty() || y < 0 || y > height) return
        p.textSize = tam[k]; p.color = colores[k]; c.drawText(tx[k], margen, y, p)
    }

    override fun onDraw(c: Canvas) {
        marco.set(1f, 1f, width - 1f, height - 1f)
        c.drawRoundRect(marco, 14 * dens, 14 * dens, fondo); c.drawRoundRect(marco, 14 * dens, 14 * dens, linea)
        val t = posicion(); val d = datos
        var rapido = false
        if (d.level == "loading" || d.level == "none" || (d.level != "plain" && d.lines.isEmpty())) {
            p.textSize = height * .06f; p.color = Color.LTGRAY
            c.drawText(if (d.level == "loading") "Buscando letra…" else "Sin letra", width * .05f, height * .5f, p)
        } else {
            val modoPlano = d.level == "plain"
            val i = if (modoPlano) (t / 4).toInt().coerceIn(0, maxOf(0, plano.size - 1)) else d.lines.indexOfLast { it.t <= t }
            if (i != clave || g == 0f) preparar(i, modoPlano)
            val yc = height * .42f - altoAct / 2
            val y1 = yc - g * .25f
            lin(c, 0, y1 - g * .95f); lin(c, 1, y1)
            val y3 = yc + altoAct + g * .7f
            lin(c, 3, y3); lin(c, 4, y3 + g * .9f); lin(c, 5, y3 + g * 1.75f)
            if (ini.isEmpty()) {
                if (tx[2].isNotEmpty()) { p.textSize = tam[2]; p.color = if (modoPlano) Color.WHITE else AMARILLO; c.drawText(tx[2], margen, yc + g * .95f, p) }
            } else {
                rapido = true
                val w = d.lines[i].words!!
                p.textSize = g
                for (r in 0 until ini.size - 1) {
                    var px = margen; val y = yc + g * .95f + r * g * 1.2f
                    for (k in ini[r] until ini[r + 1]) {
                        val a = anchos[k]
                        p.color = Color.WHITE; c.drawText(w[k].text, px, y, p)
                        val parte = ((t - w[k].t) / maxOf(w[k].d, .05)).coerceIn(0.0, 1.0).toFloat()
                        if (parte > 0f) { c.save(); c.clipRect(px, y - g, px + a * parte, y + g * .4f); p.color = AMARILLO; c.drawText(w[k].text, px, y, p); c.restore() }
                        px += a
                    }
                }
            }
        }
        if (sonando()) postInvalidateDelayed(if (rapido) 40 else 250)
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
/** Barra de tiempo fina, redonda y con un puntito. */
class BarraT(c: Context) : View(c) {
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    var frac = 0f
        set(v) { if (v != field) { field = v; invalidate() } }
    override fun onDraw(c: Canvas) {
        val y = height / 2f; val h = 3 * dens; val w = width.toFloat()
        p.color = Color.parseColor("#2A226C"); r.set(0f, y - h, w, y + h); c.drawRoundRect(r, h, h, p)
        p.color = AMARILLO; r.set(0f, y - h, w * frac, y + h); c.drawRoundRect(r, h, h, p)
        p.color = Color.WHITE; c.drawCircle((w * frac).coerceIn(7 * dens, w - 7 * dens), y, 7 * dens, p)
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
