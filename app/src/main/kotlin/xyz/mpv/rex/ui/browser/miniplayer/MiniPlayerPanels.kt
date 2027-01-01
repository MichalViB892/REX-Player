package xyz.mpv.rex.ui.browser.miniplayer

import xyz.mpv.rex.ui.browser.dialogs.DeleteConfirmationDialog
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import xyz.mpv.rex.R
import xyz.mpv.rex.preferences.PlayerPreferences
import xyz.mpv.rex.ui.browser.sheets.PlayerMediaInfoSheet
import xyz.mpv.rex.ui.player.HeadlessPlaybackController
import xyz.mpv.rex.ui.player.controls.components.sheets.PlaylistItem
import xyz.mpv.rex.ui.player.controls.components.sheets.PlaylistSheet
import xyz.mpv.rex.ui.player.controls.components.sheets.SleepTimerSheet

internal enum class MiniPlayerPanel { Speed, SleepTimer, Playlist, MediaInfo, Delete }

/** Hosts the video player's sheets on top of the audio player page. */
@Composable
internal fun MiniPlayerPanelHost(
  panel: MiniPlayerPanel,
  state: MiniPlayerState,
  stateManager: MiniPlayerStateManager,
  onDismissRequest: () -> Unit,
) {
  val controller = koinInject<HeadlessPlaybackController>()
  val context = LocalContext.current.applicationContext

  when (panel) {
    MiniPlayerPanel.Speed -> MiniPlayerSpeedSheet(stateManager, onDismissRequest)

    MiniPlayerPanel.SleepTimer -> {
      val remaining by stateManager.sleepTimeRemaining.collectAsState()
      SleepTimerSheet(
        remainingTime = remaining,
        onStartTimer = { seconds ->
          stateManager.startSleepTimer(seconds) {
            Toast.makeText(context, R.string.toast_sleep_timer_ended, Toast.LENGTH_SHORT).show()
          }
        },
        onDismissRequest = onDismissRequest,
      )
    }

    MiniPlayerPanel.Playlist -> MiniPlayerPlaylistSheet(controller, state, onDismissRequest)

    MiniPlayerPanel.MediaInfo -> {
      val uri = controller.activeUris.getOrNull(controller.activeIndex).takeIf { controller.isSessionActive }
        ?: state.videoPath?.let(Uri::parse)
      if (uri != null) {
        PlayerMediaInfoSheet(uri = uri, onDismiss = onDismissRequest)
      } else {
        LaunchedEffect(Unit) { onDismissRequest() }
      }
    }

    MiniPlayerPanel.Delete -> {
      // Captured once: the queue may advance while the dialog is open.
      val uri = remember { controller.activeUris.getOrNull(controller.activeIndex) }
      val name = remember { state.title }
      if (uri != null) {
        DeleteConfirmationDialog(
          isOpen = true,
          onDismiss = onDismissRequest,
          onConfirm = {
            stateManager.deleteTrack(context, uri) {
              Toast.makeText(context, R.string.mini_player_delete_failed, Toast.LENGTH_SHORT).show()
            }
          },
          itemTypePluralRes = R.plurals.item_type_file_plural,
          itemCount = 1,
          itemNames = listOf(name),
        )
      } else {
        LaunchedEffect(Unit) { onDismissRequest() }
      }
    }
  }
}

@Composable
private fun MiniPlayerPlaylistSheet(
  controller: HeadlessPlaybackController,
  state: MiniPlayerState,
  onDismissRequest: () -> Unit,
) {
  val context = LocalContext.current
  val preferences = koinInject<PlayerPreferences>()
  val titles = remember { mutableStateMapOf<Uri, String>() }
  // The controller's queue is not observable, so edits bump this to recompose.
  var revision by remember { mutableIntStateOf(0) }

  LaunchedEffect(Unit) {
    controller.activeUris.forEach { uri ->
      val name = withContext(Dispatchers.IO) {
        runCatching {
          context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
          }
        }.getOrNull()
      }
      if (name != null) titles[uri] = name
    }
  }

  // Reading these makes the list refresh on edits and on track changes.
  revision
  state.videoPath
  val items = controller.activeUris.mapIndexed { index, uri ->
    PlaylistItem(
      uri = uri,
      title = titles[uri] ?: controller.deriveTitle(uri),
      index = index,
      isPlaying = index == controller.activeIndex,
      path = uri.toString(),
      isAudio = true,
    )
  }

  PlaylistSheet(
    playlist = items.toImmutableList(),
    onDismissRequest = onDismissRequest,
    onItemClick = {
      controller.playItem(it.index)
      revision++
    },
    onReorderItem = { from, to ->
      controller.moveItem(from, to)
      revision++
    },
    onRemoveItems = {
      controller.removeItems(it)
      revision++
    },
    playerPreferences = preferences,
  )
}
