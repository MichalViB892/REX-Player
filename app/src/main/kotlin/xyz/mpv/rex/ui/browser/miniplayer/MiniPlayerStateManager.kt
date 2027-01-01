package xyz.mpv.rex.ui.browser.miniplayer

import xyz.mpv.rex.utils.permission.PermissionUtils.StorageOps
import xyz.mpv.rex.repository.MediaFileRepository
import xyz.mpv.rex.domain.media.model.Video
import xyz.mpv.rex.database.repository.VideoMetadataCacheRepository
import kotlinx.coroutines.withContext
import java.io.File
import android.provider.MediaStore
import android.net.Uri
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import xyz.mpv.rex.ui.player.PlayerActivity
import xyz.mpv.rex.ui.player.MediaPlaybackService
import xyz.mpv.rex.ui.player.HeadlessPlaybackController
import xyz.mpv.rex.ui.player.RepeatMode
import xyz.mpv.rex.preferences.PlayerPreferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import `is`.xyz.mpv.MPVLib

data class MiniPlayerState(
  val isPlaybackActive: Boolean = false,
  val title: String = "",
  val artist: String = "",
  val currentPositionMs: Long = 0L,
  val durationMs: Long = 0L,
  val isPaused: Boolean = false,
  val thumbnail: Bitmap? = null,
  val videoPath: String? = null,
  val hasNext: Boolean = false,
  val hasPrevious: Boolean = false,
  val nextTitle: String? = null,
  val prevTitle: String? = null,
  val nextThumbnail: Bitmap? = null,
  val prevThumbnail: Bitmap? = null,
  val shuffleEnabled: Boolean = false,
  val repeatMode: RepeatMode = RepeatMode.OFF,
)

/**
 * Central state manager for the Mini Player component.
 * Coordinates real-time state between MediaPlaybackService, PlayerActivity, and MainScreen.
 */
class MiniPlayerStateManager : KoinComponent {
  private val playerPreferences: PlayerPreferences by inject()
  private val headlessPlaybackController: HeadlessPlaybackController by inject()
  private val metadataCache: VideoMetadataCacheRepository by inject()

  private val _state = MutableStateFlow(MiniPlayerState())
  val state: StateFlow<MiniPlayerState> = _state.asStateFlow()

  private val _speed = MutableStateFlow(1f)
  val speed: StateFlow<Float> = _speed.asStateFlow()

  /** mpv owns the speed (the full player can change it too), so re-read it from there. */
  fun refreshSpeed() {
    runCatching { MPVLib.getPropertyDouble("speed") }.getOrNull()?.let { _speed.value = it.toFloat() }
  }

  fun setSpeed(speed: Float) {
    val rounded = Math.round(speed * 100) / 100f
    runCatching { MPVLib.setPropertyFloat("speed", rounded) }
    _speed.value = rounded
  }

  private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var timerJob: Job? = null
  private val _sleepTimeRemaining = MutableStateFlow(0)
  val sleepTimeRemaining: StateFlow<Int> = _sleepTimeRemaining.asStateFlow()

  /** Pauses playback after [seconds]; 0 cancels. */
  fun startSleepTimer(seconds: Int, onEnded: () -> Unit = {}) {
    timerJob?.cancel()
    _sleepTimeRemaining.value = seconds
    if (seconds < 1) return
    timerJob = timerScope.launch {
      for (time in seconds downTo 0) {
        _sleepTimeRemaining.value = time
        delay(1000)
      }
      runCatching { MPVLib.setPropertyBoolean("pause", true) }
      _state.update { it.copy(isPaused = true) }
      onEnded()
    }
  }

  /**
   * Permanently deletes a queued file, then moves on to the next one (or closes the player).
   * Runs here, not in the UI, so it survives the dialog leaving the screen.
   */
  fun deleteTrack(context: Context, uri: Uri, onFailed: () -> Unit) {
    val appContext = context.applicationContext
    timerScope.launch {
      val video = withContext(Dispatchers.IO) { describeForDeletion(appContext, uri) }
      val deleted = video != null && StorageOps.deleteVideos(appContext, listOf(video)).first > 0
      if (!deleted) {
        onFailed()
        return@launch
      }
      runCatching { metadataCache.invalidateVideos(listOf(video!!.path)) }
      MediaFileRepository.clearCache()

      val index = headlessPlaybackController.activeUris.indexOf(uri)
      if (index < 0) return@launch
      if (headlessPlaybackController.activeUris.size > 1) {
        headlessPlaybackController.removeItems(listOf(index))
      } else {
        closeMiniPlayer(appContext)
      }
    }
  }

  /** The storage helpers work on [Video]; only path, uri and name matter for deleting. */
  private fun describeForDeletion(context: Context, uri: Uri): Video? {
    val path = when (uri.scheme) {
      "file" -> uri.path
      "content" -> runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
          if (it.moveToFirst()) it.getString(0) else null
        }
      }.getOrNull()
      else -> null
    } ?: return null
    val name = File(path).name
    return Video(
      id = 0L, title = name, displayName = name, path = path, uri = uri,
      duration = 0L, durationFormatted = "", size = 0L, sizeFormatted = "",
      dateModified = 0L, dateAdded = 0L, mimeType = "", bucketId = "",
      bucketDisplayName = "", width = 0, height = 0, fps = 0f, resolution = "",
    )
  }

  @Volatile
  var onNextHandler: (() -> Unit)? = null

  @Volatile
  var onPreviousHandler: (() -> Unit)? = null

  init {
    runCatching {
      val initShuffle = playerPreferences.shuffleEnabled.get()
      val initRepeat = playerPreferences.repeatMode.get()
      _state.update {
        it.copy(
          shuffleEnabled = initShuffle,
          repeatMode = initRepeat,
        )
      }
    }
  }

  fun updateState(
    isPlaybackActive: Boolean = _state.value.isPlaybackActive,
    title: String = _state.value.title,
    artist: String = _state.value.artist,
    currentPositionMs: Long = _state.value.currentPositionMs,
    durationMs: Long = _state.value.durationMs,
    isPaused: Boolean = _state.value.isPaused,
    thumbnail: Bitmap? = _state.value.thumbnail,
    videoPath: String? = _state.value.videoPath,
    hasNext: Boolean = _state.value.hasNext,
    hasPrevious: Boolean = _state.value.hasPrevious,
    nextTitle: String? = _state.value.nextTitle,
    prevTitle: String? = _state.value.prevTitle,
    nextThumbnail: Bitmap? = _state.value.nextThumbnail,
    prevThumbnail: Bitmap? = _state.value.prevThumbnail,
    shuffleEnabled: Boolean = _state.value.shuffleEnabled,
    repeatMode: RepeatMode = _state.value.repeatMode,
  ) {
    _state.update {
      it.copy(
        isPlaybackActive = isPlaybackActive,
        title = title,
        artist = artist,
        currentPositionMs = currentPositionMs,
        durationMs = durationMs,
        isPaused = isPaused,
        thumbnail = thumbnail,
        videoPath = videoPath,
        hasNext = hasNext,
        hasPrevious = hasPrevious,
        nextTitle = nextTitle,
        prevTitle = prevTitle,
        nextThumbnail = nextThumbnail,
        prevThumbnail = prevThumbnail,
        shuffleEnabled = shuffleEnabled,
        repeatMode = repeatMode,
      )
    }
  }

  fun togglePlayPause() {
    val newPaused = !_state.value.isPaused
    runCatching {
      MPVLib.setPropertyBoolean("pause", newPaused)
    }
    _state.update { it.copy(isPaused = newPaused) }
  }

  fun toggleShuffle() {
    val newShuffle = !_state.value.shuffleEnabled
    runCatching {
      playerPreferences.shuffleEnabled.set(newShuffle)
    }
    _state.update { it.copy(shuffleEnabled = newShuffle) }
    if (headlessPlaybackController.isSessionActive) {
      headlessPlaybackController.onShuffleToggled(newShuffle)
    }
  }

  fun cycleRepeatMode() {
    val nextMode = when (_state.value.repeatMode) {
      RepeatMode.OFF -> RepeatMode.ONE
      RepeatMode.ONE -> RepeatMode.ALL
      RepeatMode.ALL -> RepeatMode.OFF
    }
    runCatching {
      playerPreferences.repeatMode.set(nextMode)
      when (nextMode) {
        RepeatMode.OFF, RepeatMode.ALL -> {
          MPVLib.setPropertyString("loop-playlist", "no")
          MPVLib.setPropertyString("loop-file", "no")
        }
        RepeatMode.ONE -> {
          MPVLib.setPropertyString("loop-playlist", "no")
          MPVLib.setPropertyString("loop-file", "inf")
        }
      }
    }
    _state.update { it.copy(repeatMode = nextMode) }
    if (headlessPlaybackController.isSessionActive) {
      headlessPlaybackController.onRepeatModeChanged(nextMode)
    }
  }

  fun seekTo(positionMs: Long) {
    runCatching {
      MPVLib.setPropertyDouble("time-pos", positionMs / 1000.0)
    }
    _state.update { it.copy(currentPositionMs = positionMs) }
  }

  fun playNext() {
    val currentNextThumb = _state.value.nextThumbnail
    val currentNextTitle = _state.value.nextTitle
    if (!currentNextTitle.isNullOrBlank()) {
      MediaPlaybackService.thumbnail = currentNextThumb
      _state.update {
        it.copy(
          title = currentNextTitle,
          thumbnail = currentNextThumb,
          nextThumbnail = null,
          prevThumbnail = null,
        )
      }
    }
    val handler = onNextHandler
    if (handler != null) {
      handler.invoke()
    } else {
      runCatching {
        MPVLib.command("playlist-next")
      }
    }
  }

  fun playPrevious() {
    val currentPrevThumb = _state.value.prevThumbnail
    val currentPrevTitle = _state.value.prevTitle
    if (!currentPrevTitle.isNullOrBlank()) {
      MediaPlaybackService.thumbnail = currentPrevThumb
      _state.update {
        it.copy(
          title = currentPrevTitle,
          thumbnail = currentPrevThumb,
          nextThumbnail = null,
          prevThumbnail = null,
        )
      }
    }
    val handler = onPreviousHandler
    if (handler != null) {
      handler.invoke()
    } else {
      runCatching {
        MPVLib.command("playlist-prev")
      }
    }
  }

  @Volatile
  var savedPlayerIntent: Intent? = null

  @Volatile
  var onCloseHandler: (() -> Unit)? = null

  fun closeMiniPlayer(context: Context) {
    startSleepTimer(0)
    onCloseHandler?.invoke()
    runCatching {
      context.stopService(Intent(context, MediaPlaybackService::class.java))
    }
    clearState()
  }

  fun clearState() {
    savedPlayerIntent = null
    _state.update { it.copy(isPlaybackActive = false) }
  }

  fun openPlayer(context: Context) {
    val intent = Intent(context, PlayerActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
      // Direct mini player mode: hand the live headless MPV session over to PlayerActivity
      // instead of starting a fresh playback (which would double-create MPV).
      if (headlessPlaybackController.isSessionActive) {
        putExtra("attach_existing_session", true)
        putParcelableArrayListExtra("playlist", ArrayList(headlessPlaybackController.activeUris))
        putExtra("playlist_index", headlessPlaybackController.activeIndex)
        putExtra("title", headlessPlaybackController.activeTitle)
      }
    }
    context.startActivity(
      intent,
      ActivityOptions.makeCustomAnimation(context, android.R.anim.fade_in, 0).toBundle()
    )
  }
}

