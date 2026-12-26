// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import com.droid.wayfinder.MainActivity
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val MIME_WAYFINDER_TAB = "application/vnd.com.droid.wayfinder.tab"
const val EXTRA_TEAR_SESSION_ID = "com.droid.wayfinder.extra.TEAR_SESSION_ID"
const val EXTRA_TEAR_LAUNCH_SECRET = "com.droid.wayfinder.extra.TEAR_LAUNCH_SECRET"
const val TAB_TRANSFER_SESSION_TTL_MS = 15_000L
const val UNCLAIMED_TEAR_TIMEOUT_MS = 6_000L

/** Connected logical display eligible to host an independent Wayfinder window. */
data class DisplayTarget(
    val displayId: Int,
    val name: String,
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val isDefault: Boolean = displayId == Display.DEFAULT_DISPLAY,
)

/** Target freeform window bounds in the target display's pixel coordinate space. */
data class LaunchGeometry(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun toAndroidRect(): Rect = Rect(left, top, right, bottom)
}

/**
 * Full immutable snapshot of a tab being torn off or merged into another window so back/forward history,
 * view mode, sort order, search state, and selection survive seamlessly across windows and displays.
 */
data class TransferredTab(
    val path: String,
    val back: List<String> = emptyList(),
    val forward: List<String> = emptyList(),
    val entries: List<FileEntry> = emptyList(),
    val selection: Set<String> = emptySet(),
    val anchor: String? = null,
    val focused: String? = null,
    val viewMode: ViewMode = ViewMode.Details,
    val sortKey: SortKey = SortKey.Name,
    val sortAsc: Boolean = true,
    val query: String = "",
    val searchResults: List<FileEntry>? = null,
    val wasSearching: Boolean = false,
    val searchFilter: SearchFilter = SearchFilter(),
    val recentsFilter: RecentsFilter = RecentsFilter(),
    val recentsNowMs: Long = 0L,
    val external: Boolean = false,
    /** True when moving the last tab out of the primary window so the receiving window takes over tab persistence. */
    val promoteTargetToPrimary: Boolean = false,
)

/** Summary of a live Wayfinder window registered in [TabTransferRegistry]. */
data class WindowSummary(
    val windowId: Int,
    val displayId: Int,
    val title: String,
    val tabCount: Int,
    val isPicker: Boolean,
    val isPrimaryWindow: Boolean,
    val lastFocusedSeq: Long,
)

/** Pure Chrome-style tab strip drag, slot-swap, tear-threshold, auto-scroll, and display-bounds math. */
object TabStripDragMath {

    /**
     * Computes the clamped physical left coordinate (`[0, (tabCount - 1) * tabWidthPx]`) of the dragged tab
     * inside the strip content row so the tab tracks the pointer 1:1 without overlapping the `+` button.
     */
    fun clampedDraggedLeftPx(
        pointerContentX: Float,
        grabOffsetPx: Float,
        tabWidthPx: Float,
        tabCount: Int,
    ): Float {
        if (tabCount <= 1 || !tabWidthPx.isFinite() || tabWidthPx <= 0f) return 0f
        val safePointer = if (pointerContentX.isFinite()) pointerContentX else 0f
        val safeGrab = if (grabOffsetPx.isFinite()) grabOffsetPx.coerceIn(0f, tabWidthPx) else 0f
        val maxLeft = ((tabCount - 1).toFloat() * tabWidthPx).takeIf { it.isFinite() && it >= 0f } ?: return 0f
        val raw = safePointer - safeGrab
        if (!raw.isFinite()) return 0f
        return raw.coerceIn(0f, maxLeft)
    }

    /** Physical left X of logical tab [index] inside a [tabCount]-item strip of uniform [tabWidthPx]. */
    fun slotLeftPx(
        index: Int,
        tabWidthPx: Float,
        tabCount: Int,
        isRtl: Boolean,
    ): Float {
        if (tabCount <= 0 || !tabWidthPx.isFinite() || tabWidthPx <= 0f) return 0f
        val clamped = index.coerceIn(0, tabCount - 1)
        val visualSlot = if (isRtl) (tabCount - 1 - clamped) else clamped
        return (visualSlot * tabWidthPx).takeIf { it.isFinite() } ?: 0f
    }

    /**
     * Physical `graphicsLayer.translationX` for the dragged tab at logical [slotIndex].
     * Because `slotLeftPx(newSlot) + translation(newSlot) == clampedLeftPx`, swapping indices produces zero visual jump.
     */
    fun draggedTabTranslationPx(
        clampedLeftPx: Float,
        slotIndex: Int,
        tabWidthPx: Float,
        tabCount: Int,
        isRtl: Boolean,
    ): Float {
        if (!clampedLeftPx.isFinite()) return 0f
        val diff = clampedLeftPx - slotLeftPx(slotIndex, tabWidthPx, tabCount, isRtl)
        return if (diff.isFinite()) diff else 0f
    }

    /**
     * Target logical index (`0..<tabCount`) for an in-strip reorder with directional [hysteresisFraction]
     * (`> 0.5f`) so hovering on a midpoint boundary never oscillates between adjacent slots.
     */
    fun targetReorderIndex(
        clampedLeftPx: Float,
        tabWidthPx: Float,
        tabCount: Int,
        currentIndex: Int,
        isRtl: Boolean,
        hysteresisFraction: Float = 0.54f,
    ): Int {
        if (tabCount <= 1 || !tabWidthPx.isFinite() || tabWidthPx <= 0f || !clampedLeftPx.isFinite()) return 0
        val cur = currentIndex.coerceIn(0, tabCount - 1)
        val curVisual = if (isRtl) (tabCount - 1 - cur) else cur
        val maxVisual = (tabCount - 1).toFloat()
        val rawVisual = (clampedLeftPx / tabWidthPx).let { if (it.isFinite()) it.coerceIn(0f, maxVisual) else curVisual.toFloat() }
        val h = if (hysteresisFraction.isFinite()) hysteresisFraction.coerceIn(0.5f, 0.9f) else 0.54f
        val margin = 1f - h
        val nextVisual = when {
            rawVisual > curVisual -> floor((rawVisual + margin).toDouble()).toInt()
            rawVisual < curVisual -> ceil((rawVisual - margin).toDouble()).toInt()
            else -> curVisual
        }.coerceIn(0, tabCount - 1)
        return if (isRtl) (tabCount - 1 - nextVisual) else nextVisual
    }

    /**
     * Computes the insertion slot (`0..visibleTabCount`) when hovering a detached tab over a window's tab strip.
     *
     * In [isRtl], rendering a live preview tab inside a right-aligned strip expands the content `Row` leftward by
     * one tab width; passing [renderedContentWidthPx] (or [hasPreviewSlot]) keeps the RTL strip's right-edge origin
     * invariant so the preview never jumps by one slot after appearing.
     */
    fun mergeInsertionIndex(
        pointerContentX: Float,
        tabWidthPx: Float,
        visibleTabCount: Int,
        isRtl: Boolean,
        hasPreviewSlot: Boolean = false,
        renderedContentWidthPx: Float = Float.NaN,
    ): Int {
        if (visibleTabCount <= 0 || !tabWidthPx.isFinite() || tabWidthPx <= 0f || !pointerContentX.isFinite()) return 0
        val fallbackSlots = if (isRtl && hasPreviewSlot) visibleTabCount + 1 else visibleTabCount
        val totalW = if (renderedContentWidthPx.isFinite() && renderedContentWidthPx > 0f) {
            renderedContentWidthPx
        } else {
            fallbackSlots * tabWidthPx
        }
        if (!totalW.isFinite() || totalW <= 0f) return 0
        val effectiveX = if (isRtl) (totalW - pointerContentX) else pointerContentX
        val raw = (effectiveX / tabWidthPx) + 0.5f
        if (!raw.isFinite()) return 0
        return floor(raw.toDouble()).toInt().coerceIn(0, visibleTabCount)
    }

    /**
     * True when the pointer has pulled outside the magnetic tab-strip zone and should detach into window tear/merge mode.
     */
    fun shouldDetachFromStrip(
        pointerStripX: Float,
        pointerStripY: Float,
        stripViewportWidthPx: Float,
        stripHeightPx: Float,
        verticalSlopPx: Float,
        horizontalSlopPx: Float,
    ): Boolean {
        if (!pointerStripX.isFinite() || !pointerStripY.isFinite()) return false
        val vSlop = if (verticalSlopPx.isFinite()) verticalSlopPx.coerceAtLeast(8f) else 32f
        val hSlop = if (horizontalSlopPx.isFinite()) horizontalSlopPx.coerceAtLeast(16f) else 56f
        val w = if (stripViewportWidthPx.isFinite()) stripViewportWidthPx.coerceAtLeast(0f) else 0f
        val h = if (stripHeightPx.isFinite()) stripHeightPx.coerceAtLeast(0f) else 0f
        if (pointerStripY < -vSlop || pointerStripY > h + vSlop) return true
        if (pointerStripX < -hSlop || pointerStripX > w + hSlop) return true
        return false
    }

    /**
     * Policy guard determining whether a tab in a window can detach from its strip:
     *  - Picker windows (`GET_CONTENT` / `OPEN_DOCUMENT` / `CREATE_DOCUMENT`) never tear tabs out.
     *  - Multi-tab windows and dual-pane windows (which retain their second pane) can always tear out.
     *  - Single-tab windows with active background file operations never drain their last tab (preserving `viewModelScope`).
     *  - Single-tab windows can detach ONLY when another Wayfinder window exists (to merge) or another display is connected.
     */
    fun canTearTabOut(
        tabCount: Int,
        isPickerWindow: Boolean,
        hasActiveFileOps: Boolean,
        otherWindowCount: Int,
        connectedDisplayCount: Int,
        hasDualPaneSecondary: Boolean = false,
    ): Boolean {
        if (isPickerWindow || tabCount <= 0) return false
        if (tabCount > 1 || hasDualPaneSecondary) return true
        if (hasActiveFileOps) return false
        return otherWindowCount > 0 || connectedDisplayCount > 1
    }

    /** Smooth quadratic edge auto-scroll velocity (px/sec) for overflowing horizontal tab strips. */
    fun autoScrollSpeedPxPerSec(
        pointerViewportX: Float,
        viewportWidthPx: Float,
        edgeZonePx: Float,
        maxSpeedPxPerSec: Float,
    ): Float {
        if (!pointerViewportX.isFinite() || !viewportWidthPx.isFinite() || !edgeZonePx.isFinite() || !maxSpeedPxPerSec.isFinite()) {
            return 0f
        }
        if (viewportWidthPx <= 0f || edgeZonePx <= 0f || maxSpeedPxPerSec <= 0f) return 0f
        val zone = edgeZonePx.coerceAtMost(viewportWidthPx / 2f)
        if (zone <= 0f) return 0f
        return when {
            pointerViewportX < zone -> {
                val t = ((zone - pointerViewportX) / zone).coerceIn(0f, 1f)
                -(t * t * maxSpeedPxPerSec)
            }
            pointerViewportX > viewportWidthPx - zone -> {
                val t = ((pointerViewportX - (viewportWidthPx - zone)) / zone).coerceIn(0f, 1f)
                t * t * maxSpeedPxPerSec
            }
            else -> 0f
        }.let { if (it.isFinite()) it else 0f }
    }

    /**
     * Computes DPI-scaled freeform launch bounds in the target display's own pixel space, clamped inside
     * [marginDp] of the display edges. Returns `null` on compact displays smaller than minimum freeform dimensions.
     */
    fun computeLaunchGeometry(
        dropX: Int?,
        dropY: Int?,
        displayWidthPx: Int,
        displayHeightPx: Int,
        density: Float,
        defaultWidthDp: Int = 1120,
        defaultHeightDp: Int = 780,
        minWidthDp: Int = 520,
        minHeightDp: Int = 420,
        marginDp: Int = 24,
    ): LaunchGeometry? {
        if (displayWidthPx <= 0 || displayHeightPx <= 0) return null
        val safeDensity = if (density.isFinite() && density > 0f) density.coerceIn(0.5f, 6f) else 1f
        val marginPx = (marginDp.toDouble() * safeDensity).roundToInt().coerceAtLeast(0)
        val minW = (minWidthDp.toDouble() * safeDensity).roundToInt().coerceAtLeast(1)
        val minH = (minHeightDp.toDouble() * safeDensity).roundToInt().coerceAtLeast(1)
        val availWL = displayWidthPx.toLong() - marginPx.toLong() * 2L
        val availHL = displayHeightPx.toLong() - marginPx.toLong() * 2L
        if (availWL < minW.toLong() || availHL < minH.toLong()) return null
        val availW = availWL.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val availH = availHL.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        val maxTargetW = (availW * 0.88).roundToInt().coerceAtLeast(minW)
        val maxTargetH = (availH * 0.88).roundToInt().coerceAtLeast(minH)
        val targetW = (defaultWidthDp.toDouble() * safeDensity).roundToInt().coerceIn(minW, maxTargetW)
        val targetH = (defaultHeightDp.toDouble() * safeDensity).roundToInt().coerceIn(minH, maxTargetH)

        val maxLeftL = (displayWidthPx.toLong() - marginPx.toLong() - targetW.toLong()).coerceAtLeast(marginPx.toLong())
        val maxTopL = (displayHeightPx.toLong() - marginPx.toLong() - targetH.toLong()).coerceAtLeast(marginPx.toLong())
        val rawLeftL = if (dropX != null) {
            dropX.toLong() - targetW.toLong() / 2L
        } else {
            marginPx.toLong() + (availW.toLong() - targetW.toLong()) / 2L
        }
        val rawTopL = if (dropY != null) {
            dropY.toLong() - (24.0 * safeDensity).roundToInt().toLong()
        } else {
            marginPx.toLong() + (availH.toLong() - targetH.toLong()) / 2L
        }

        val clampedLeft = rawLeftL.coerceIn(marginPx.toLong(), maxLeftL).toInt()
        val clampedTop = rawTopL.coerceIn(marginPx.toLong(), maxTopL).toInt()
        return LaunchGeometry(
            left = clampedLeft,
            top = clampedTop,
            right = (clampedLeft.toLong() + targetW.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            bottom = (clampedTop.toLong() + targetH.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
    }
}

/**
 * Active cross-window / cross-display tab drag or transfer session managed by [TabTransferRegistry].
 *
 * Security model:
 *  - [sessionId] identifies the drag session across in-process [android.view.DragEvent] receivers.
 *  - [launchSecret] is an independent 128-bit single-use secret embedded ONLY inside the tear `PendingIntent`
 *    (or local launch `Intent`), never exposed in `ClipDescription` or `ClipData`.
 */
class TabDragSession internal constructor(
    val sessionId: String,
    val launchSecret: String,
    val sourceWindowId: Int,
    val sourceOwnerId: Int,
    val sourceTabId: Long,
    val tabTitle: String,
    val snapshot: TransferredTab,
    val canSpawnStandaloneWindow: Boolean,
    val sourceDisplayId: Int,
    val createdAtMs: Long,
    internal var onCommitSource: () -> Unit,
    internal var onRestoreSource: () -> Unit,
) {
    internal enum class Status {
        Active,
        AwaitingNewWindow,
        Merged,
        ClaimedByNewWindow,
        Cancelled,
    }

    internal var status: Status = Status.Active
    internal var sourceCommitted: Boolean = false
    internal var sourceRestoredAfterTimeout: Boolean = false
    internal var awaitingSinceMs: Long = 0L
}

/**
 * Process-wide registry of live Wayfinder windows and transactional tab-transfer sessions.
 * All mutations are synchronized and publish a monotonic [revision] flow for Compose UI observers.
 */
object TabTransferRegistry {
    private class RegisteredWindow(
        val windowId: Int,
        var ownerId: Int,
        var displayId: Int,
        var title: String,
        var tabCount: Int,
        var isPicker: Boolean,
        var isPrimaryWindow: Boolean,
        var lastFocusedSeq: Long,
        var onMergeTab: (TransferredTab, Int?) -> Boolean,
        var onBringToFront: () -> Unit,
        var onPromoteToPrimary: () -> Unit,
        var onDemoteToSecondary: () -> Unit,
    ) {
        fun toSummary() = WindowSummary(
            windowId = windowId,
            displayId = displayId,
            title = title,
            tabCount = tabCount,
            isPicker = isPicker,
            isPrimaryWindow = isPrimaryWindow,
            lastFocusedSeq = lastFocusedSeq,
        )
    }

    private val rng = SecureRandom()
    private val windows = LinkedHashMap<Int, RegisteredWindow>()
    private val sessions = LinkedHashMap<String, TabDragSession>()
    private var focusClock = 0L

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun bumpLocked() {
        _revision.value = _revision.value + 1L
    }

    private fun newRandomHex128(): String {
        val bytes = ByteArray(16).also { rng.nextBytes(it) }
        return buildString(32) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0F])
            }
        }
    }

    /** Validates that [raw] is an exact 32-character lowercase hex identifier. */
    fun sanitizeSessionId(raw: String?): String? {
        if (raw == null || raw.length != 32) return null
        for (i in 0 until 32) {
            val ch = raw[i]
            if (ch !in '0'..'9' && ch !in 'a'..'f') return null
        }
        return raw
    }

    private fun isMatchingSecret(presented: String?, expected: String): Boolean {
        val clean = sanitizeSessionId(presented) ?: return false
        return MessageDigest.isEqual(
            clean.toByteArray(Charsets.US_ASCII),
            expected.toByteArray(Charsets.US_ASCII),
        )
    }

    private fun pruneExpiredLocked(nowMs: Long, restoresOut: MutableList<() -> Unit>) {
        val it = sessions.entries.iterator()
        while (it.hasNext()) {
            val s = it.next().value
            val terminal = s.status == TabDragSession.Status.Merged ||
                s.status == TabDragSession.Status.ClaimedByNewWindow ||
                s.status == TabDragSession.Status.Cancelled
            if (terminal) {
                it.remove()
                continue
            }
            val refMs = if (s.status == TabDragSession.Status.AwaitingNewWindow && s.awaitingSinceMs > 0L) {
                s.awaitingSinceMs
            } else {
                s.createdAtMs
            }
            if (nowMs - refMs > TAB_TRANSFER_SESSION_TTL_MS) {
                s.status = TabDragSession.Status.Cancelled
                it.remove()
                if (!s.sourceCommitted && !s.sourceRestoredAfterTimeout) {
                    restoresOut += s.onRestoreSource
                }
            }
        }
    }

    private fun scheduleUnclaimedWatchdog(sessionId: String) {
        runCatching {
            val looper = Looper.getMainLooper() ?: return
            Handler(looper).postDelayed(
                { expireUnclaimedNewWindow(sessionId) },
                UNCLAIMED_TEAR_TIMEOUT_MS,
            )
        }
    }

    /**
     * Visually un-hides the source tab if an [TabDragSession.Status.AwaitingNewWindow] session has not been claimed
     * within [UNCLAIMED_TEAR_TIMEOUT_MS] (e.g. swallowed by an external drop target), while keeping the session
     * claimable until [TAB_TRANSFER_SESSION_TTL_MS] so slow cold freeform window creation still adopts the tab.
     */
    fun expireUnclaimedNewWindow(rawSessionId: String?): Boolean {
        val restore = synchronized(this) {
            val id = sanitizeSessionId(rawSessionId) ?: return false
            val s = sessions[id] ?: return false
            if (s.status != TabDragSession.Status.AwaitingNewWindow) return false
            if (s.sourceCommitted || s.sourceRestoredAfterTimeout) return false
            s.sourceRestoredAfterTimeout = true
            bumpLocked()
            s.onRestoreSource
        }
        restore.invoke()
        return true
    }

    fun registerWindow(
        windowId: Int,
        displayId: Int,
        title: String,
        tabCount: Int,
        isPicker: Boolean,
        isPrimaryWindow: Boolean,
        ownerId: Int = windowId,
        onMergeTab: (TransferredTab, Int?) -> Boolean,
        onBringToFront: () -> Unit = {},
        onPromoteToPrimary: () -> Unit = {},
        onDemoteToSecondary: () -> Unit = {},
    ) {
        var demoteSelf = false
        synchronized(this) {
            val existing = windows[windowId]
            val seq = existing?.lastFocusedSeq ?: ++focusClock
            // Evict any stale registration belonging to the same surviving BrowserViewModel (e.g. during Activity.recreate()).
            if (ownerId != 0) {
                val staleIt = windows.entries.iterator()
                while (staleIt.hasNext()) {
                    val entry = staleIt.next().value
                    if (entry.windowId != windowId && entry.ownerId == ownerId) {
                        staleIt.remove()
                    }
                }
            }
            val otherPrimaryExists = !isPicker && isPrimaryWindow &&
                windows.values.any {
                    it.windowId != windowId &&
                        (ownerId == 0 || it.ownerId != ownerId) &&
                        !it.isPicker &&
                        it.isPrimaryWindow
                }
            val effectivePrimary = if (otherPrimaryExists) {
                demoteSelf = true
                false
            } else {
                !isPicker && isPrimaryWindow
            }
            windows[windowId] = RegisteredWindow(
                windowId = windowId,
                ownerId = ownerId,
                displayId = displayId,
                title = title,
                tabCount = tabCount,
                isPicker = isPicker,
                isPrimaryWindow = effectivePrimary,
                lastFocusedSeq = seq,
                onMergeTab = onMergeTab,
                onBringToFront = onBringToFront,
                onPromoteToPrimary = onPromoteToPrimary,
                onDemoteToSecondary = onDemoteToSecondary,
            )
            bumpLocked()
        }
        if (demoteSelf) {
            onDemoteToSecondary()
        }
    }

    fun updateWindow(
        windowId: Int,
        displayId: Int,
        title: String,
        tabCount: Int,
        isPicker: Boolean,
        isPrimaryWindow: Boolean,
        ownerId: Int = windowId,
    ) {
        var demoteCb: (() -> Unit)? = null
        synchronized(this) {
            val w = windows[windowId] ?: return
            w.ownerId = ownerId
            val otherPrimaryExists = !isPicker && isPrimaryWindow &&
                windows.values.any {
                    it.windowId != windowId &&
                        (ownerId == 0 || it.ownerId != ownerId) &&
                        !it.isPicker &&
                        it.isPrimaryWindow
                }
            val effectivePrimary = if (otherPrimaryExists) {
                demoteCb = w.onDemoteToSecondary
                false
            } else {
                !isPicker && isPrimaryWindow
            }
            val changed = w.displayId != displayId ||
                w.title != title ||
                w.tabCount != tabCount ||
                w.isPicker != isPicker ||
                w.isPrimaryWindow != effectivePrimary
            if (changed) {
                w.displayId = displayId
                w.title = title
                w.tabCount = tabCount
                w.isPicker = isPicker
                w.isPrimaryWindow = effectivePrimary
                bumpLocked()
            }
        }
        demoteCb?.invoke()
    }

    /** Explicitly transfers primary session persistence ownership to [windowId], demoting any other live primary window. */
    fun promoteWindowToPrimary(windowId: Int) {
        val demoteCallbacks = ArrayList<() -> Unit>(2)
        var promoteCallback: (() -> Unit)? = null
        synchronized(this) {
            val target = windows[windowId]?.takeIf { !it.isPicker } ?: return
            for (w in windows.values) {
                if (w.windowId == windowId) {
                    if (!w.isPrimaryWindow) {
                        w.isPrimaryWindow = true
                        promoteCallback = w.onPromoteToPrimary
                    }
                } else if (w.isPrimaryWindow) {
                    w.isPrimaryWindow = false
                    demoteCallbacks += w.onDemoteToSecondary
                }
            }
            bumpLocked()
        }
        demoteCallbacks.forEach { it.invoke() }
        promoteCallback?.invoke()
    }

    /**
     * Called when [windowId] is closing its last tab via `Ctrl+W` / tab close so a remaining secondary window
     * immediately takes over primary tab persistence before [windowId]'s Activity finishes.
     */
    fun notifyPrimaryWindowClosing(windowId: Int) {
        var promoteCallback: (() -> Unit)? = null
        synchronized(this) {
            val closing = windows[windowId]
            val wasPrimary = closing?.isPrimaryWindow == true
            if (closing != null) closing.isPrimaryWindow = false
            val anyPrimaryLeft = windows.values.any { it.windowId != windowId && !it.isPicker && it.isPrimaryWindow }
            if (wasPrimary && !anyPrimaryLeft) {
                val successor = windows.values
                    .filter { it.windowId != windowId && !it.isPicker }
                    .maxByOrNull { it.lastFocusedSeq }
                if (successor != null) {
                    successor.isPrimaryWindow = true
                    promoteCallback = successor.onPromoteToPrimary
                }
            }
            bumpLocked()
        }
        promoteCallback?.invoke()
    }

    @Synchronized
    fun markWindowFocused(windowId: Int) {
        val w = windows[windowId] ?: return
        w.lastFocusedSeq = ++focusClock
        bumpLocked()
    }

    fun unregisterWindow(windowId: Int, promoteSuccessor: Boolean = true) {
        var promoteCallback: (() -> Unit)? = null
        synchronized(this) {
            val removed = windows.remove(windowId)
            val it = sessions.entries.iterator()
            while (it.hasNext()) {
                val s = it.next().value
                if (s.sourceWindowId == windowId) {
                    if (s.status == TabDragSession.Status.Active) {
                        s.status = TabDragSession.Status.Cancelled
                        it.remove()
                    } else if (promoteSuccessor) {
                        // Detach callbacks to a permanently destroyed window while allowing in-flight tear claims to succeed.
                        // When promoteSuccessor is false (transient Activity configuration recreation), BrowserViewModel survives.
                        s.onCommitSource = {}
                        s.onRestoreSource = {}
                    }
                }
            }
            if (promoteSuccessor &&
                removed?.isPrimaryWindow == true &&
                windows.values.none { !it.isPicker && it.isPrimaryWindow }
            ) {
                val successor = windows.values
                    .filter { !it.isPicker }
                    .maxByOrNull { it.lastFocusedSeq }
                if (successor != null) {
                    successor.isPrimaryWindow = true
                    promoteCallback = successor.onPromoteToPrimary
                }
            }
            if (removed != null) {
                bumpLocked()
            }
        }
        promoteCallback?.invoke()
    }

    /** Live non-picker Wayfinder windows other than [excludeWindowId], ordered by most recently focused. */
    @Synchronized
    fun otherMergeableWindows(excludeWindowId: Int): List<WindowSummary> =
        windows.values
            .filter { it.windowId != excludeWindowId && !it.isPicker }
            .sortedByDescending { it.lastFocusedSeq }
            .map { it.toSummary() }

    /** Directly merges [tab] into a registered target window (used by context menu & command palette actions). */
    fun mergeIntoRegisteredWindow(
        targetWindowId: Int,
        tab: TransferredTab,
        insertIndex: Int? = null,
        bringToFront: Boolean = true,
    ): Boolean {
        val target = synchronized(this) {
            windows[targetWindowId]?.takeIf { !it.isPicker }
        } ?: return false
        if (tab.promoteTargetToPrimary) {
            promoteWindowToPrimary(targetWindowId)
        }
        val merged = target.onMergeTab(tab, insertIndex)
        if (merged && bringToFront) {
            target.onBringToFront()
        }
        return merged
    }

    fun startDragSession(
        sourceWindowId: Int,
        sourceTabId: Long,
        tabTitle: String,
        snapshot: TransferredTab,
        canSpawnStandaloneWindow: Boolean,
        sourceDisplayId: Int,
        sourceOwnerId: Int = sourceWindowId,
        nowMs: Long = System.currentTimeMillis(),
        onCommitSource: () -> Unit,
        onRestoreSource: () -> Unit,
    ): TabDragSession {
        val expiredRestores = ArrayList<() -> Unit>()
        val session = synchronized(this) {
            pruneExpiredLocked(nowMs, expiredRestores)
            val s = TabDragSession(
                sessionId = newRandomHex128(),
                launchSecret = newRandomHex128(),
                sourceWindowId = sourceWindowId,
                sourceOwnerId = sourceOwnerId,
                sourceTabId = sourceTabId,
                tabTitle = tabTitle,
                snapshot = snapshot,
                canSpawnStandaloneWindow = canSpawnStandaloneWindow,
                sourceDisplayId = sourceDisplayId,
                createdAtMs = nowMs,
                onCommitSource = onCommitSource,
                onRestoreSource = onRestoreSource,
            )
            sessions[s.sessionId] = s
            bumpLocked()
            s
        }
        expiredRestores.forEach { it.invoke() }
        return session
    }

    @Synchronized
    fun activeSession(rawSessionId: String?): TabDragSession? {
        val id = sanitizeSessionId(rawSessionId) ?: return null
        return sessions[id]?.takeIf { it.status == TabDragSession.Status.Active }
    }

    /** Re-docks an actively dragged tab back into its own originating window at [targetIndex]. */
    fun reattachInSourceWindow(
        rawSessionId: String?,
        onReattach: () -> Unit,
    ): Boolean {
        val session = synchronized(this) {
            val id = sanitizeSessionId(rawSessionId) ?: return false
            val s = sessions[id] ?: return false
            if (s.status != TabDragSession.Status.Active) return false
            s.status = TabDragSession.Status.Merged
            sessions.remove(id)
            bumpLocked()
            s
        }
        session.onRestoreSource()
        onReattach()
        return true
    }

    /** Merges an active drag session into another window [targetWindowId] at [insertIndex] and commits source removal. */
    fun completeMergeIntoWindow(
        rawSessionId: String?,
        targetWindowId: Int,
        insertIndex: Int?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val expiredRestores = ArrayList<() -> Unit>()
        val pair = synchronized(this) {
            pruneExpiredLocked(nowMs, expiredRestores)
            val id = sanitizeSessionId(rawSessionId) ?: return false
            val s = sessions[id] ?: return false
            if (s.status != TabDragSession.Status.Active) return false
            val target = windows[targetWindowId]?.takeIf { !it.isPicker } ?: return false
            s.status = TabDragSession.Status.Merged
            val needsCommit = !s.sourceCommitted
            s.sourceCommitted = true
            sessions.remove(id)
            bumpLocked()
            Triple(s, target, needsCommit)
        }
        expiredRestores.forEach { it.invoke() }
        val (session, target, needsCommit) = pair
        if (session.snapshot.promoteTargetToPrimary) {
            promoteWindowToPrimary(targetWindowId)
        }
        val merged = target.onMergeTab(session.snapshot, insertIndex)
        if (!merged) {
            session.onRestoreSource()
            return false
        }
        if (needsCommit) {
            session.onCommitSource()
        }
        target.onBringToFront()
        return true
    }

    /**
     * Marks an active drag session as awaiting a newly spawned Wayfinder window WITHOUT eagerly deleting the
     * source tab: removal from the source window is deferred until [claimForNewWindow] actually runs in-process,
     * and if unclaimed within [UNCLAIMED_TEAR_TIMEOUT_MS] (e.g. swallowed by an external drop target), the tab
     * automatically restores to its source window.
     */
    fun markAwaitingNewWindow(
        rawSessionId: String?,
        allowSingleTabSpawn: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val expiredRestores = ArrayList<() -> Unit>()
        var armedId: String? = null
        val ok = synchronized(this) {
            pruneExpiredLocked(nowMs, expiredRestores)
            val id = sanitizeSessionId(rawSessionId) ?: return false
            val s = sessions[id] ?: return false
            when (s.status) {
                TabDragSession.Status.ClaimedByNewWindow,
                TabDragSession.Status.AwaitingNewWindow,
                -> true
                TabDragSession.Status.Active -> {
                    if (!s.canSpawnStandaloneWindow && !allowSingleTabSpawn) false
                    else {
                        s.status = TabDragSession.Status.AwaitingNewWindow
                        s.awaitingSinceMs = nowMs
                        armedId = id
                        bumpLocked()
                        true
                    }
                }
                else -> false
            }
        }
        expiredRestores.forEach { it.invoke() }
        if (armedId != null) {
            scheduleUnclaimedWatchdog(armedId)
        }
        return ok
    }

    /** Creates an awaiting-new-window session for menu/shortcut actions ("Move tab to new window" / "Move to display"). */
    fun createDirectNewWindowSession(
        snapshot: TransferredTab,
        sourceWindowId: Int = 0,
        sourceOwnerId: Int = sourceWindowId,
        sourceTabId: Long = -1L,
        nowMs: Long = System.currentTimeMillis(),
        onCommitSource: () -> Unit = {},
        onRestoreSource: () -> Unit = {},
    ): TabDragSession {
        val expiredRestores = ArrayList<() -> Unit>()
        val session = synchronized(this) {
            pruneExpiredLocked(nowMs, expiredRestores)
            val id = newRandomHex128()
            val secret = newRandomHex128()
            val s = TabDragSession(
                sessionId = id,
                launchSecret = secret,
                sourceWindowId = sourceWindowId,
                sourceOwnerId = sourceOwnerId,
                sourceTabId = sourceTabId,
                tabTitle = FsPath.name(snapshot.path),
                snapshot = snapshot,
                canSpawnStandaloneWindow = true,
                sourceDisplayId = Display.DEFAULT_DISPLAY,
                createdAtMs = nowMs,
                onCommitSource = onCommitSource,
                onRestoreSource = onRestoreSource,
            ).apply {
                status = TabDragSession.Status.AwaitingNewWindow
                awaitingSinceMs = nowMs
            }
            sessions[id] = s
            bumpLocked()
            s
        }
        expiredRestores.forEach { it.invoke() }
        scheduleUnclaimedWatchdog(session.sessionId)
        return session
    }

    /**
     * Atomically claims a [TransferredTab] once for a newly launched [MainActivity] after
     * constant-time verification of [rawLaunchSecret], committing tab removal in the source window.
     */
    fun claimForNewWindow(
        rawSessionId: String?,
        rawLaunchSecret: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): TransferredTab? {
        val expiredRestores = ArrayList<() -> Unit>()
        var commitCallback: (() -> Unit)? = null
        val snapshot = synchronized(this) {
            pruneExpiredLocked(nowMs, expiredRestores)
            val id = sanitizeSessionId(rawSessionId) ?: return null
            val s = sessions[id] ?: return null
            if (!isMatchingSecret(rawLaunchSecret, s.launchSecret)) return null
            if (s.status != TabDragSession.Status.AwaitingNewWindow && s.status != TabDragSession.Status.Active) {
                return null
            }
            if (s.status == TabDragSession.Status.Active && !s.canSpawnStandaloneWindow) {
                return null
            }
            s.status = TabDragSession.Status.ClaimedByNewWindow
            if (!s.sourceCommitted) {
                s.sourceCommitted = true
                commitCallback = s.onCommitSource
            }
            sessions.remove(id)
            bumpLocked()
            s.snapshot
        }
        expiredRestores.forEach { it.invoke() }
        commitCallback?.invoke()
        return snapshot
    }

    /**
     * Routes a tear launch intent delivered to an already-running [MainActivity] via `onNewIntent`
     * (e.g. when Android hits its multi-instance window cap):
     *  - Rejects invalid session IDs or forged [rawLaunchSecret]s in constant time without mutating state.
     *  - If [targetIsPicker] is true or [targetWindowId]/[targetOwnerId] matches the originating window
     *    (self-delivery back to the source window), cancels the session and restores the source tab in-place
     *    so picker windows never drop tabs and 1-tab source windows never emit `UiEvent.Finish`.
     *  - Otherwise runs [onAdopt] first and commits removal from the source window only after [onAdopt] succeeds.
     */
    fun routeTearToExistingWindow(
        rawSessionId: String?,
        rawLaunchSecret: String?,
        targetWindowId: Int,
        targetOwnerId: Int = targetWindowId,
        targetIsPicker: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        onAdopt: (TransferredTab) -> Boolean,
    ): Boolean {
        val expiredRestores = ArrayList<() -> Unit>()
        var restoreSelfOrPicker: (() -> Unit)? = null
        var claimPair: Pair<TabDragSession, Boolean>? = null

        synchronized(this) {
            pruneExpiredLocked(nowMs, expiredRestores)
            val id = sanitizeSessionId(rawSessionId) ?: return@synchronized
            val s = sessions[id] ?: return@synchronized
            if (!isMatchingSecret(rawLaunchSecret, s.launchSecret)) return@synchronized
            if (s.status != TabDragSession.Status.AwaitingNewWindow && s.status != TabDragSession.Status.Active) {
                return@synchronized
            }
            val selfDelivery = (targetWindowId != 0 && s.sourceWindowId == targetWindowId) ||
                (targetOwnerId != 0 && s.sourceOwnerId == targetOwnerId)
            if (targetIsPicker || selfDelivery) {
                s.status = TabDragSession.Status.Cancelled
                sessions.remove(id)
                bumpLocked()
                restoreSelfOrPicker = if (!s.sourceCommitted && !s.sourceRestoredAfterTimeout) {
                    s.onRestoreSource
                } else {
                    {}
                }
                return@synchronized
            }
            if (s.status == TabDragSession.Status.Active && !s.canSpawnStandaloneWindow) {
                return@synchronized
            }
            s.status = TabDragSession.Status.ClaimedByNewWindow
            val needsCommit = !s.sourceCommitted
            s.sourceCommitted = true
            sessions.remove(id)
            bumpLocked()
            claimPair = s to needsCommit
        }

        expiredRestores.forEach { it.invoke() }

        val immediateRestore = restoreSelfOrPicker
        if (immediateRestore != null) {
            immediateRestore.invoke()
            return true
        }

        val (session, needsCommit) = claimPair ?: return false
        val adopted = onAdopt(session.snapshot)
        if (!adopted) {
            if (!session.sourceRestoredAfterTimeout) {
                session.onRestoreSource()
            }
            return false
        }
        if (needsCommit) {
            session.onCommitSource()
        }
        return true
    }

    /** Cancels an active or unclaimed awaiting-new-window session, restoring the tab to its source window. */
    fun cancelSession(rawSessionId: String?): Boolean {
        var didCancel = false
        val restore = synchronized(this) {
            val id = sanitizeSessionId(rawSessionId) ?: return false
            val s = sessions[id] ?: return false
            if (s.status != TabDragSession.Status.Active && s.status != TabDragSession.Status.AwaitingNewWindow) {
                return false
            }
            didCancel = true
            s.status = TabDragSession.Status.Cancelled
            sessions.remove(id)
            bumpLocked()
            if (!s.sourceCommitted && !s.sourceRestoredAfterTimeout) s.onRestoreSource else null
        }
        restore?.invoke()
        return didCancel
    }

    fun cancelDragSession(rawSessionId: String?): Boolean = cancelSession(rawSessionId)

    @Synchronized
    internal fun resetForTest() {
        windows.clear()
        sessions.clear()
        focusClock = 0L
        bumpLocked()
    }
}

/**
 * Discovers connected displays where Wayfinder is permitted to launch windows, reading each display's
 * independent pixel bounds and DPI density so cross-display window placement scales cleanly.
 */
object ConnectedDisplays {
    @Volatile
    internal var overrideForTest: (() -> List<DisplayTarget>)? = null

    fun discoverEligibleDisplays(context: Context): List<DisplayTarget> {
        overrideForTest?.let { return it() }
        val dm = runCatching { context.getSystemService(DisplayManager::class.java) }.getOrNull() ?: return emptyList()
        val am = runCatching { context.getSystemService(ActivityManager::class.java) }.getOrNull()
        val probeIntent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)

        val displays = runCatching { dm.displays }.getOrNull() ?: return emptyList()
        val result = ArrayList<DisplayTarget>(displays.size)
        for (display in displays) {
            if (!display.isValid) continue
            if (display.state == Display.STATE_OFF) continue
            if ((display.flags and Display.FLAG_PRIVATE) != 0) continue
            if (am != null) {
                val allowed = runCatching {
                    am.isActivityStartAllowedOnDisplay(context, display.displayId, probeIntent)
                }.getOrDefault(display.displayId == Display.DEFAULT_DISPLAY)
                if (!allowed) continue
            }
            val displayCtx = runCatching { context.createDisplayContext(display) }.getOrDefault(context)
            val wm = runCatching { displayCtx.getSystemService(WindowManager::class.java) }.getOrNull()
            val bounds = runCatching { wm?.maximumWindowMetrics?.bounds }.getOrNull()
            val dmMetrics = displayCtx.resources.displayMetrics
            val w = (bounds?.width()?.takeIf { it > 0 } ?: dmMetrics.widthPixels).coerceAtLeast(1)
            val h = (bounds?.height()?.takeIf { it > 0 } ?: dmMetrics.heightPixels).coerceAtLeast(1)
            val density = dmMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
            val rawName = runCatching { display.name }.getOrNull()?.trim().orEmpty()
            val label = rawName.ifEmpty {
                if (display.displayId == Display.DEFAULT_DISPLAY) {
                    context.getString(com.droid.wayfinder.R.string.display_built_in)
                } else {
                    context.getString(com.droid.wayfinder.R.string.display_numbered_fallback, display.displayId)
                }
            }
            result += DisplayTarget(
                displayId = display.displayId,
                name = label,
                widthPx = w,
                heightPx = h,
                density = density,
                isDefault = display.displayId == Display.DEFAULT_DISPLAY,
            )
        }
        return result.sortedWith(compareByDescending<DisplayTarget> { it.isDefault }.thenBy { it.displayId })
    }

    fun findValidDisplay(context: Context, displayId: Int): DisplayTarget? =
        discoverEligibleDisplays(context).firstOrNull { it.displayId == displayId }
}
