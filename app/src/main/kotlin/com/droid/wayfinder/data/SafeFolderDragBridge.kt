// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ClipData
import android.content.ClipDescription
import android.os.PersistableBundle
import android.os.SystemClock
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Ephemeral in-process session describing an active cross-window Wayfinder file drag.
 *
 * Android strips [android.view.DragEvent.getLocalState] across independent `MULTIPLE_TASK`
 * Wayfinder windows. Carrying only a 128-bit random [sessionId] in `ClipDescription.extras` lets a
 * receiving Wayfinder window securely recover the source paths, copy modifier, and (when dragging
 * out of an unlocked Safe Folder window) authorization without exposing vault paths or bypassing
 * [com.droid.wayfinder.WayfinderFileProvider] protections for external apps.
 */
internal data class ActiveWayfinderFileDrag(
  val sessionId: String,
  val sourceWindowId: Int,
  val paths: List<String>,
  val initialCopyMode: Boolean,
  val authorizedSafeOut: Boolean,
  val expiresAtElapsedMs: Long,
)

/**
 * Process-wide registry pairing cross-window Wayfinder file drags (including drags out of an
 * unlocked Safe Folder window and drags into Safe Folder from another Wayfinder window).
 */
internal object WayfinderFileDragRegistry {
  const val WAYFINDER_DRAG_SESSION_EXTRA = "wayfinder:dragSession"
  const val DEFAULT_TTL_MS = 2 * 60_000L

  private val random = SecureRandom()
  private val sessions = ConcurrentHashMap<String, ActiveWayfinderFileDrag>()

  fun register(
    sourceWindowId: Int,
    paths: List<String>,
    initialCopyMode: Boolean,
    authorizedSafeOut: Boolean,
    ttlMs: Long = DEFAULT_TTL_MS,
    nowElapsedMs: Long = SystemClock.elapsedRealtime(),
  ): String {
    pruneExpired(nowElapsedMs)
    val bytes = ByteArray(16).also(random::nextBytes)
    val id =
      buildString(32) {
        for (b in bytes) append("%02x".format(b))
      }
    sessions[id] =
      ActiveWayfinderFileDrag(
        sessionId = id,
        sourceWindowId = sourceWindowId,
        paths = paths.toList(),
        initialCopyMode = initialCopyMode,
        authorizedSafeOut = authorizedSafeOut,
        expiresAtElapsedMs = nowElapsedMs + ttlMs.coerceAtLeast(1_000L),
      )
    return id
  }

  fun attachSessionId(clip: ClipData, sessionId: String) {
    val desc = clip.description ?: return
    val existing = desc.extras
    val updated = if (existing != null) PersistableBundle(existing) else PersistableBundle()
    updated.putString(WAYFINDER_DRAG_SESSION_EXTRA, sessionId)
    desc.extras = updated
  }

  fun extractSessionId(desc: ClipDescription?): String? = runCatching {
    desc?.extras?.getString(WAYFINDER_DRAG_SESSION_EXTRA)
  }
    .getOrNull()
    ?.takeIf { it.isNotBlank() }

  fun peek(
    sessionId: String?,
    receiverWindowId: Int,
    nowElapsedMs: Long = SystemClock.elapsedRealtime(),
  ): ActiveWayfinderFileDrag? {
    if (sessionId.isNullOrBlank()) return null
    pruneExpired(nowElapsedMs)
    val session = sessions[sessionId] ?: return null
    if (nowElapsedMs > session.expiresAtElapsedMs) {
      sessions.remove(sessionId, session)
      return null
    }
    if (session.sourceWindowId == receiverWindowId) return null
    return session
  }

  fun consume(
    sessionId: String?,
    receiverWindowId: Int,
    nowElapsedMs: Long = SystemClock.elapsedRealtime(),
  ): ActiveWayfinderFileDrag? {
    if (sessionId.isNullOrBlank()) return null
    pruneExpired(nowElapsedMs)
    val candidate = sessions[sessionId] ?: return null
    if (candidate.sourceWindowId == receiverWindowId) return null
    if (nowElapsedMs > candidate.expiresAtElapsedMs) {
      sessions.remove(sessionId, candidate)
      return null
    }
    return if (sessions.remove(sessionId, candidate)) candidate else null
  }

  fun revokeWindow(sourceWindowId: Int) {
    val it = sessions.entries.iterator()
    while (it.hasNext()) {
      if (it.next().value.sourceWindowId == sourceWindowId) {
        it.remove()
      }
    }
  }

  fun revokeSafeOutForWindow(sourceWindowId: Int) {
    val it = sessions.entries.iterator()
    while (it.hasNext()) {
      val v = it.next().value
      if (v.sourceWindowId == sourceWindowId && v.authorizedSafeOut) {
        it.remove()
      }
    }
  }

  fun revokeAllSafeOut() {
    val it = sessions.entries.iterator()
    while (it.hasNext()) {
      if (it.next().value.authorizedSafeOut) {
        it.remove()
      }
    }
  }

  internal fun clearForTesting() {
    sessions.clear()
  }

  private fun pruneExpired(nowElapsedMs: Long) {
    val it = sessions.entries.iterator()
    while (it.hasNext()) {
      if (nowElapsedMs > it.next().value.expiresAtElapsedMs) {
        it.remove()
      }
    }
  }
}
