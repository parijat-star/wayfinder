// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.droid.wayfinder.R

/**
 * Plays the system Files (`DocumentsUI`) trash sound effect (`R.raw.trash`) with sonification audio
 * attributes and automatically releases the underlying [MediaPlayer] on completion or error.
 */
internal fun playSystemTrashSound(context: Context) {
    runCatching {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val player = MediaPlayer.create(context.applicationContext ?: context, R.raw.trash, attrs, 0) ?: return
        player.setOnCompletionListener { mp -> runCatching { mp.release() } }
        player.setOnErrorListener { mp, _, _ ->
            runCatching { mp.release() }
            true
        }
        player.start()
    }
}
