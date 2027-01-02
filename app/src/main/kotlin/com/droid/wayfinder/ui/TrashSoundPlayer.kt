// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.annotation.VisibleForTesting
import com.droid.wayfinder.R
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Plays the system Files (`DocumentsUI`) trash sound effect (`R.raw.trash`) off the main thread
 * using a serialized single-slot [MediaPlayer] on `STREAM_MUSIC` ([AudioAttributes.USAGE_MEDIA],
 * matching AOSP `DocumentsUI`'s `TrashJob.playTrashSound()`).
 *
 * Playback respects:
 * - Speaker / media stream mute (`isStreamMute(STREAM_MUSIC)`) on all devices.
 * - Silent and vibrate [AudioManager.getRingerMode] on voice-capable phones whose ringer mode
 *   governs `STREAM_SYSTEM`, while remaining audible on Googlebooks, Android Desktops, and
 *   non-voice tablets where Android 17 `AudioService` sets `RINGER_MODE_SILENT` when notification
 *   chimes (`NOTIFICATION_SOUND_ENABLED`) are off without muting speaker/media output.
 * - Wayfinder's own "Play sound when moving to Trash" preference independent of Android's global
 *   screen-tap "Touch sounds" setting (`SOUND_EFFECTS_ENABLED`, which defaults to off on Pixel and
 *   Android Desktop devices).
 */
internal object TrashSoundEffects {
  @VisibleForTesting
  internal const val SETTING_MODE_RINGER_STREAMS_AFFECTED = "mode_ringer_streams_affected"

  private const val DEFAULT_RINGER_STREAMS_AFFECTED =
    (1 shl AudioManager.STREAM_RING) or
      (1 shl AudioManager.STREAM_NOTIFICATION) or
      (1 shl AudioManager.STREAM_SYSTEM)

  private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "wayfinder-trash-sound").apply { isDaemon = true }
  }

  @Volatile @VisibleForTesting internal var executorOverride: Executor? = null

  private val lock = Any()
  private var activePlayer: MediaPlayer? = null

  fun shouldPlay(context: Context): Boolean {
    val appCtx = context.applicationContext ?: context
    val audioManager =
      runCatching { appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
        ?: return true
    if (
      runCatching { audioManager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false) ||
        runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0 }
          .getOrDefault(false)
    ) {
      return false
    }
    if (
      audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL &&
        isRingerSilencingTrashSound(appCtx)
    ) {
      return false
    }
    return true
  }

  private fun isRingerSilencingTrashSound(appCtx: Context): Boolean {
    val pm = runCatching { appCtx.packageManager }.getOrNull()
    if (
      pm != null &&
        runCatching { pm.hasSystemFeature(PackageManager.FEATURE_PC) }.getOrDefault(false)
    ) {
      return false
    }
    val ringerStreamsAffected = runCatching {
      Settings.System.getInt(
        appCtx.contentResolver,
        SETTING_MODE_RINGER_STREAMS_AFFECTED,
        DEFAULT_RINGER_STREAMS_AFFECTED,
      )
    }
      .getOrDefault(DEFAULT_RINGER_STREAMS_AFFECTED)
    if ((ringerStreamsAffected and (1 shl AudioManager.STREAM_SYSTEM)) == 0) {
      return false
    }
    val telephony =
      runCatching { appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }
        .getOrNull() ?: return false
    @Suppress("DEPRECATION")
    return runCatching { telephony.isVoiceCapable }.getOrDefault(true)
  }

  fun playAsync(context: Context) {
    val appCtx = context.applicationContext ?: context
    (executorOverride ?: defaultExecutor).execute {
      playNow(appCtx)
    }
  }

  @VisibleForTesting
  internal fun playNow(
    context: Context,
    playerFactory: (Context, AudioAttributes) -> MediaPlayer? = { appCtx, attrs ->
      MediaPlayer.create(appCtx, R.raw.trash, attrs, AudioManager.AUDIO_SESSION_ID_GENERATE)
    },
  ): Boolean {
    val appCtx = context.applicationContext ?: context
    if (!shouldPlay(appCtx)) return false
    return runCatching {
        val attrs =
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val previous =
          synchronized(lock) {
            activePlayer.also { activePlayer = null }
          }
        previous?.let { old ->
          runCatching { old.stop() }
          runCatching { old.release() }
        }
        val player = playerFactory(appCtx, attrs) ?: return false
        synchronized(lock) {
          activePlayer = player
        }
        player.setOnCompletionListener { mp ->
          releaseIfCurrentAsync(mp)
        }
        player.setOnErrorListener { mp, _, _ ->
          releaseIfCurrentAsync(mp)
          true
        }
        try {
          player.start()
        } catch (t: Throwable) {
          if (claimIfCurrent(player)) {
            runCatching { player.release() }
          }
          throw t
        }
        true
      }
      .getOrDefault(false)
  }

  @VisibleForTesting
  internal fun hasActivePlayerForTest(): Boolean = synchronized(lock) { activePlayer != null }

  private fun claimIfCurrent(mp: MediaPlayer): Boolean =
    synchronized(lock) {
      if (activePlayer === mp) {
        activePlayer = null
        true
      } else {
        false
      }
    }

  private fun releaseIfCurrentAsync(mp: MediaPlayer) {
    if (!claimIfCurrent(mp)) return
    val executor = executorOverride ?: defaultExecutor
    try {
      executor.execute {
        runCatching { mp.release() }
      }
    } catch (_: Throwable) {
      runCatching { mp.release() }
    }
  }
}

internal fun playSystemTrashSound(context: Context) {
  TrashSoundEffects.playAsync(context)
}
