// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.provider.Settings
import com.droid.wayfinder.R
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Plays the system Files (`DocumentsUI`) trash sound effect (`R.raw.trash`) off the main thread using a
 * single-stream [SoundPool], respecting the device's ringer mode (`RINGER_MODE_NORMAL`) and the user's
 * system sound-effects preference ([Settings.System.SOUND_EFFECTS_ENABLED]).
 */
internal object TrashSoundEffects {
    private val soundExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wayfinder-trash-sound").apply { isDaemon = true }
    }

    private var soundPool: SoundPool? = null
    private var trashSoundId: Int = 0
    private var soundLoaded: Boolean = false
    private var playOnLoad: Boolean = false

    fun shouldPlay(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val audioManager = runCatching { appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
        if (audioManager != null && audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
            return false
        }
        val systemSoundsEnabled = runCatching {
            Settings.System.getInt(appCtx.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) != 0
        }.getOrDefault(true)
        return systemSoundsEnabled
    }

    fun playAsync(context: Context) {
        val appCtx = context.applicationContext ?: context
        soundExecutor.execute {
            runCatching {
                if (!shouldPlay(appCtx)) return@execute
                val pool = soundPool ?: createPool().also { created ->
                    soundPool = created
                    playOnLoad = true
                    trashSoundId = created.load(appCtx, R.raw.trash, 1)
                }
                if (soundLoaded && trashSoundId != 0) {
                    pool.play(trashSoundId, 1f, 1f, 1, 0, 1f)
                } else {
                    playOnLoad = true
                }
            }
        }
    }

    private fun createPool(): SoundPool {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        return SoundPool.Builder()
            .setMaxStreams(1)
            .setAudioAttributes(attrs)
            .build()
            .apply {
                setOnLoadCompleteListener { pool, sampleId, status ->
                    if (status == 0 && sampleId == trashSoundId) {
                        soundLoaded = true
                        if (playOnLoad) {
                            playOnLoad = false
                            runCatching { pool.play(sampleId, 1f, 1f, 1, 0, 1f) }
                        }
                    } else {
                        playOnLoad = false
                    }
                }
            }
    }
}

internal fun playSystemTrashSound(context: Context) {
    TrashSoundEffects.playAsync(context)
}
