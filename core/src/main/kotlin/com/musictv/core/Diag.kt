package com.musictv.core

import android.app.ActivityManager
import android.content.Context
import android.os.Debug

/**
 * Datos de memoria para la pantalla de diagnóstico (hito T1c: Maycol manda una foto con los números reales).
 * Todo en MB. `pss` es la cifra que cuenta Android para decir cuánto gasta la app (la del límite de ~280 MB).
 */
object Diag {
    fun memoryLine(context: Context): String {
        val mi = Debug.MemoryInfo()
        Debug.getMemoryInfo(mi)
        val rt = Runtime.getRuntime()
        val javaMb = (rt.totalMemory() - rt.freeMemory()) / MB
        val nativeMb = Debug.getNativeHeapAllocatedSize() / MB
        val pssMb = mi.totalPss / 1024
        val gfxMb = (mi.getMemoryStat("summary.graphics")?.toIntOrNull() ?: 0) / 1024
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val sys = ActivityManager.MemoryInfo()
        am.getMemoryInfo(sys)
        return "MEM app(PSS) ${pssMb} MB · java ${javaMb} · nativo ${nativeMb} · gráficos ${gfxMb} · libre del sistema ${sys.availMem / MB} de ${sys.totalMem / MB} MB" +
            if (sys.lowMemory) " · ¡SISTEMA CON POCA MEMORIA!" else ""
    }

    private const val MB = 1024L * 1024L
}
