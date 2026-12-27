// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.annotation.VisibleForTesting
import com.droid.wayfinder.R
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Plays the system Files (`DocumentsUI`) trash sound effect (`R.raw.trash`) off the main thread
 * using a serialized single-slot [MediaPlayer], respecting the device's ringer mode
 * (`RINGER_MODE_NORMAL`) while letting Wayfinder's own "Play sound when moving to Trash" preference
 * control playback independent of Android's global screen-tap "Touch sounds" setting
 * (`SOUND_EFFECTS_ENABLED`, which defaults to off on Pixel and Android Desktop devices).
 */
internal object TrashSoundEffects {
  private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "wayfinder-trash-sound").apply { isDaemon = true }
  }

  @Volatile @VisibleForTesting internal var executorOverride: Executor? = null

  private val lock = Any()
  private var activePlayer: MediaPlayer? = null

  fun shouldPlay(context: Context): Boolean {
    val appCtx = context.applicationContext ?: context
    val audioManager = runCatching {
      appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
      .getOrNull()
    if (audioManager != null && audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
      return false
    }
    return true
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
      MediaPlayer.create(appCtx, R.raw.trash, attrs, 0)
    },
  ): Boolean {
    val appCtx = context.applicationContext ?: context
    if (!shouldPlay(appCtx)) return false
    return runCatching {
        val attrs =
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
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
