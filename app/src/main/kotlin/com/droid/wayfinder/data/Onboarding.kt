// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import kotlin.math.max
import kotlin.math.min

/** High-level phase of Wayfinder's first-run / replayable onboarding experience. */
enum class OnboardingPhase {
    None,
    Welcome,
    FileAccess,
    OpenWith,
    Spotlight,
}

/** Ordered UI regions highlighted during [OnboardingPhase.Spotlight]. */
enum class SpotlightTarget(val requiresSidebar: Boolean) {
    Tabs(requiresSidebar = false),
    ViewModes(requiresSidebar = false),
    PinnedFolders(requiresSidebar = true),
    Locations(requiresSidebar = true),
    NetworkStorage(requiresSidebar = true),
}

/**
 * Immutable state machine governing the onboarding flow:
 * `Welcome` -> (`FileAccess` if needed) -> `OpenWith` -> `Spotlight` (5 steps) -> `None`.
 */
data class OnboardingState(
    val phase: OnboardingPhase = OnboardingPhase.None,
    val spotlightIndex: Int = 0,
    val isReplay: Boolean = false,
    val openWithPromptLaunched: Boolean = false,
    val fileAccessDeniedAfterAttempt: Boolean = false,
) {
    val isActive: Boolean get() = phase != OnboardingPhase.None
    val isSpotlight: Boolean get() = phase == OnboardingPhase.Spotlight
    val totalSpotlightSteps: Int get() = SpotlightTarget.entries.size
    val currentTarget: SpotlightTarget?
        get() = if (phase == OnboardingPhase.Spotlight) {
            SpotlightTarget.entries.getOrNull(spotlightIndex)
        } else {
            null
        }

    fun advanceFromWelcome(hasFileAccess: Boolean): OnboardingState =
        if (hasFileAccess) {
            copy(
                phase = OnboardingPhase.OpenWith,
                openWithPromptLaunched = false,
                fileAccessDeniedAfterAttempt = false,
            )
        } else {
            copy(
                phase = OnboardingPhase.FileAccess,
                fileAccessDeniedAfterAttempt = false,
            )
        }

    fun backFromFileAccess(): OnboardingState =
        if (phase == OnboardingPhase.FileAccess) {
            copy(phase = OnboardingPhase.Welcome, fileAccessDeniedAfterAttempt = false)
        } else {
            this
        }

    fun onFileAccessReturnedWithoutGrant(): OnboardingState =
        if (phase == OnboardingPhase.FileAccess) {
            copy(fileAccessDeniedAfterAttempt = true)
        } else {
            this
        }

    fun onFileAccessGranted(): OnboardingState =
        copy(
            phase = OnboardingPhase.OpenWith,
            openWithPromptLaunched = false,
            fileAccessDeniedAfterAttempt = false,
        )

    fun onOpenWithPromptLaunched(): OnboardingState =
        if (phase == OnboardingPhase.OpenWith) {
            copy(openWithPromptLaunched = true)
        } else {
            this
        }

    fun advanceToSpotlight(): OnboardingState =
        copy(
            phase = OnboardingPhase.Spotlight,
            spotlightIndex = 0,
        )

    fun nextSpotlightStep(): OnboardingState {
        if (phase != OnboardingPhase.Spotlight) return this
        val nextIdx = spotlightIndex + 1
        return if (nextIdx < SpotlightTarget.entries.size) {
            copy(spotlightIndex = nextIdx)
        } else {
            complete()
        }
    }

    fun previousSpotlightStep(): OnboardingState {
        if (phase != OnboardingPhase.Spotlight) return this
        return copy(spotlightIndex = (spotlightIndex - 1).coerceAtLeast(0))
    }

    fun complete(): OnboardingState = OnboardingState(phase = OnboardingPhase.None)

    companion object {
        fun startInitial(hasFileAccess: Boolean): OnboardingState =
            OnboardingState(
                phase = OnboardingPhase.Welcome,
                isReplay = false,
            )

        fun startAtOpenWith(): OnboardingState =
            OnboardingState(
                phase = OnboardingPhase.OpenWith,
                isReplay = false,
            )

        fun startReplay(): OnboardingState =
            OnboardingState(
                phase = OnboardingPhase.Welcome,
                isReplay = true,
            )
    }
}

/** Platform-independent screen-space rectangle in pixels for spotlight target anchoring. */
data class SpotlightRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val isValid: Boolean
        get() = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            width > 0f && height > 0f
}

/** Padded, viewport-clamped rounded rectangle cutout (in px) for the spotlight highlight. */
data class SpotlightFrame(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cornerRadiusPx: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val isValid: Boolean
        get() = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            width > 0f && height > 0f
}

/** Computed top-left position and size constraints (in px) for the spotlight coachmark card. */
data class SpotlightCardPlacement(
    val left: Float,
    val top: Float,
    val width: Float,
    val maxHeight: Float,
)

/**
 * Merges one or more visible item bounds belonging to a logical UI group (e.g. a sidebar section)
 * into a single bounding rectangle, optionally capping width/height when positive limits are given.
 */
fun mergeSpotlightBounds(
    rects: List<SpotlightRect>,
    maxWidthPx: Float = 0f,
    maxHeightPx: Float = 0f,
): SpotlightRect? {
    val valid = rects.filter { it.isValid }
    if (valid.isEmpty()) return null
    val left = valid.minOf { it.left }
    val top = valid.minOf { it.top }
    val rawRight = valid.maxOf { it.right }
    val rawBottom = valid.maxOf { it.bottom }
    val right = if (maxWidthPx > 0f) min(rawRight, left + maxWidthPx) else rawRight
    val bottom = if (maxHeightPx > 0f) min(rawBottom, top + maxHeightPx) else rawBottom
    val out = SpotlightRect(left, top, right, bottom)
    return out.takeIf { it.isValid }
}

/**
 * Computes a padded, viewport-clamped rounded-rectangle spotlight framing [target] so the glowing
 * highlight border stays visible inside screen edges and adapts accurately to both wide toolbars
 * and tall multi-section sidebar blocks.
 */
fun computeSpotlightFrame(
    target: SpotlightRect?,
    viewportWidth: Float,
    viewportHeight: Float,
    paddingPx: Float,
    minSizePx: Float,
    cornerRadiusPx: Float,
    edgeInsetPx: Float = 4f,
): SpotlightFrame? {
    if (target == null || !target.isValid) return null
    if (!viewportWidth.isFinite() || !viewportHeight.isFinite() || viewportWidth <= 0f || viewportHeight <= 0f) {
        return null
    }
    val cl = target.left.coerceIn(0f, viewportWidth)
    val ct = target.top.coerceIn(0f, viewportHeight)
    val cr = target.right.coerceIn(0f, viewportWidth)
    val cb = target.bottom.coerceIn(0f, viewportHeight)
    if (cr <= cl || cb <= ct) return null

    val pad = paddingPx.coerceAtLeast(0f)
    val inset = edgeInsetPx.coerceIn(0f, min(viewportWidth, viewportHeight) * 0.1f)
    var left = (cl - pad).coerceAtLeast(inset)
    var top = (ct - pad).coerceAtLeast(inset)
    var right = (cr + pad).coerceAtMost(viewportWidth - inset)
    var bottom = (cb + pad).coerceAtMost(viewportHeight - inset)

    val minDim = minSizePx.coerceAtLeast(0f)
    if (right - left < minDim) {
        val midX = (left + right) * 0.5f
        val half = min(minDim * 0.5f, (viewportWidth - inset * 2f) * 0.5f)
        left = (midX - half).coerceIn(inset, max(inset, viewportWidth - inset - half * 2f))
        right = (left + half * 2f).coerceAtMost(viewportWidth - inset)
    }
    if (bottom - top < minDim) {
        val midY = (top + bottom) * 0.5f
        val half = min(minDim * 0.5f, (viewportHeight - inset * 2f) * 0.5f)
        top = (midY - half).coerceIn(inset, max(inset, viewportHeight - inset - half * 2f))
        bottom = (top + half * 2f).coerceAtMost(viewportHeight - inset)
    }

    val width = (right - left).coerceAtLeast(0f)
    val height = (bottom - top).coerceAtLeast(0f)
    if (width <= 0f || height <= 0f) return null

    val corner = cornerRadiusPx.coerceIn(0f, min(width, height) * 0.5f)
    return SpotlightFrame(
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        cornerRadiusPx = corner,
    )
}

/**
 * Places the floating coachmark card beside/below/above [spotlight] with zero overlap whenever space
 * permits, always keeping the card strictly inside the viewport safe margins.
 */
fun computeSpotlightCardPlacement(
    spotlight: SpotlightFrame?,
    viewportWidth: Float,
    viewportHeight: Float,
    cardWidthPx: Float,
    cardHeightPx: Float,
    marginPx: Float,
    gapPx: Float,
    topInsetPx: Float,
    bottomInsetPx: Float,
): SpotlightCardPlacement {
    val safeW = viewportWidth.takeIf { it.isFinite() && it > 0f } ?: 360f
    val safeH = viewportHeight.takeIf { it.isFinite() && it > 0f } ?: 640f
    val safeTop = (topInsetPx.coerceAtLeast(0f) + marginPx).coerceAtMost(safeH * 0.4f)
    val safeBottom = (safeH - bottomInsetPx.coerceAtLeast(0f) - marginPx).coerceAtLeast(safeTop + 120f)
    val availTotalW = (safeW - marginPx * 2f).coerceAtLeast(120f)
    val availTotalH = (safeBottom - safeTop).coerceAtLeast(120f)
    val width = min(cardWidthPx.coerceAtLeast(120f), availTotalW)
    val height = min(cardHeightPx.coerceAtLeast(120f), availTotalH)

    if (spotlight == null || !spotlight.isValid) {
        return SpotlightCardPlacement(
            left = ((safeW - width) * 0.5f).coerceIn(marginPx, max(marginPx, safeW - marginPx - width)),
            top = (safeTop + (availTotalH - height) * 0.5f).coerceIn(safeTop, max(safeTop, safeBottom - height)),
            width = width,
            maxHeight = availTotalH,
        )
    }

    val spotLeft = spotlight.left
    val spotRight = spotlight.right
    val spotTop = spotlight.top
    val spotBottom = spotlight.bottom

    data class Candidate(
        val left: Float,
        val top: Float,
        val maxHeight: Float,
        val fitsCleanly: Boolean,
        val clearanceScore: Float,
    )

    val maxLeft = max(marginPx, safeW - marginPx - width)
    val maxTop = max(safeTop, safeBottom - height)
    val centeredX = (spotlight.centerX - width * 0.5f).coerceIn(marginPx, maxLeft)
    val centeredY = (spotlight.centerY - height * 0.5f).coerceIn(safeTop, maxTop)

    val candidates = mutableListOf<Candidate>()

    // 1. Right of spotlight (ideal for sidebar sections on desktop/tablet).
    val rightStart = spotRight + gapPx
    val rightSpaceW = (safeW - marginPx) - rightStart
    if (rightSpaceW > 0f) {
        val fits = rightSpaceW >= width && availTotalH >= height
        candidates += Candidate(
            left = rightStart.coerceIn(marginPx, maxLeft),
            top = centeredY,
            maxHeight = availTotalH,
            fitsCleanly = fits,
            clearanceScore = rightSpaceW * availTotalH + if (spotlight.centerX < safeW * 0.45f) 1_000_000f else 0f,
        )
    }

    // 2. Left of spotlight (ideal for top-right controls on landscape / wide screens).
    val leftEnd = spotLeft - gapPx
    val leftSpaceW = leftEnd - marginPx
    if (leftSpaceW > 0f) {
        val fits = leftSpaceW >= width && availTotalH >= height
        candidates += Candidate(
            left = (leftEnd - width).coerceIn(marginPx, maxLeft),
            top = centeredY,
            maxHeight = availTotalH,
            fitsCleanly = fits,
            clearanceScore = leftSpaceW * availTotalH + if (spotlight.centerX > safeW * 0.55f) 600_000f else 0f,
        )
    }

    // 3. Below spotlight (ideal for top tab strip and toolbar controls).
    val belowStart = spotBottom + gapPx
    val belowSpaceH = safeBottom - belowStart
    if (belowSpaceH > 0f) {
        val fits = belowSpaceH >= height && availTotalW >= width
        candidates += Candidate(
            left = centeredX,
            top = belowStart.coerceIn(safeTop, maxTop),
            maxHeight = if (fits) belowSpaceH else availTotalH,
            fitsCleanly = fits,
            clearanceScore = availTotalW * belowSpaceH + if (spotlight.centerY < safeH * 0.35f) 900_000f else 0f,
        )
    }

    // 4. Above spotlight (ideal for lower-half targets on compact portrait phones).
    val aboveEnd = spotTop - gapPx
    val aboveSpaceH = aboveEnd - safeTop
    if (aboveSpaceH > 0f) {
        val fits = aboveSpaceH >= height && availTotalW >= width
        candidates += Candidate(
            left = centeredX,
            top = (aboveEnd - height).coerceIn(safeTop, maxTop),
            maxHeight = if (fits) aboveSpaceH else availTotalH,
            fitsCleanly = fits,
            clearanceScore = availTotalW * aboveSpaceH + if (spotlight.centerY > safeH * 0.55f) 800_000f else 0f,
        )
    }

    val cleanBest = candidates.filter { it.fitsCleanly }.maxByOrNull { it.clearanceScore }
    if (cleanBest != null) {
        return SpotlightCardPlacement(
            left = cleanBest.left,
            top = cleanBest.top,
            width = width,
            maxHeight = cleanBest.maxHeight.coerceIn(height, availTotalH),
        )
    }

    // Fallback on very small viewports (e.g. a tall NetworkStorage block inside a compact drawer):
    // position the card at the opposite vertical edge so buttons remain visible and scrollable.
    val topFallback = if (spotlight.centerY < safeH * 0.5f) maxTop else safeTop
    return SpotlightCardPlacement(
        left = centeredX,
        top = topFallback,
        width = width,
        maxHeight = availTotalH,
    )
}

/** Integer screen-space pixel bounds used for pure window-maximization math (no Android dependency). */
data class WindowPixelBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    companion object {
        val EMPTY = WindowPixelBounds(0, 0, 0, 0)
    }
}

/**
 * Determines whether a first-run onboarding launch should relaunch into a maximized desktop window
 * via `ActivityOptions.setLaunchBounds`, and computes the exact target bounds.
 *
 * Returns `null` whenever no relaunch should happen (e.g., onboarding already completed so regular
 * launches keep Wayfinder's normal default window size, picker/external/secondary launches, phones,
 * non-freeform modes, already-maximized windows, or if a maximized relaunch was already attempted).
 *
 * - On ChromeOS ARC++ ([isChromeOsArc]), returns [WindowPixelBounds.EMPTY] (`Rect()`), which ARC++
 *   interprets as a maximized window state.
 * - On Android Desktop Windowing (Googlebooks, large-screen tablets/foldables), returns
 *   [stableMaxBounds] (display bounds minus status/navigation/taskbar/cutout insets), because AOSP's
 *   `TaskLaunchParamsModifier` cascades empty `Rect()` bounds from a freeform source task instead of
 *   maximizing, whereas explicit stable bounds maximize the new task and match Desktop Mode's
 *   maximized state.
 */
fun computeFirstRunMaximizeLaunchBounds(
    onboardingCompleted: Boolean,
    isPickerIntent: Boolean,
    isSecondaryOrExternalLaunch: Boolean,
    alreadyAttemptedMaximizedLaunch: Boolean,
    isInMultiWindowMode: Boolean,
    supportsDesktopFreeform: Boolean,
    smallestDisplayWidthDp: Float,
    currentBounds: WindowPixelBounds,
    stableMaxBounds: WindowPixelBounds,
    isChromeOsArc: Boolean,
    alreadyPromptedLegacyDefaultHandler: Boolean = false,
): WindowPixelBounds? {
    if (onboardingCompleted ||
        alreadyPromptedLegacyDefaultHandler ||
        isPickerIntent ||
        isSecondaryOrExternalLaunch ||
        alreadyAttemptedMaximizedLaunch
    ) {
        return null
    }
    if (!isInMultiWindowMode || !supportsDesktopFreeform) return null
    if (smallestDisplayWidthDp < 600f) return null
    if (currentBounds.isEmpty || stableMaxBounds.isEmpty) return null

    val widthRatio = currentBounds.width.toFloat() / stableMaxBounds.width.toFloat()
    val heightRatio = currentBounds.height.toFloat() / stableMaxBounds.height.toFloat()
    if (widthRatio >= 0.96f && heightRatio >= 0.96f) return null

    // Respect docked split-screen / snapped half-screen multi-window layouts (full height docked to
    // left/right edge, or full width docked to top/bottom edge).
    val edgeTol = 12
    val dockedLeftOrRightSplit = heightRatio >= 0.96f && widthRatio <= 0.75f &&
        (kotlin.math.abs(currentBounds.left - stableMaxBounds.left) <= edgeTol ||
            kotlin.math.abs(currentBounds.right - stableMaxBounds.right) <= edgeTol)
    val dockedTopOrBottomSplit = widthRatio >= 0.96f && heightRatio <= 0.75f &&
        (kotlin.math.abs(currentBounds.top - stableMaxBounds.top) <= edgeTol ||
            kotlin.math.abs(currentBounds.bottom - stableMaxBounds.bottom) <= edgeTol)
    if (dockedLeftOrRightSplit || dockedTopOrBottomSplit) return null

    return if (isChromeOsArc) WindowPixelBounds.EMPTY else stableMaxBounds
}
