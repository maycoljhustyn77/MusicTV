package com.musictv.core

import android.app.ActivityManager
import android.content.Context
import com.musictv.core.api.MusicTvCore
import com.musictv.core.fake.FakeMusicTvCore
import com.musictv.core.impl.MusicTvCoreImpl

/**
 * Punto único para obtener el núcleo. La interfaz hace `CoreProvider.get(applicationContext)`.
 * Desde T1g (paso 1) devuelve el núcleo REAL (reproducción, cola, búsqueda). Letras, guardadas y emparejar siguen como
 * "NOT_READY" hasta los pasos 2 a 4. Para probar solo la pantalla con datos de ejemplo, poner USE_FAKE_CORE = true.
 */
object CoreProvider {
    /** true = núcleo falso (sin red ni audio), útil solo para ver la interfaz. */
    private const val USE_FAKE_CORE = false

    @Volatile
    private var instance: MusicTvCore? = null

    fun get(context: Context): MusicTvCore {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val core: MusicTvCore = if (USE_FAKE_CORE) FakeMusicTvCore(lowRam = am.isLowRamDevice)
            else MusicTvCoreImpl(context.applicationContext, lowRam = am.isLowRamDevice)
            instance = core
            return core
        }
    }
}
