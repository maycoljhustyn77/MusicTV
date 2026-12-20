package com.musictv.core

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy

/**
 * Dueño único del reproductor (ExoPlayer, SOLO audio) de MusicTV. Se toca solo desde el hilo principal.
 * Está pensado para una tele de 1 GB: buffers chicos, sin video, sin carátula.
 * PlaybackService usa este mismo reproductor para la MediaSession (nunca lo suelta él, solo la sesión).
 */
class TvPlayer private constructor(appContext: Context) {

    interface Listener {
        /** Algo cambió (reproduciendo, buffering, posición por salto, etc.): el núcleo vuelve a publicar el estado. */
        fun onChanged()

        /** Terminó la canción. */
        fun onEnded()

        /**
         * El audio actual falló. `networkDown` = no hay conexión (probar otro formato no sirve).
         * `message` = texto corto para el log.
         */
        fun onError(networkDown: Boolean, message: String)
    }

    @Volatile
    var listener: Listener? = null

    val player: ExoPlayer = ExoPlayer.Builder(appContext)
        .setLooper(Looper.getMainLooper())
        .setLoadControl(
            DefaultLoadControl.Builder()
                // mínimo 15 s, máximo 30 s guardados; empieza a sonar con 1,5 s; tras un corte espera 3 s
                .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
                // tope duro de memoria del buffer (audio de ~130 kbps: 30 s son ~0,5 MB; esto es solo un seguro)
                .setTargetBufferBytes(3 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        )
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true // maneja el foco de audio (pausa si otra app toma el sonido)
        )
        .setHandleAudioBecomingNoisy(true)
        // Con la pantalla apagada el CPU y el wifi no se duermen mientras suena
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()

    init {
        // Solo audio: nada de video ni subtítulos (menos memoria y menos trabajo)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        // Seek exacto: importa para marcar la letra palabra por palabra
        player.setSeekParameters(SeekParameters.EXACT)
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                listener?.onChanged()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                listener?.onChanged()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) listener?.onEnded()
                listener?.onChanged()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                listener?.onChanged()
            }

            override fun onPlayerError(error: PlaybackException) {
                val down = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                // Para diagnosticar: si YouTube contestó con un código HTTP (403, 404, 410...) se agrega al texto
                var http = -1
                var c: Throwable? = error
                var hops = 0
                while (c != null && hops++ < 8) {
                    if (c is HttpDataSource.InvalidResponseCodeException) { http = c.responseCode; break }
                    c = c.cause
                }
                listener?.onError(down, if (http > 0) "${error.errorCodeName} HTTP $http" else error.errorCodeName)
            }
        })
    }

    /** Carga un stream directo de YouTube y empieza (o deja en pausa si `play` es false) desde `startMs`. */
    fun load(url: String, userAgent: String, title: String, artist: String, startMs: Long, play: Boolean) {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
        // 2 reintentos por archivo (por defecto son 3): con un 403 pasa antes al siguiente formato
        val md = MediaMetadata.Builder().setTitle(title)
        if (artist.isNotBlank()) md.setArtist(artist)
        val item = MediaItem.Builder().setUri(Uri.parse(url)).setMediaMetadata(md.build()).build()
        val source = ProgressiveMediaSource.Factory(http)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(2))
            .createMediaSource(item)
        player.setMediaSource(source, startMs.coerceAtLeast(0L))
        player.playWhenReady = play
        player.prepare()
    }

    /** Carga un archivo guardado en la tele (sin internet) y empieza (o deja en pausa) desde `startMs`. */
    fun loadFile(file: java.io.File, title: String, artist: String, startMs: Long, play: Boolean) {
        val md = MediaMetadata.Builder().setTitle(title)
        if (artist.isNotBlank()) md.setArtist(artist)
        val item = MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaMetadata(md.build()).build()
        player.setMediaItem(item, startMs.coerceAtLeast(0L))
        player.playWhenReady = play
        player.prepare()
    }

    /** Detiene y vacía el audio actual (el reproductor sigue vivo, sin buffers). */
    fun stopAndClear() {
        player.stop()
        player.clearMediaItems()
    }

    val hasMedia: Boolean get() = player.mediaItemCount > 0

    val isReady: Boolean get() = hasMedia && player.playbackState == Player.STATE_READY

    val isBuffering: Boolean get() = hasMedia && player.playbackState == Player.STATE_BUFFERING

    val isEnded: Boolean get() = hasMedia && player.playbackState == Player.STATE_ENDED

    val playWhenReady: Boolean get() = player.playWhenReady

    val isPlaying: Boolean get() = player.isPlaying

    fun positionMs(): Long = player.currentPosition.coerceAtLeast(0L)

    /** 0 si todavía no se sabe. */
    fun durationMs(): Long {
        val d = player.duration
        return if (d == C.TIME_UNSET || d < 0) 0L else d
    }

    fun play() {
        if (isEnded) player.seekToDefaultPosition()
        if (player.playbackState == Player.STATE_IDLE && hasMedia) player.prepare()
        player.play()
    }

    fun pause() {
        player.pause()
    }

    fun seekMs(ms: Long) {
        player.seekTo(ms.coerceAtLeast(0L))
    }

    fun setVolume(percent: Int) {
        player.volume = percent.coerceIn(0, 100) / 100f
    }

    /** Suelta todo (buffers y códec). Un `get()` después crea uno nuevo. Llamar con el servicio ya cerrado. */
    fun release() {
        listener = null
        player.release()
        synchronized(Companion) { if (instance === this) instance = null }
    }

    companion object {
        @Volatile
        private var instance: TvPlayer? = null

        /** Llamar siempre desde el hilo principal. Crea el reproductor si no existe. */
        fun get(context: Context): TvPlayer {
            return instance ?: synchronized(this) {
                instance ?: TvPlayer(context.applicationContext).also { instance = it }
            }
        }

        /** El reproductor si existe, sin crearlo. */
        fun peek(): TvPlayer? = instance
    }
}
