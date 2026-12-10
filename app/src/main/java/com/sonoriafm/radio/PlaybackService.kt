package com.sonoriafm.radio

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionResult
import org.json.JSONObject
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Servicio de música de SONORIA FM. Es lo que Android Auto, la pantalla de bloqueo, los
 * auriculares y los asistentes de voz utilizan. Reproduce la emisión en directo: pide a la web
 * (función radioNow) qué canción toca ahora y cuáles vienen después, y se mantiene sincronizado
 * con el reloj para sonar a la vez que la web.
 */
class PlaybackService : MediaLibraryService() {

    private var session: MediaLibrarySession? = null
    private lateinit var player: ExoPlayer
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    @Volatile private var clockOffset = 0L // hora del servidor - hora del móvil
    private var pausedAt = 0L
    private var lastTransition = 0L
    private var appending = false
    private var resyncing = false
    private var cutMediaId: String? = null
    private var commandsForLive = true
    private val likedIds = HashSet<String>()
    @Volatile private var favItems: List<MediaItem> = emptyList()
    @Volatile private var topItems: List<MediaItem> = emptyList()
    private val sleepRunnable = Runnable { player.pause() }

    private fun serverNow() = System.currentTimeMillis() + clockOffset

    // ---- Ciclo de vida -------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.addListener(playerListener)
        session = MediaLibrarySession.Builder(this, player, LibraryCallback()).build()
        main.postDelayed(syncCheck, SYNC_EVERY_MS)
        loadLikedIds()
        updateLikeButton()
    }

    // ---- Votos ("me gusta") desde Android Auto: con la sesión del móvil o sin cuenta -----------

    private fun token(): String? =
        getSharedPreferences("sonoria", Context.MODE_PRIVATE).getString("token", null)

    private fun currentTrackId(): String? =
        player.currentMediaItem?.mediaId?.removePrefix(FAV_PREFIX)?.removePrefix(TOP_PREFIX)?.substringBefore("@")?.takeIf { it != LIVE_ID && it != ROOT_ID && !it.startsWith("cuna-") }

    private fun loadLikedIds() {
        io.execute {
            try {
                val (code, text) = RadioApi.likes(this, JSONObject().put("action", "status"))
                if (code in 200..299) {
                    val arr = JSONObject(text).optJSONArray("likedIds")
                    main.post {
                        likedIds.clear()
                        if (arr != null) for (i in 0 until arr.length()) likedIds.add(arr.getString(i))
                        updateLikeButton()
                    }
                }
            } catch (e: Exception) {
                // Sin conexión: se vuelve a intentar al abrir la app.
            }
        }
    }

    /** El corazón se muestra siempre (salvo en las cuñas). No hace falta cuenta para votar. */
    private fun updateLikeButton() {
        val s = session ?: return
        val id = currentTrackId()
        if (player.currentMediaItem?.mediaId?.startsWith("cuna-") == true) {
            s.setCustomLayout(ImmutableList.of())
            return
        }
        val liked = id != null && likedIds.contains(id)
        val button = CommandButton.Builder(
            if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        )
            // Cada estado es una acción distinta: algunas pantallas de coche no redibujan el
            // corazón si solo cambia el icono de la misma acción.
            .setDisplayName(if (liked) "Ya te gusta" else "Me gusta")
            .setSessionCommand(SessionCommand(if (liked) CMD_LIKED else CMD_LIKE, Bundle.EMPTY))
            .build()
        s.setCustomLayout(ImmutableList.of(button))
    }

    private fun likeCurrent() {
        val id = currentTrackId() ?: return
        if (likedIds.contains(id)) return
        // El corazón se rellena al tocarlo, sin esperar al servidor; si el voto falla, se vacía.
        likedIds.add(id)
        updateLikeButton()
        io.execute {
            try {
                val (code, _) = RadioApi.likes(this, JSONObject().put("trackId", id))
                main.post {
                    if (code in 200..299) {
                        likedIds.add(id)
                        updateLikeButton()
                    } else {
                        likedIds.remove(id)
                        updateLikeButton()
                        toast(
                            if (code == 429) "Hoy se ha llegado al tope de votos sin cuenta. Prueba mañana."
                            else "No se ha podido contar el voto"
                        )
                    }
                }
            } catch (e: Exception) {
                main.post {
                    likedIds.remove(id)
                    updateLikeButton()
                    toast("Sin conexión: el voto no se ha contado")
                }
            }
        }
    }

    private fun toast(text: String) =
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        session?.let {
            it.player.release()
            it.release()
        }
        session = null
        io.shutdown()
        super.onDestroy()
    }

    // ---- Construcción de elementos -----------------------------------------------------------

    private fun toMediaItem(t: ScheduledTrack, next: ScheduledTrack? = null): MediaItem =
        MediaItem.Builder()
            .setMediaId(t.mediaId)
            .setUri(t.audioUrl)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(t.title)
                    .setArtist(t.artist)
                    .setAlbumTitle(if (next != null) "Después: ${next.title} · ${next.artist}" else "SONORIA FM")
                    .setArtworkUri(Uri.parse(if (t.coverUrl.isEmpty()) RadioApi.DEFAULT_COVER else t.coverUrl))
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build()
            )
            .build()

    /** Segundos que ya lleva sonando la primera canción de la lista, según el reloj. */
    private fun startOffsetMs(first: ScheduledTrack): Long {
        var off = serverNow() - first.startsAt
        if (off < 0) off = 0
        val max = first.durationSec * 1000 - 1500
        if (first.durationSec > 0 && off > max) off = if (max > 0) max else 0
        return off
    }

    private fun rootItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(ROOT_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("SONORIA FM")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()

    /** Descarga la lista de favoritas (necesita la sesión iniciada en la app). */
    private fun fetchFavorites(): List<MediaItem> {
        if (token() == null) return emptyList()
        val (code, text) = RadioApi.likes(this, JSONObject().put("action", "list"))
        if (code !in 200..299) return emptyList()
        val arr = JSONObject(text).optJSONArray("tracks") ?: return emptyList()
        val out = ArrayList<MediaItem>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val cover = o.optString("cover_url", "")
            out.add(
                MediaItem.Builder()
                    .setMediaId(FAV_PREFIX + o.getString("id"))
                    .setUri(o.getString("audio_url"))
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(o.optString("title", ""))
                            .setArtist(o.optString("artist", ""))
                            .setAlbumTitle("Favoritos")
                            .setArtworkUri(Uri.parse(if (cover.isEmpty()) RadioApi.DEFAULT_COVER else cover))
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .build()
                    )
                    .build()
            )
        }
        return out
    }

    /** Descarga el TOP 10 (es público: no hace falta iniciar sesión). */
    private fun fetchTop(): List<MediaItem> {
        val arr = RadioApi.topTen()
        val out = ArrayList<MediaItem>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val audio = if (o.isNull("audio_url")) "" else o.optString("audio_url", "")
            if (audio.isEmpty()) continue
            val cover = if (o.isNull("cover_url")) "" else o.optString("cover_url", "")
            val position = out.size + 1
            out.add(
                MediaItem.Builder()
                    .setMediaId(TOP_PREFIX + o.getString("id"))
                    .setUri(audio)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("$position. ${o.optString("title", "")}")
                            .setArtist(o.optString("artist", ""))
                            .setAlbumTitle("TOP 10")
                            .setArtworkUri(Uri.parse(if (cover.isEmpty()) RadioApi.DEFAULT_COVER else cover))
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .build()
                    )
                    .build()
            )
        }
        return out
    }

    private fun topFolder(): MediaItem =
        MediaItem.Builder()
            .setMediaId(TOP_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("TOP 10")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()

    private fun favFolder(): MediaItem =
        MediaItem.Builder()
            .setMediaId(FAV_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Favoritos")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()

    private fun liveFolder(): MediaItem =
        MediaItem.Builder()
            .setMediaId(LIVE_FOLDER_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Radio online 24 h")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()

    private fun liveItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(LIVE_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("SONORIA FM en directo")
                    .setArtist("Radio online 24 h")
                    .setArtworkUri(Uri.parse(RadioApi.DEFAULT_COVER))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .build()
            )
            .build()

    // ---- Botones permitidos: el directo no se salta; TOP 10 y Favoritos sí ---------------------

    private fun sessionCommands(): SessionCommands =
        MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
            .buildUpon()
            .add(SessionCommand(CMD_LIKE, Bundle.EMPTY))
            .add(SessionCommand(CMD_LIKED, Bundle.EMPTY))
            .add(SessionCommand(CMD_SLEEP, Bundle.EMPTY))
            .build()

    /** Nunca se adelanta ni atrasa dentro de una canción. Cambiar de canción, solo fuera del directo. */
    private fun playerCommandsFor(live: Boolean): Player.Commands {
        val commands = Player.Commands.Builder()
            .addAllCommands()
            .removeAll(
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD
            )
        if (live) {
            commands.removeAll(
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM
            )
        }
        return commands.build()
    }

    /** Al pasar del directo a una lista (o al revés) se avisa a Android Auto, al móvil y a la notificación. */
    private fun updatePlayerCommands() {
        val s = session ?: return
        val live = isLive()
        if (live == commandsForLive) return
        commandsForLive = live
        for (controller in s.connectedControllers) {
            s.setAvailableCommands(controller, sessionCommands(), playerCommandsFor(live))
        }
    }

    // ---- Lo que ven y piden Android Auto y los controladores ----------------------------------

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommandsFor(isLive()))
                .setAvailableSessionCommands(sessionCommands())
                .build()
        }

        // Al abrir la app en Android Auto, la radio suena directamente (sin tener que buscar
        // "en directo" entre las pestañas).
        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            val pkg = controller.packageName
            loadLikedIds()
            main.post { updateLikeButton() }
            val fromCar = pkg.contains("gearhead") || pkg.contains("projection") || pkg.contains("android.car") || pkg.contains("gms.car")
            if (fromCar && !player.isPlaying && !resyncing && player.mediaItemCount == 0) {
                main.post { resync() }
            }
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == CMD_LIKE) {
                likeCurrent()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            // Ya votada: no hay nada que hacer (un voto por canción y semana).
            if (customCommand.customAction == CMD_LIKED) {
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == CMD_SLEEP) {
                val minutes = args.getInt("min", 0)
                main.removeCallbacks(sleepRunnable)
                if (minutes > 0) main.postDelayed(sleepRunnable, minutes * 60_000L)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(rootItem(), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            if (parentId == FAV_ID) {
                val result = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                io.execute {
                    try {
                        val list = fetchFavorites()
                        favItems = list
                        result.set(LibraryResult.ofItemList(ImmutableList.copyOf(list), params))
                    } catch (e: Exception) {
                        result.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                    }
                }
                return result
            }
            if (parentId == TOP_ID) {
                val result = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                io.execute {
                    try {
                        val list = fetchTop()
                        topItems = list
                        result.set(LibraryResult.ofItemList(ImmutableList.copyOf(list), params))
                    } catch (e: Exception) {
                        result.set(LibraryResult.ofItemList(ImmutableList.of(), params))
                    }
                }
                return result
            }
            if (parentId == LIVE_FOLDER_ID) {
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.of(liveItem()), params))
            }
            // Pestañas: la radio en directo, el TOP 10 y Favoritos (si hay sesión iniciada).
            val items = ImmutableList.builder<MediaItem>().add(liveFolder()).add(topFolder())
            if (token() != null) items.add(favFolder())
            return Futures.immediateFuture(LibraryResult.ofItemList(items.build(), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(
                LibraryResult.ofItem(
                    when (mediaId) {
                        LIVE_FOLDER_ID -> liveFolder()
                        TOP_ID -> topFolder()
                        FAV_ID -> favFolder()
                        else -> liveItem()
                    },
                    null
                )
            )

        // Cualquier petición de reproducir (tocar "SONORIA FM en directo", "Ok Google, pon SONORIA FM",
        // botón de play del móvil...) se convierte en: conectar con la emisión en directo.
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            val first = mediaItems.firstOrNull()?.mediaId
            // Favoritas y TOP 10 son listas a la carta: suena la elegida y siguen las demás.
            if (first != null && (first.startsWith(FAV_PREFIX) || first.startsWith(TOP_PREFIX))) {
                val isTop = first.startsWith(TOP_PREFIX)
                io.execute {
                    try {
                        var list = if (isTop) topItems else favItems
                        if (list.none { it.mediaId == first }) {
                            list = if (isTop) fetchTop().also { topItems = it } else fetchFavorites().also { favItems = it }
                        }
                        val idx = list.indexOfFirst { it.mediaId == first }.coerceAtLeast(0)
                        if (list.isEmpty()) result.setException(IllegalStateException("lista vacía"))
                        else result.set(MediaSession.MediaItemsWithStartPosition(list, idx, 0L))
                    } catch (e: Exception) {
                        result.setException(e)
                    }
                }
                return result
            }
            io.execute {
                try {
                    val s = RadioApi.fetch()
                    clockOffset = s.clockOffsetMs
                    val items = s.tracks.mapIndexed { i, t -> toMediaItem(t, s.tracks.getOrNull(i + 1)) }
                    result.set(
                        MediaSession.MediaItemsWithStartPosition(items, 0, startOffsetMs(s.tracks[0]))
                    )
                } catch (e: Exception) {
                    result.setException(e)
                }
            }
            return result
        }
    }

    // ---- Sincronización con la emisión -------------------------------------------------------

    private val playerListener = object : Player.Listener {

        override fun onPlaybackStateChanged(playbackState: Int) {
            updateLikeButton()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            lastTransition = System.currentTimeMillis()
            updatePlayerCommands()
            updateLikeButton()
            scheduleCut()
            trimPlayed()
            maybeAppend()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) {
                pausedAt = System.currentTimeMillis()
            } else {
                // En una radio, al volver de una pausa larga no se continúa donde se dejó:
                // se vuelve al directo.
                if (pausedAt > 0 && System.currentTimeMillis() - pausedAt > RESUME_LIVE_AFTER_MS && isLive()) {
                    resync()
                }
                pausedAt = 0
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!isLive()) {
                if (player.hasNextMediaItem()) { player.seekToNextMediaItem(); player.prepare(); player.play() }
                return
            }
            // Una canción no carga: se salta a la siguiente; si no hay, se vuelve a conectar.
            if (player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            } else {
                resync()
            }
        }
    }

    private fun isLive(): Boolean {
        val id = player.currentMediaItem?.mediaId ?: return true
        return !id.startsWith(FAV_PREFIX) && !id.startsWith(TOP_PREFIX)
    }

    /** Vuelve a pedir la emisión y se coloca exactamente donde toca ahora. */
    private fun resync() {
        if (resyncing) return
        resyncing = true
        io.execute {
            try {
                val s = RadioApi.fetch()
                clockOffset = s.clockOffsetMs
                val items = s.tracks.mapIndexed { i, t -> toMediaItem(t, s.tracks.getOrNull(i + 1)) }
                val pos = startOffsetMs(s.tracks[0])
                main.post {
                    player.setMediaItems(items, 0, pos)
                    player.prepare()
                    player.play()
                    resyncing = false
                }
            } catch (e: Exception) {
                resyncing = false
            }
        }
    }

    /** Cada 30 s comprueba que lo que suena coincide con el reloj de la emisión. */
    private val syncCheck = object : Runnable {
        override fun run() {
            checkSync()
            main.postDelayed(this, SYNC_EVERY_MS)
        }
    }

    private fun checkSync() {
        if (!player.playWhenReady) return
        val cur = player.currentMediaItem ?: return
        if (System.currentTimeMillis() - lastTransition < GRACE_AFTER_TRANSITION_MS) return
        val parsed = RadioApi.parseId(cur.mediaId) ?: return
        val expected = serverNow() - parsed.startsAt
        if (abs(player.currentPosition - expected) > MAX_DRIFT_MS) resync()
    }

    /**
     * Si la franja horaria siguiente corta esta canción antes de que acabe su audio, a la hora
     * del cambio se salta a la siguiente (que ya está en la lista, empezando en ese instante).
     */
    private val cutRunnable = Runnable {
        val id = cutMediaId ?: return@Runnable
        val cur = player.currentMediaItem
        if (cur != null && cur.mediaId == id && player.playWhenReady && player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
        }
    }

    private fun scheduleCut() {
        main.removeCallbacks(cutRunnable)
        cutMediaId = null
        val cur = player.currentMediaItem ?: return
        val parsed = RadioApi.parseId(cur.mediaId) ?: return
        if (!parsed.clipped) return
        val delay = parsed.endsAt - serverNow()
        if (delay < 0 || delay > 8L * 3600 * 1000) return
        cutMediaId = cur.mediaId
        main.postDelayed(cutRunnable, delay)
    }

    /** Quita de la lista las canciones ya sonadas para que no crezca sin fin. */
    private fun trimPlayed() {
        val idx = player.currentMediaItemIndex
        if (isLive() && idx > 3) player.removeMediaItems(0, idx - 2)
    }

    /** Cuando quedan pocas canciones por sonar, añade las siguientes de la emisión. */
    private fun maybeAppend() {
        val count = player.mediaItemCount
        if (count == 0 || appending) return
        if (player.currentMediaItemIndex < count - 3) return
        val lastItem = player.getMediaItemAt(count - 1)
        val last = RadioApi.parseId(lastItem.mediaId) ?: return
        appending = true
        io.execute {
            try {
                val s = RadioApi.fetch(12, last.endsAt + 500)
                clockOffset = s.clockOffsetMs
                val newItems = s.tracks
                    .filter { it.startsAt >= last.endsAt - 1000 }
                    .let { l -> l.mapIndexed { i, t -> toMediaItem(t, l.getOrNull(i + 1)) } }
                main.post {
                    val n = player.mediaItemCount
                    if (n > 0 && player.getMediaItemAt(n - 1).mediaId == lastItem.mediaId && newItems.isNotEmpty()) {
                        player.addMediaItems(newItems)
                    }
                    appending = false
                }
            } catch (e: Exception) {
                main.post { appending = false }
            }
        }
    }

    companion object {
        private const val ROOT_ID = "root"
        const val LIVE_ID = "live"
        private const val FAV_ID = "favs"
        private const val LIVE_FOLDER_ID = "livefolder"
        private const val TOP_ID = "top"
        const val FAV_PREFIX = "fav:"
        const val TOP_PREFIX = "top:"
        private const val CMD_LIKE = "com.sonoriafm.radio.LIKE"
        private const val CMD_LIKED = "com.sonoriafm.radio.LIKED"
        const val CMD_SLEEP = "com.sonoriafm.radio.SLEEP"
        private const val SYNC_EVERY_MS = 30_000L
        private const val GRACE_AFTER_TRANSITION_MS = 25_000L
        private const val MAX_DRIFT_MS = 25_000L
        private const val RESUME_LIVE_AFTER_MS = 15_000L
    }
}
