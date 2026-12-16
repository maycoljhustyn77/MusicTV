package com.musictv.core

import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Servicio de reproducción (foregroundServiceType="mediaPlayback", ver AndroidManifest de app/).
 * Regla del contrato: SOLO corre mientras hay música cargada. Lo arranca el núcleo al cargar una canción
 * y lo cierra al soltar el reproductor por inactividad. Media3 arma solo la notificación y pasa el servicio
 * a primer plano cuando suena.
 * El reproductor es el de TvPlayer: aquí NUNCA se suelta, solo la sesión.
 */
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val s = MediaSession.Builder(this, TvPlayer.get(this).player).build()
        session = s
        // El servicio se arranca con startService (nadie se conecta como controller), así que la sesión se agrega a mano
        addSession(s)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    // Si el sistema saca la app de recientes: se pausa y el servicio se cierra
    @OptIn(UnstableApi::class)
    override fun onTaskRemoved(rootIntent: Intent?) {
        pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        session?.release()
        session = null
        super.onDestroy()
    }
}
