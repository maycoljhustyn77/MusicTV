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

/** Letra: línea anterior, actual (coloreada por palabra) y siguiente, sobre un panel opaco.
 *  Los renglones y las medidas se calculan UNA vez por línea (en preparar), no en onDraw. */
class Letra(c: Context, private val posicion: () -> Double, private val sonando: () -> Boolean) : View(c) {
    var datos = LyricsState()
        set(v) { field = v; plano = v.plain.lines(); clave = -2; invalidate() }
    private var plano: List<String> = emptyList()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val panel = Paint().apply { color = Color.parseColor("#100C30") }
    // caché de la línea actual
    private var clave = -2
    private var tPrev = 0f; private var tAct = 0f; private var tNext = 0f
    private var textoPrev = ""; private var textoAct = ""; private var textoNext = ""
    private var anchos = FloatArray(0)
    private var ini = IntArray(0)          // ini[k] = primera palabra del renglón k; ini[n] = total
    private var anchoFila = FloatArray(0)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { clave = -2 }

    private fun ajustar(s: String, t: Float): Float {
        p.textSize = t
        val m = p.measureText(s)
        return if (m > width * .94f) t * width * .94f / m else t
    }

    private fun preparar(i: Int, modoPlano: Boolean) {
        clave = i
        val g = height * .16f
        val l = datos.lines
        if (modoPlano) {
            textoPrev = plano.getOrElse(i - 1) { "" }; textoAct = plano.getOrElse(i) { "" }; textoNext = plano.getOrElse(i + 1) { "" }
        } else {
            textoPrev = l.getOrNull(i - 1)?.text ?: ""; textoAct = l.getOrNull(i)?.text ?: ""; textoNext = l.getOrNull(i + 1)?.text ?: ""
        }
        tPrev = ajustar(textoPrev, g * .55f); tNext = ajustar(textoNext, g * .6f); tAct = ajustar(textoAct, if (modoPlano) g * .7f else g)
        val w = if (modoPlano) null else l.getOrNull(i)?.words
        if (datos.level == "word" && w != null) {
            p.textSize = g
            anchos = FloatArray(w.size) { p.measureText(w[it].text) }
            val starts = ArrayList<Int>(); starts.add(0)
            var x = 0f
            for (k in w.indices) {
                if (x + anchos[k] > width * .94f && x > 0) { starts.add(k); x = 0f }
                x += anchos[k]
            }
            starts.add(w.size)
            ini = starts.toIntArray()
            anchoFila = FloatArray(ini.size - 1) { r -> var s = 0f; for (k in ini[r] until ini[r + 1]) s += anchos[k]; s }
        } else ini = IntArray(0)
    }

    override fun onDraw(c: Canvas) {
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), panel)
        val g = height * .16f
        val t = posicion()
        val d = datos
        var rapido = false
        if (d.level == "loading") fijo(c, "Buscando letra…", g * .7f, Color.WHITE)
        else if (d.level == "none" || (d.level != "plain" && d.lines.isEmpty())) fijo(c, "Sin letra", g * .7f, Color.LTGRAY)
        else {
            val modoPlano = d.level == "plain"
            val i = if (modoPlano) (t / 4).toInt().coerceIn(0, maxOf(0, plano.size - 1)) else d.lines.indexOfLast { it.t <= t }
            if (i != clave || width == 0) preparar(i, modoPlano)
            if (modoPlano) {
                dibuja(c, textoPrev, tPrev, .22f, Color.GRAY); dibuja(c, textoAct, tAct, .5f, Color.WHITE); dibuja(c, textoNext, tNext, .78f, Color.LTGRAY)
            } else {
                dibuja(c, textoPrev, tPrev, .14f, Color.GRAY); dibuja(c, textoNext, tNext, .9f, Color.LTGRAY)
                if (ini.isEmpty()) dibuja(c, textoAct, tAct, .48f, AMARILLO)
                else {
                    rapido = true
                    val w = d.lines[i].words!!
                    p.textSize = g; p.textAlign = Paint.Align.LEFT
                    val n = ini.size - 1
                    for (r in 0 until n) {
                        var px = (width - anchoFila[r]) / 2
                        val y = height * .5f + (r - (n - 1) / 2f) * g * 1.15f
                        for (k in ini[r] until ini[r + 1]) {
                            val a = anchos[k]
                            p.color = Color.WHITE; c.drawText(w[k].text, px, y, p)
                            val parte = ((t - w[k].t) / maxOf(w[k].d, .05)).coerceIn(0.0, 1.0).toFloat()
                            if (parte > 0f) {
                                c.save(); c.clipRect(px, y - g, px + a * parte, y + g * .4f)
                                p.color = AMARILLO; c.drawText(w[k].text, px, y, p); c.restore()
                            }
                            px += a
                        }
                    }
                }
            }
        }
        if (sonando()) postInvalidateDelayed(if (rapido) 40 else 250)
    }
    private fun dibuja(c: Canvas, s: String, tam: Float, alto: Float, color: Int) {
        p.textSize = tam; p.color = color; p.textAlign = Paint.Align.CENTER
        c.drawText(s, width / 2f, height * alto + tam * .35f, p)
    }
    private fun fijo(c: Canvas, s: String, tam: Float, color: Int) = dibuja(c, s, tam, .5f, color)
}
val AMARILLO = Color.parseColor("#FFD54A")
