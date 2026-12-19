package com.musictv.core.pair

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/**
 * Anuncia la tele en la red (`_musictv._tcp`, nombre `MusicTV-xxxx`, texto `v=1`) para que el celular la encuentre sin
 * escribir la IP. Si falla (algunos routers/teles no dejan) no pasa nada: el celular puede escribir la IP a mano.
 */
class NsdAnnouncer(context: Context) {

    private val nsd: NsdManager? = try {
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    } catch (e: Exception) {
        null
    }
    private var listener: NsdManager.RegistrationListener? = null

    @Synchronized
    fun register(name: String, port: Int) {
        val m = nsd ?: return
        unregister()
        try {
            val info = NsdServiceInfo()
            info.serviceName = name
            info.serviceType = "_musictv._tcp."
            info.port = port
            info.setAttribute("v", "1")
            val l = object : NsdManager.RegistrationListener {
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD: no se pudo anunciar ($errorCode)")
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            }
            listener = l
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            listener = null
            Log.w(TAG, "NSD: falló al registrar (${e.javaClass.simpleName})")
        }
    }

    @Synchronized
    fun unregister() {
        val l = listener ?: return
        listener = null
        try {
            nsd?.unregisterService(l)
        } catch (e: Exception) {
            // ya estaba desregistrado
        }
    }

    private companion object {
        const val TAG = "MusicTV"
    }
}
