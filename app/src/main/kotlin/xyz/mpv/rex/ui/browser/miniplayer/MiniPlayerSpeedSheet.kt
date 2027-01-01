package xyz.mpv.rex.ui.browser.miniplayer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import org.koin.compose.koinInject
import xyz.mpv.rex.preferences.PlayerPreferences
import xyz.mpv.rex.preferences.preference.collectAsState
import xyz.mpv.rex.ui.player.controls.components.sheets.PlaybackSpeedSheet
import kotlin.math.abs
import androidx.compose.runtime.collectAsState
import xyz.mpv.rex.preferences.preference.deleteAndGet

/** The video player's speed sheet, wired to the mini player's live mpv session. */
@Composable
internal fun MiniPlayerSpeedSheet(
  stateManager: MiniPlayerStateManager,
  onDismissRequest: () -> Unit,
) {
  val preferences = koinInject<PlayerPreferences>()
  val speed by stateManager.speed.collectAsState()
  val presets by preferences.speedPresets.collectAsState()
  val cyclePresets by preferences.speedCyclePresets.collectAsState()

  fun String.matches(target: Float) = toFloatOrNull()?.let { abs(it - target) < 0.01f } == true
  fun format(value: Float) = (Math.round(value * 100) / 100f).toString()

  PlaybackSpeedSheet(
    speed = speed,
    speedPresets = presets.mapNotNull { it.toFloatOrNull() }.sorted(),
    speedCyclePresets = cyclePresets.mapNotNull { it.toFloatOrNull() }.sorted(),
    onSpeedChange = stateManager::setSpeed,
    onMakeDefault = { preferences.defaultSpeed.set(it) },
    onResetDefault = { stateManager.setSpeed(preferences.defaultSpeed.deleteAndGet()) },
    onAddSpeedPreset = { target ->
      val current = preferences.speedPresets.get()
      if (current.none { it.matches(target) }) preferences.speedPresets.set(current + format(target))
      val cycle = preferences.speedCyclePresets.get()
      if (cycle.none { it.matches(target) }) preferences.speedCyclePresets.set(cycle + format(target))
    },
    onRemoveSpeedPreset = { target ->
      preferences.speedPresets.set(preferences.speedPresets.get().filterNot { it.matches(target) }.toSet())
      preferences.speedCyclePresets.set(preferences.speedCyclePresets.get().filterNot { it.matches(target) }.toSet())
    },
    onToggleSpeedCyclePreset = { target ->
      val cycle = preferences.speedCyclePresets.get()
      if (cycle.none { it.matches(target) }) {
        preferences.speedCyclePresets.set(cycle + format(target))
      } else if (cycle.size > 1) {
        preferences.speedCyclePresets.set(cycle.filterNot { it.matches(target) }.toSet())
      }
    },
    onResetPresets = {
      preferences.speedPresets.delete()
      preferences.speedCyclePresets.delete()
    },
    onDismissRequest = onDismissRequest,
  )
}
