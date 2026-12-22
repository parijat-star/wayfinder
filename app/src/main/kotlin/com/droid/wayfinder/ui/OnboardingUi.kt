// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.net.toUri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.automirrored.outlined.ViewQuilt
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Tab
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.outlined.ViewHeadline
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.droid.wayfinder.R
import com.droid.wayfinder.data.OnboardingPhase
import com.droid.wayfinder.data.OnboardingState
import com.droid.wayfinder.data.SpotlightRect
import com.droid.wayfinder.data.SpotlightTarget
import com.droid.wayfinder.data.computeSpotlightCardPlacement
import com.droid.wayfinder.data.computeSpotlightFrame
import com.droid.wayfinder.data.mergeSpotlightBounds
import com.droid.wayfinder.ui.theme.LocalIsDarkTheme
import kotlin.math.roundToInt

/** Test tags for deterministic onboarding UI assertions. */
internal const val ONBOARDING_BACKDROP_TAG = "onboarding_preview_backdrop"
internal const val ONBOARDING_WELCOME_TAG = "onboarding_welcome_card"
internal const val ONBOARDING_FILES_TAG = "onboarding_files_card"
internal const val ONBOARDING_OPEN_WITH_TAG = "onboarding_open_with_card"
internal const val ONBOARDING_SPOTLIGHT_TAG = "onboarding_spotlight_overlay"
internal const val ONBOARDING_SPOTLIGHT_CARD_TAG = "onboarding_spotlight_card"

/**
 * Coordinates the in-app "Open with" chooser launched from onboarding so picking Wayfinder returns
 * smoothly into the onboarding flow instead of stranding the user in a separate window.
 */
internal object OnboardingOpenWithBridge {
    private const val TIMEOUT_MS = 180_000L

    private var awaitingSinceMs: Long = 0L
    private var handledSignal: Boolean = false

    @Synchronized
    fun markAwaiting(context: Context? = null, nowMs: Long = System.currentTimeMillis()) {
        awaitingSinceMs = nowMs
        handledSignal = false
        context?.let {
            val s = com.droid.wayfinder.data.Settings(it)
            s.onboardingOpenWithAwaitingSinceMs = nowMs
            s.onboardingOpenWithHandled = false
        }
    }

    @Synchronized
    fun isAwaiting(context: Context? = null, nowMs: Long = System.currentTimeMillis()): Boolean {
        val persistedTs = context?.let { com.droid.wayfinder.data.Settings(it).onboardingOpenWithAwaitingSinceMs } ?: 0L
        val ts = maxOf(awaitingSinceMs, persistedTs)
        if (ts <= 0L) return false
        if (nowMs - ts > TIMEOUT_MS) {
            awaitingSinceMs = 0L
            context?.let { com.droid.wayfinder.data.Settings(it).onboardingOpenWithAwaitingSinceMs = 0L }
            return false
        }
        return true
    }

    /** Called by a newly spawned [MainActivity] when Android forwards ACTION_VIEW_DOWNLOADS to it. */
    @Synchronized
    fun consumeIfAwaiting(context: Context? = null, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isAwaiting(context, nowMs)) return false
        awaitingSinceMs = 0L
        handledSignal = true
        context?.let {
            val s = com.droid.wayfinder.data.Settings(it)
            s.onboardingOpenWithAwaitingSinceMs = 0L
            s.onboardingOpenWithHandled = true
        }
        return true
    }

    /** Called on ON_RESUME / ViewModel restore of the original onboarding window to advance to the Spotlight tour. */
    @Synchronized
    fun consumeHandledSignal(context: Context? = null): Boolean {
        val persistedHandled = context?.let { com.droid.wayfinder.data.Settings(it).onboardingOpenWithHandled } ?: false
        if (!handledSignal && !persistedHandled) return false
        handledSignal = false
        awaitingSinceMs = 0L
        context?.let {
            val s = com.droid.wayfinder.data.Settings(it)
            s.onboardingOpenWithHandled = false
            s.onboardingOpenWithAwaitingSinceMs = 0L
        }
        return true
    }

    /** Disarms the awaiting window when the user returns from the chooser without selecting Wayfinder. */
    @Synchronized
    fun disarmAwaiting(context: Context? = null) {
        awaitingSinceMs = 0L
        context?.let { com.droid.wayfinder.data.Settings(it).onboardingOpenWithAwaitingSinceMs = 0L }
    }

    @Synchronized
    fun clear(context: Context? = null) {
        awaitingSinceMs = 0L
        handledSignal = false
        context?.let {
            val s = com.droid.wayfinder.data.Settings(it)
            s.onboardingOpenWithAwaitingSinceMs = 0L
            s.onboardingOpenWithHandled = false
        }
    }
}

internal fun openAppDefaultSettings(ctx: Context) {
    val candidates = listOf(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${ctx.packageName}".toUri()),
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (intent in candidates) {
        if (ctx !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { ctx.startActivity(intent) }.isSuccess) break
    }
}

internal fun launchOpenWithChooser(ctx: Context, fromOnboarding: Boolean = false) {
    if (fromOnboarding) OnboardingOpenWithBridge.markAwaiting(ctx)
    val downloadsIntent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
        if (ctx is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } else {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    if (runCatching { ctx.startActivity(downloadsIntent) }.isFailure) {
        if (fromOnboarding) OnboardingOpenWithBridge.clear(ctx)
        openAppDefaultSettings(ctx)
    }
}

/**
 * Lightweight registry tracking root-space bounds of spotlight anchor regions while the spotlight
 * tour is active. Composable anchors report their live bounds and automatically deregister on dispose.
 */
@Stable
class SpotlightBoundsRegistry {
    private val singleTargets = HashMap<SpotlightTarget, SpotlightRect>()
    private val groupTargets = HashMap<SpotlightTarget, LinkedHashMap<String, SpotlightRect>>()
    private var clipBoundsByTarget = HashMap<SpotlightTarget, SpotlightRect>()
    var version by mutableIntStateOf(0)
        private set

    fun updateSingle(target: SpotlightTarget, rect: SpotlightRect?) {
        val prev = singleTargets[target]
        if (rect == null || !rect.isValid) {
            if (singleTargets.remove(target) != null) version++
        } else if (prev != rect) {
            singleTargets[target] = rect
            version++
        }
    }

    fun updateGroupItem(target: SpotlightTarget, key: String, rect: SpotlightRect?) {
        val map = groupTargets.getOrPut(target) { LinkedHashMap() }
        if (rect == null || !rect.isValid) {
            if (map.remove(key) != null) version++
        } else if (map[key] != rect) {
            map[key] = rect
            version++
        }
    }

    fun updateGroupClip(target: SpotlightTarget, clip: SpotlightRect?) {
        val prev = clipBoundsByTarget[target]
        if (clip == null || !clip.isValid) {
            if (clipBoundsByTarget.remove(target) != null) version++
        } else if (prev != clip) {
            clipBoundsByTarget[target] = clip
            version++
        }
    }

    fun clearGroupItem(target: SpotlightTarget, key: String) {
        if (groupTargets[target]?.remove(key) != null) version++
    }

    fun resolve(target: SpotlightTarget, maxWidthPx: Float, maxHeightPx: Float): SpotlightRect? {
        // Read `version` so Compose recomposes callers whenever anchor bounds move.
        @Suppress("UNUSED_VARIABLE")
        val tick = version
        val clip = clipBoundsByTarget[target]
        val group = groupTargets[target]?.values?.mapNotNull { r -> clipRect(r, clip) }.orEmpty()
        if (group.isNotEmpty()) {
            return mergeSpotlightBounds(group, maxWidthPx = maxWidthPx, maxHeightPx = maxHeightPx)
        }
        val single = singleTargets[target]?.let { clipRect(it, clip) } ?: return null
        return mergeSpotlightBounds(listOf(single), maxWidthPx = maxWidthPx, maxHeightPx = maxHeightPx)
    }

    private fun clipRect(rect: SpotlightRect, clip: SpotlightRect?): SpotlightRect? {
        if (!rect.isValid) return null
        if (clip == null || !clip.isValid) return rect
        val l = maxOf(rect.left, clip.left)
        val t = maxOf(rect.top, clip.top)
        val r = minOf(rect.right, clip.right)
        val b = minOf(rect.bottom, clip.bottom)
        return SpotlightRect(l, t, r, b).takeIf { it.isValid }
    }
}

val LocalSpotlightRegistry = compositionLocalOf<SpotlightBoundsRegistry?> { null }

/** Registers a single UI element as the spotlight anchor for [target] while [enabled] is true. */
fun Modifier.spotlightAnchor(target: SpotlightTarget, enabled: Boolean = true): Modifier = composed {
    val registry = LocalSpotlightRegistry.current
    if (registry == null || !enabled) return@composed this
    DisposableEffect(registry, target) {
        onDispose { registry.updateSingle(target, null) }
    }
    this.onGloballyPositioned { coords ->
        val b = coords.boundsInRoot()
        registry.updateSingle(target, SpotlightRect(b.left, b.top, b.right, b.bottom))
    }
}

/** Registers one item inside a multi-row spotlight group (e.g. a sidebar section) under [key]. */
fun Modifier.spotlightGroupAnchor(target: SpotlightTarget, key: String, enabled: Boolean = true): Modifier = composed {
    val registry = LocalSpotlightRegistry.current
    if (registry == null || !enabled) return@composed this
    DisposableEffect(registry, target, key) {
        onDispose { registry.clearGroupItem(target, key) }
    }
    this.onGloballyPositioned { coords ->
        val b = coords.boundsInRoot()
        registry.updateGroupItem(target, key, SpotlightRect(b.left, b.top, b.right, b.bottom))
    }
}

/**
 * Pre-access onboarding host shown inside [MainActivity] before `MANAGE_EXTERNAL_STORAGE` is granted.
 * Renders a dimmed decorative preview shell of Wayfinder behind the setup cards so the window feels
 * grounded while keeping `BrowserViewModel` unmounted until storage permission is granted.
 */
@Composable
fun PreAccessOnboardingHost(
    showWelcomeFirst: Boolean,
    returnedWithoutGrant: Boolean,
    onGrantFileAccess: () -> Unit,
) {
    var onFileAccessStep by rememberSaveable(showWelcomeFirst) { mutableStateOf(!showWelcomeFirst) }
    val isDark = LocalIsDarkTheme.current

    BackHandler(enabled = showWelcomeFirst && onFileAccessStep) {
        onFileAccessStep = false
    }

    Box(Modifier.fillMaxSize()) {
        // Purely decorative dimmed workspace shell replaced with live files once permission is granted.
        OnboardingBackdropShell()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (isDark) 0.72f else 0.52f))
                .focusProperties { canFocus = false },
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = onFileAccessStep,
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                label = "preAccessOnboarding",
            ) { fileStep ->
                if (!fileStep) {
                    WayfinderWelcomeCard(
                        stepNumber = 1,
                        totalSteps = 3,
                        onContinue = { onFileAccessStep = true },
                    )
                } else {
                    FileAccessPermissionCard(
                        stepNumber = if (showWelcomeFirst) 2 else null,
                        totalSteps = 3,
                        returnedWithoutGrant = returnedWithoutGrant,
                        canGoBack = showWelcomeFirst,
                        onBack = { onFileAccessStep = false },
                        onGrant = onGrantFileAccess,
                    )
                }
            }
        }
    }
}

/**
 * Purely decorative, non-interactive Wayfinder chrome preview rendered behind pre-access onboarding
 * cards before `MANAGE_EXTERNAL_STORAGE` is granted. Uses real Wayfinder layout proportions and
 * geometric skeleton rows (no fake file names) and hides descendants from accessibility/focus.
 */
@Composable
private fun OnboardingBackdropShell() {
    val cs = MaterialTheme.colorScheme
    val cap = rememberCaptionMetrics()
    val recentsLabel = stringResource(R.string.nav_recents)
    val starredLabel = stringResource(R.string.nav_starred)
    val quickAccessLabel = stringResource(R.string.quick_access_section)
    val pinnedLabel = stringResource(R.string.pinned_section)
    val locationsLabel = stringResource(R.string.locations_section)
    val googleDriveLabel = stringResource(R.string.google_drive_section)
    val oneDriveLabel = stringResource(R.string.onedrive_section)
    val dropboxLabel = stringResource(R.string.dropbox_section)
    val networkLabel = stringResource(R.string.network_and_cloud_section)
    val searchPlaceholder = stringResource(R.string.search_placeholder)
    val sortLabel = stringResource(R.string.sort_button_label)

    Box(
        modifier = Modifier
            .testTag(ONBOARDING_BACKDROP_TAG)
            .fillMaxSize()
            .background(cs.surfaceContainerLow)
            .focusProperties { canFocus = false },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clearAndSetSemantics {}
                .windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                ),
        ) {
            // 1. Desktop caption tab bar preview
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(cap.height)
                    .background(cs.surfaceContainerHighest)
                    .padding(top = cap.topInset, start = maxOf(cap.start, 8.dp), end = maxOf(cap.end, 8.dp)),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
                    color = cs.surfaceContainerLow,
                    modifier = Modifier.width(196.dp).height(40.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Outlined.History, null, Modifier.size(16.dp), tint = cs.primary)
                        Text(recentsLabel, style = MaterialTheme.typography.labelLarge, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(
                    modifier = Modifier.width(164.dp).height(38.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Outlined.Folder, null, Modifier.size(16.dp), tint = cs.onSurfaceVariant)
                    Box(Modifier.width(76.dp).height(10.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.25f)))
                }
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
                }
            }

            // 2. Responsive toolbar preview
            BoxWithConstraints(Modifier.fillMaxWidth().background(cs.surfaceContainerLow)) {
                val wide = maxWidth
                val isCompact = wide < 600.dp
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isCompact) {
                        BackdropCircleIcon(Icons.Outlined.Menu, filled = false)
                    }
                    BackdropCircleIcon(Icons.AutoMirrored.Outlined.ArrowBack, filled = true)
                    if (wide >= 480.dp) {
                        BackdropCircleIcon(Icons.AutoMirrored.Outlined.ArrowForward, filled = true)
                    }
                    BackdropCircleIcon(Icons.Outlined.ArrowUpward, filled = true)
                    // Breadcrumb path bar pill
                    Surface(
                        modifier = Modifier.weight(1f).height(40.dp),
                        shape = CircleShape,
                        color = cs.surfaceContainerLowest,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Outlined.History, null, Modifier.size(16.dp), tint = cs.primary)
                            Text(recentsLabel, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface, maxLines = 1)
                        }
                    }
                    if (!isCompact) {
                        Surface(
                            modifier = Modifier.width(if (wide > 1160.dp) 220.dp else 168.dp).height(40.dp),
                            shape = CircleShape,
                            color = cs.surfaceContainerHigh,
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Outlined.Search, null, Modifier.size(16.dp), tint = cs.onSurfaceVariant)
                                Text(searchPlaceholder, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (wide > 960.dp) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(cs.surfaceContainerHigh)
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            listOf(
                                Icons.AutoMirrored.Outlined.ViewList to true,
                                Icons.Outlined.ViewHeadline to false,
                                Icons.Outlined.GridView to false,
                                Icons.Outlined.ViewColumn to false,
                                Icons.Outlined.VerticalSplit to false,
                            ).forEach { (icon, active) ->
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(if (active) cs.secondaryContainer else Color.Transparent),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        icon,
                                        null,
                                        Modifier.size(18.dp),
                                        tint = if (active) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    if (wide > 760.dp) {
                        Surface(shape = CircleShape, color = cs.surfaceContainerHigh, modifier = Modifier.height(40.dp)) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(Icons.Outlined.SwapVert, null, Modifier.size(16.dp), tint = cs.onSurfaceVariant)
                                Text(sortLabel, style = MaterialTheme.typography.labelLarge, color = cs.onSurface, maxLines = 1)
                            }
                        }
                    }
                    BackdropCircleIcon(Icons.Outlined.MoreVert, filled = false)
                }
            }

            // 3. Sidebar + main Details content card skeleton
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val bodyWidth = maxWidth
                val showSidebar = bodyWidth >= 600.dp
                val showMetaCols = bodyWidth >= 520.dp
                Row(Modifier.fillMaxSize().padding(start = if (showSidebar) 0.dp else 8.dp, end = 8.dp, bottom = 8.dp)) {
                    if (showSidebar) {
                        Column(
                            modifier = Modifier
                                .width(248.dp)
                                .fillMaxHeight()
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            BackdropSectionHeader(quickAccessLabel)
                            BackdropSidebarRow(Icons.Outlined.History, recentsLabel, selected = true)
                            BackdropSidebarRow(Icons.Outlined.StarOutline, starredLabel)
                            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = cs.outlineVariant.copy(alpha = 0.45f))
                            BackdropSectionHeader(pinnedLabel)
                            repeat(4) { idx ->
                                BackdropSidebarSkeletonRow(
                                    icon = Icons.Outlined.Folder,
                                    barFraction = listOf(0.55f, 0.64f, 0.48f, 0.44f)[idx],
                                    pinned = true,
                                )
                            }
                            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = cs.outlineVariant.copy(alpha = 0.45f))
                            BackdropSectionHeader(locationsLabel)
                            BackdropSidebarSkeletonRow(icon = Icons.Outlined.Storage, barFraction = 0.68f)
                            BackdropSidebarSkeletonRow(icon = Icons.Outlined.Smartphone, barFraction = 0.42f)
                            BackdropSidebarSkeletonRow(icon = Icons.Outlined.Dns, barFraction = 0.52f)
                            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = cs.outlineVariant.copy(alpha = 0.45f))
                            BackdropSectionHeader(googleDriveLabel)
                            BackdropSidebarCloudRow(label = googleDriveLabel) { GoogleDriveIcon(Modifier.size(18.dp)) }
                            BackdropSectionHeader(oneDriveLabel)
                            BackdropSidebarCloudRow(label = oneDriveLabel) { OneDriveIcon(Modifier.size(18.dp)) }
                            BackdropSectionHeader(dropboxLabel)
                            BackdropSidebarCloudRow(label = dropboxLabel) { DropboxIcon(Modifier.size(18.dp)) }
                            BackdropSectionHeader(networkLabel)
                            BackdropSidebarSkeletonRow(icon = Icons.Outlined.Add, barFraction = 0.62f)
                        }
                    }

                    // Main white/tonal rounded content card with skeleton Details rows
                    Surface(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        shape = RoundedCornerShape(20.dp),
                        color = cs.surfaceContainerLowest,
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            // Details column header bar
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Box(Modifier.weight(1f)) {
                                    Box(Modifier.width(56.dp).height(10.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.25f)))
                                }
                                if (showMetaCols) {
                                    Box(Modifier.width(120.dp)) {
                                        Box(Modifier.width(78.dp).height(10.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.20f)))
                                    }
                                    Box(Modifier.width(84.dp)) {
                                        Box(Modifier.width(42.dp).height(10.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.20f)))
                                    }
                                    Box(Modifier.width(64.dp)) {
                                        Box(Modifier.width(36.dp).height(10.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.20f)))
                                    }
                                }
                            }
                            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))

                            // Clean geometric placeholder file/folder rows (no fake file names)
                            val nameWidths = listOf(0.42f, 0.31f, 0.50f, 0.36f, 0.45f, 0.28f, 0.48f, 0.38f, 0.33f, 0.44f, 0.35f, 0.40f)
                            val rowIcons = listOf(
                                Icons.Outlined.Folder,
                                Icons.Outlined.Folder,
                                Icons.Outlined.Description,
                                Icons.Outlined.Image,
                                Icons.Outlined.FolderZip,
                                Icons.Outlined.Description,
                                Icons.Outlined.Image,
                                Icons.Outlined.Folder,
                                Icons.Outlined.Description,
                                Icons.Outlined.FolderZip,
                                Icons.Outlined.Image,
                                Icons.Outlined.Description,
                            )
                            Column(
                                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                nameWidths.forEachIndexed { idx, frac ->
                                    val isFolder = rowIcons[idx] == Icons.Outlined.Folder
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(44.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (idx == 0) cs.secondaryContainer.copy(alpha = 0.45f) else Color.Transparent)
                                            .padding(horizontal = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(28.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (isFolder) cs.primaryContainer.copy(alpha = 0.7f) else cs.surfaceContainerHigh),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                rowIcons[idx],
                                                null,
                                                Modifier.size(16.dp),
                                                tint = if (isFolder) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.7f),
                                            )
                                        }
                                        Box(Modifier.weight(1f)) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth(frac)
                                                    .height(11.dp)
                                                    .clip(CircleShape)
                                                    .background(cs.onSurface.copy(alpha = 0.14f)),
                                            )
                                        }
                                        if (showMetaCols) {
                                            Box(Modifier.width(120.dp)) {
                                                Box(Modifier.width(86.dp).height(9.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.12f)))
                                            }
                                            Box(Modifier.width(84.dp)) {
                                                Box(Modifier.width(52.dp).height(9.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.12f)))
                                            }
                                            Box(Modifier.width(64.dp)) {
                                                Box(Modifier.width(40.dp).height(9.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.12f)))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackdropCircleIcon(icon: ImageVector, filled: Boolean) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(if (filled) cs.secondaryContainer.copy(alpha = 0.75f) else Color.Transparent),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (filled) cs.onSecondaryContainer else cs.onSurfaceVariant)
    }
}

@Composable
private fun BackdropSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

@Composable
private fun BackdropSidebarRow(icon: ImageVector, label: String, selected: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .clip(CircleShape)
            .background(if (selected) cs.secondaryContainer else Color.Transparent)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (selected) cs.onSecondaryContainer else cs.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BackdropSidebarSkeletonRow(icon: ImageVector, barFraction: Float, pinned: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant.copy(alpha = 0.8f))
        Box(Modifier.weight(1f)) {
            Box(
                Modifier
                    .fillMaxWidth(barFraction)
                    .height(10.dp)
                    .clip(CircleShape)
                    .background(cs.onSurface.copy(alpha = 0.16f)),
            )
        }
        if (pinned) {
            Icon(Icons.Filled.PushPin, null, Modifier.size(13.dp), tint = cs.onSurfaceVariant.copy(alpha = 0.45f))
        }
    }
}

@Composable
private fun BackdropSidebarCloudRow(label: String, icon: @Composable () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        icon()
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Post-access onboarding overlay rendered inside [AppRoot] when `s.onboarding.isActive`.
 * Handles `Welcome` (when access was already granted or during replay), `OpenWith`, and `Spotlight`.
 */
/**
 * Holds boundary [FocusRequester]s for the currently active onboarding card so [AppRoot]'s keyboard
 * focus trap can cycle `Tab` and `Shift+Tab` strictly inside the onboarding overlay without leaking
 * focus into the covered workspace.
 */
@Stable
internal class OnboardingFocusTrap {
    var firstRequester: FocusRequester? = null
    var lastRequester: FocusRequester? = null

    fun requestFirst(): Boolean {
        val req = firstRequester ?: lastRequester ?: return false
        return runCatching { req.requestFocus(); true }.getOrDefault(false)
    }

    fun requestLast(): Boolean {
        val req = lastRequester ?: firstRequester ?: return false
        return runCatching { req.requestFocus(); true }.getOrDefault(false)
    }
}

@Composable
internal fun OnboardingOverlayHost(
    vm: BrowserViewModel,
    s: AppState,
    registry: SpotlightBoundsRegistry,
    isCompactViewport: Boolean,
    focusTrap: OnboardingFocusTrap? = null,
) {
    val ob = s.onboarding
    if (!ob.isActive) return

    LaunchedEffect(ob.phase, ob.currentTarget, isCompactViewport) {
        val target = ob.currentTarget
        if (ob.phase == OnboardingPhase.Spotlight && target != null) {
            vm.onboardingEnsureSidebarForSpotlight(target, compact = isCompactViewport)
        }
    }

    when (ob.phase) {
        OnboardingPhase.None -> Unit
        OnboardingPhase.Welcome -> {
            OnboardingScrimModal(
                onDismissRequest = if (ob.isReplay) vm::onboardingFinish else null,
            ) {
                WayfinderWelcomeCard(
                    stepNumber = 1,
                    totalSteps = 2,
                    onContinue = vm::onboardingAdvanceFromWelcome,
                    onSkipReplay = if (ob.isReplay) vm::onboardingFinish else null,
                    focusTrap = focusTrap,
                )
            }
        }
        OnboardingPhase.FileAccess -> {
            // Reached only if file access is somehow revoked mid-session; advance cleanly once granted.
            LaunchedEffect(Unit) { vm.onboardingAdvanceFromWelcome() }
        }
        OnboardingPhase.OpenWith -> {
            OnboardingScrimModal(
                onDismissRequest = vm::onboardingStartSpotlight,
            ) {
                OpenWithOnboardingCard(
                    stepNumber = if (ob.isReplay) 2 else 3,
                    totalSteps = if (ob.isReplay) 2 else 3,
                    promptLaunched = ob.openWithPromptLaunched,
                    onLaunchOpenWith = { ctx ->
                        vm.onboardingOnOpenWithPromptLaunched()
                        launchOpenWithChooser(ctx, fromOnboarding = true)
                    },
                    onOpenAppSettings = { ctx -> openAppDefaultSettings(ctx) },
                    onContinue = vm::onboardingStartSpotlight,
                    focusTrap = focusTrap,
                )
            }
        }
        OnboardingPhase.Spotlight -> {
            SpotlightOnboardingOverlay(
                state = ob,
                registry = registry,
                onNext = vm::onboardingNextSpotlight,
                onPrevious = vm::onboardingPreviousSpotlight,
                onSkip = vm::onboardingFinish,
                focusTrap = focusTrap,
            )
        }
    }
}

@Composable
private fun OnboardingScrimModal(
    onDismissRequest: (() -> Unit)?,
    content: @Composable () -> Unit,
) {
    val isDark = LocalIsDarkTheme.current
    val scrimInteraction = remember { MutableInteractionSource() }
    BackHandler(enabled = onDismissRequest != null) { onDismissRequest?.invoke() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .semantics {
                isTraversalGroup = true
                traversalIndex = -100f
            }
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && e.key == Key.Escape && onDismissRequest != null) {
                    onDismissRequest()
                    true
                } else {
                    false
                }
            },
    ) {
        // Sibling backdrop scrim consumes stray clicks without merging semantics with the foreground card.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (isDark) 0.72f else 0.52f))
                .focusProperties { canFocus = false }
                .clickable(interactionSource = scrimInteraction, indication = null) { /* Consume backdrop clicks */ },
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

/** Step 1: Introduces Wayfinder, its key features, Antigravity + Gemini 4 attribution, and copyright notice. */
@Composable
internal fun WayfinderWelcomeCard(
    stepNumber: Int,
    totalSteps: Int,
    onContinue: () -> Unit,
    onSkipReplay: (() -> Unit)? = null,
    focusTrap: OnboardingFocusTrap? = null,
) {
    val cs = MaterialTheme.colorScheme
    val scrollState = rememberScrollState()
    val skipFocus = remember { FocusRequester() }
    val primaryFocus = remember { FocusRequester() }
    val hasSkip = onSkipReplay != null
    DisposableEffect(focusTrap, hasSkip, skipFocus, primaryFocus) {
        focusTrap?.firstRequester = if (hasSkip) skipFocus else primaryFocus
        focusTrap?.lastRequester = primaryFocus
        onDispose {
            if (focusTrap?.lastRequester === primaryFocus) {
                focusTrap.firstRequester = null
                focusTrap.lastRequester = null
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { primaryFocus.requestFocus() } }

    Surface(
        modifier = Modifier
            .testTag(ONBOARDING_WELCOME_TAG)
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)) {
                    onContinue()
                    true
                } else {
                    false
                }
            },
        shape = RoundedCornerShape(28.dp),
        color = cs.surface,
        tonalElevation = 4.dp,
        shadowElevation = 10.dp,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Box {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 24.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OnboardingStepBadge(stringResource(R.string.onboarding_step_label, stepNumber, totalSteps))
                    if (onSkipReplay != null) {
                        TextButton(
                            onClick = onSkipReplay,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .focusRequester(skipFocus)
                                .focusRing(CircleShape),
                        ) {
                            Text(
                                stringResource(R.string.onboarding_spotlight_skip),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Wayfinder brand emblem using the app's real vector icon.
                Surface(
                    modifier = Modifier.size(68.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = cs.surfaceContainerLowest,
                    tonalElevation = 1.dp,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.6f)),
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher_foreground),
                        contentDescription = stringResource(R.string.app_name),
                        modifier = Modifier.fillMaxSize().padding(2.dp),
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.onboarding_welcome_title),
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = stringResource(R.string.onboarding_welcome_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.45f)),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OnboardingFeatureRow(
                            icon = Icons.Outlined.Tab,
                            title = stringResource(R.string.onboarding_feature_tabs_title),
                            body = stringResource(R.string.onboarding_feature_tabs_body),
                        )
                        OnboardingFeatureRow(
                            icon = Icons.Outlined.Keyboard,
                            title = stringResource(R.string.onboarding_feature_desktop_title),
                            body = stringResource(R.string.onboarding_feature_desktop_body),
                        )
                        OnboardingFeatureRow(
                            icon = Icons.Outlined.Devices,
                            title = stringResource(R.string.onboarding_feature_devices_title),
                            body = stringResource(R.string.onboarding_feature_devices_body),
                        )
                        OnboardingFeatureRow(
                            icon = Icons.Outlined.CloudQueue,
                            title = stringResource(R.string.onboarding_feature_cloud_title),
                            body = stringResource(R.string.onboarding_feature_cloud_body),
                        )
                    }
                }

                Button(
                    onClick = onContinue,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .focusRequester(primaryFocus)
                        .focusRing(CircleShape),
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
                ) {
                    Text(
                        text = stringResource(R.string.onboarding_get_started),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(8.dp))
                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))

                Text(
                    text = stringResource(R.string.onboarding_credits_footer),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            VerticalScrollbar(scrollState, Modifier.align(Alignment.CenterEnd), tag = "onboardingWelcome")
        }
    }
}

/** Step 2: Explains All files access permission with a prominent CTA button to open Android Settings. */
@Composable
fun FileAccessPermissionCard(
    stepNumber: Int?,
    totalSteps: Int,
    returnedWithoutGrant: Boolean,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onGrant: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val scrollState = rememberScrollState()
    val grantFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { grantFocus.requestFocus() } }

    Surface(
        modifier = Modifier
            .testTag(ONBOARDING_FILES_TAG)
            .widthIn(max = 520.dp)
            .fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = cs.surface,
        tonalElevation = 4.dp,
        shadowElevation = 10.dp,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Box {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (stepNumber != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Start,
                    ) {
                        OnboardingStepBadge(stringResource(R.string.onboarding_step_label, stepNumber, totalSteps))
                    }
                }

                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(cs.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp),
                        tint = cs.onPrimaryContainer,
                    )
                }

                Text(
                    text = stringResource(R.string.onboarding_files_title),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = cs.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )

                Text(
                    text = stringResource(R.string.onboarding_files_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.AdminPanelSettings,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = cs.primary,
                        )
                        Text(
                            text = stringResource(R.string.onboarding_files_privacy_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                }

                if (returnedWithoutGrant) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = cs.tertiaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = cs.onTertiaryContainer,
                            )
                            Text(
                                text = stringResource(R.string.onboarding_files_not_granted_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onTertiaryContainer,
                            )
                        }
                    }
                }

                // Big, unmistakable CTA button to open Android's All files access screen.
                Button(
                    onClick = onGrant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .focusRequester(grantFocus)
                        .focusRing(CircleShape),
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
                ) {
                    Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.onboarding_files_grant_button),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (canGoBack) {
                    TextButton(
                        onClick = onBack,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(CircleShape),
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(R.string.onboarding_back),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            VerticalScrollbar(scrollState, Modifier.align(Alignment.CenterEnd), tag = "onboardingFiles")
        }
    }
}

/** Shared body used by both Step 3 of onboarding and the redesigned standalone Default File Handler dialog. */
@Composable
fun OpenWithSetupBody() {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = stringResource(R.string.default_handler_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
        )
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = cs.surfaceContainerLow,
            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.5f)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OnboardingFeatureRow(
                    icon = Icons.Outlined.FolderOpen,
                    title = stringResource(R.string.default_handler_folders_title),
                    body = stringResource(R.string.default_handler_folders_body),
                )
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
                OnboardingFeatureRow(
                    icon = Icons.Outlined.FolderZip,
                    title = stringResource(R.string.default_handler_archives_title),
                    body = stringResource(R.string.default_handler_archives_body),
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = cs.surfaceContainerHigh,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = null,
                    modifier = Modifier.padding(top = 1.dp).size(18.dp),
                    tint = cs.primary,
                )
                Text(
                    text = stringResource(R.string.default_handler_how_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        Text(
            text = stringResource(R.string.default_handler_picker_note),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
        )
    }
}

/** Step 3: Clean, modern "Open with" prompt setup card shown right after All files access is granted. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OpenWithOnboardingCard(
    stepNumber: Int,
    totalSteps: Int,
    promptLaunched: Boolean,
    onLaunchOpenWith: (Context) -> Unit,
    onOpenAppSettings: (Context) -> Unit,
    onContinue: () -> Unit,
    focusTrap: OnboardingFocusTrap? = null,
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val scrollState = rememberScrollState()
    val primaryFocus = remember { FocusRequester() }
    val continueFocus = remember { FocusRequester() }
    DisposableEffect(focusTrap, primaryFocus, continueFocus) {
        focusTrap?.firstRequester = primaryFocus
        focusTrap?.lastRequester = continueFocus
        onDispose {
            if (focusTrap?.firstRequester === primaryFocus) {
                focusTrap.firstRequester = null
                focusTrap.lastRequester = null
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { primaryFocus.requestFocus() } }

    Surface(
        modifier = Modifier
            .testTag(ONBOARDING_OPEN_WITH_TAG)
            .widthIn(max = 560.dp)
            .fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = cs.surface,
        tonalElevation = 4.dp,
        shadowElevation = 10.dp,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Box {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 24.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    OnboardingStepBadge(stringResource(R.string.onboarding_step_label, stepNumber, totalSteps))
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(cs.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = cs.onPrimaryContainer,
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.default_handler_title),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = cs.onSurface,
                    modifier = Modifier.semantics { heading() },
                )

                OpenWithSetupBody()

                Spacer(Modifier.height(2.dp))

                Button(
                    onClick = { onLaunchOpenWith(ctx) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .focusRequester(primaryFocus)
                        .focusRing(CircleShape),
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.default_handler_setup_button),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = { onOpenAppSettings(ctx) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(CircleShape),
                    ) {
                        Icon(Icons.Outlined.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.default_handler_app_settings),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (promptLaunched) {
                        OutlinedButton(
                            onClick = onContinue,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .focusRequester(continueFocus)
                                .focusRing(CircleShape),
                            shape = CircleShape,
                        ) {
                            Text(
                                text = stringResource(R.string.onboarding_continue_tour),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    } else {
                        TextButton(
                            onClick = onContinue,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .focusRequester(continueFocus)
                                .focusRing(CircleShape),
                        ) {
                            Text(
                                text = stringResource(R.string.onboarding_skip_for_now),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            VerticalScrollbar(scrollState, Modifier.align(Alignment.CenterEnd), tag = "onboardingOpenWith")
        }
    }
}

/** Step 4: Interactive dimmed scrim with a smoothly animated rounded-rectangle spotlight cutout and coachmark card. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpotlightOnboardingOverlay(
    state: OnboardingState,
    registry: SpotlightBoundsRegistry,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSkip: () -> Unit,
    focusTrap: OnboardingFocusTrap? = null,
) {
    val target = state.currentTarget ?: return
    val cs = MaterialTheme.colorScheme
    val isDark = LocalIsDarkTheme.current
    val density = LocalDensity.current
    val scrimInteraction = remember { MutableInteractionSource() }
    val skipFocus = remember { FocusRequester() }
    val cardPrimaryFocus = remember { FocusRequester() }
    val isLastStep = state.spotlightIndex >= state.totalSpotlightSteps - 1
    DisposableEffect(focusTrap, skipFocus, cardPrimaryFocus) {
        focusTrap?.firstRequester = skipFocus
        focusTrap?.lastRequester = cardPrimaryFocus
        onDispose {
            if (focusTrap?.lastRequester === cardPrimaryFocus) {
                focusTrap.firstRequester = null
                focusTrap.lastRequester = null
            }
        }
    }

    val stepRipple = remember { Animatable(0f) }
    LaunchedEffect(state.spotlightIndex) {
        runCatching { cardPrimaryFocus.requestFocus() }
        stepRipple.snapTo(0f)
        stepRipple.animateTo(1f, animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing))
    }
    BackHandler(enabled = true) { onSkip() }

    BoxWithConstraints(
        modifier = Modifier
            .testTag(ONBOARDING_SPOTLIGHT_TAG)
            .fillMaxSize()
            .semantics {
                isTraversalGroup = true
                traversalIndex = -100f
            }
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.Escape -> { onSkip(); true }
                    Key.DirectionRight -> { onNext(); true }
                    Key.DirectionLeft -> {
                        if (state.spotlightIndex > 0) onPrevious()
                        true
                    }
                    else -> false
                }
            },
    ) {
        val viewportW = with(density) { maxWidth.toPx() }
        val viewportH = with(density) { maxHeight.toPx() }
        val topInsetPx = WindowInsets.safeDrawing.getTop(density).toFloat()
        val bottomInsetPx = WindowInsets.safeDrawing.getBottom(density).toFloat()

        val maxAnchorH = with(density) {
            when (target) {
                SpotlightTarget.Tabs, SpotlightTarget.ViewModes -> 72.dp.toPx()
                // Unbounded (clipped to visible sidebar container) so multi-section areas like
                // Google Drive + OneDrive + Dropbox + Network & cloud are framed together in full.
                SpotlightTarget.PinnedFolders,
                SpotlightTarget.Locations,
                SpotlightTarget.NetworkStorage -> 0f
            }
        }
        val rawRect = registry.resolve(target, maxWidthPx = 0f, maxHeightPx = maxAnchorH)
        val frame = computeSpotlightFrame(
            target = rawRect,
            viewportWidth = viewportW,
            viewportHeight = viewportH,
            paddingPx = with(density) { 8.dp.toPx() },
            minSizePx = with(density) { 48.dp.toPx() },
            cornerRadiusPx = with(density) {
                when (target) {
                    SpotlightTarget.Tabs -> 14.dp.toPx()
                    SpotlightTarget.ViewModes -> 24.dp.toPx()
                    SpotlightTarget.PinnedFolders,
                    SpotlightTarget.Locations,
                    SpotlightTarget.NetworkStorage -> 16.dp.toPx()
                }
            },
            edgeInsetPx = with(density) { 4.dp.toPx() },
        )

        val fallbackLeft = viewportW * 0.5f
        val fallbackTop = viewportH * 0.35f
        val springSpec = spring<Float>(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy)
        val animLeft by animateFloatAsState(targetValue = frame?.left ?: fallbackLeft, animationSpec = springSpec, label = "spotLeft")
        val animTop by animateFloatAsState(targetValue = frame?.top ?: fallbackTop, animationSpec = springSpec, label = "spotTop")
        val animRight by animateFloatAsState(targetValue = frame?.right ?: fallbackLeft, animationSpec = springSpec, label = "spotRight")
        val animBottom by animateFloatAsState(targetValue = frame?.bottom ?: fallbackTop, animationSpec = springSpec, label = "spotBottom")
        val animCorner by animateFloatAsState(targetValue = frame?.cornerRadiusPx ?: 0f, animationSpec = springSpec, label = "spotCorner")

        val scrimColor = Color.Black.copy(alpha = if (isDark) 0.74f else 0.66f)
        val ringColor = cs.primary
        val ringStrokePx = with(density) { 2.5.dp.toPx() }
        val haloExpandPx = with(density) { 14.dp.toPx() }
        val rippleProgress = stepRipple.value

        // Sibling backdrop scrim consumes background clicks while rendering the rounded-rectangle spotlight cutout.
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .focusProperties { canFocus = false }
                .clickable(interactionSource = scrimInteraction, indication = null) { /* Consume backdrop clicks */ }
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
        ) {
            if (size.minDimension <= 0f) return@Canvas
            drawRect(color = scrimColor)
            val rectW = animRight - animLeft
            val rectH = animBottom - animTop
            if (rectW > 2f && rectH > 2f) {
                val topLeft = Offset(animLeft, animTop)
                val rectSize = Size(rectW, rectH)
                val corner = CornerRadius(animCorner, animCorner)
                // Punch a crisp rounded-rectangle cutout over the highlighted UI area.
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = topLeft,
                    size = rectSize,
                    cornerRadius = corner,
                    blendMode = BlendMode.Clear,
                )
                // Subtle soft outer halo framing the rounded-rectangle cutout.
                val haloPad = ringStrokePx * 1.5f
                drawRoundRect(
                    color = ringColor.copy(alpha = 0.24f),
                    topLeft = Offset(animLeft - haloPad, animTop - haloPad),
                    size = Size(rectW + haloPad * 2f, rectH + haloPad * 2f),
                    cornerRadius = CornerRadius(animCorner + haloPad, animCorner + haloPad),
                    style = Stroke(width = ringStrokePx * 2f),
                )
                // One-shot attention ripple when arriving at a new spotlight target.
                if (rippleProgress < 1f) {
                    val ripplePad = haloExpandPx * rippleProgress
                    drawRoundRect(
                        color = ringColor.copy(alpha = (1f - rippleProgress) * 0.5f),
                        topLeft = Offset(animLeft - ripplePad, animTop - ripplePad),
                        size = Size(rectW + ripplePad * 2f, rectH + ripplePad * 2f),
                        cornerRadius = CornerRadius(animCorner + ripplePad, animCorner + ripplePad),
                        style = Stroke(width = ringStrokePx),
                    )
                }
                // Crisp primary highlight border framing the spotlight rectangle.
                drawRoundRect(
                    color = ringColor,
                    topLeft = topLeft,
                    size = rectSize,
                    cornerRadius = corner,
                    style = Stroke(width = ringStrokePx),
                )
            }
        }

        val preferredCardWidthPx = with(density) { 368.dp.toPx() }
        val marginPx = with(density) { (if (maxWidth >= 600.dp) 24.dp else 16.dp).toPx() }
        val gapPx = with(density) { 20.dp.toPx() }
        val estCardHeightPx = with(density) { 260.dp.toPx() }
        val placement = computeSpotlightCardPlacement(
            spotlight = frame,
            viewportWidth = viewportW,
            viewportHeight = viewportH,
            cardWidthPx = preferredCardWidthPx,
            cardHeightPx = estCardHeightPx,
            marginPx = marginPx,
            gapPx = gapPx,
            topInsetPx = topInsetPx,
            bottomInsetPx = bottomInsetPx,
        )

        val cardWidthDp = with(density) { placement.width.toDp() }
        val cardMaxHeightDp = with(density) { placement.maxHeight.toDp() }
        val cardScroll = rememberScrollState()
        LaunchedEffect(state.spotlightIndex) { cardScroll.scrollTo(0) }

        val (icon, titleRes, bodyRes) = when (target) {
            SpotlightTarget.Tabs -> Triple(Icons.Outlined.Tab, R.string.onboarding_spot_tabs_title, R.string.onboarding_spot_tabs_body)
            SpotlightTarget.ViewModes -> Triple(Icons.AutoMirrored.Outlined.ViewQuilt, R.string.onboarding_spot_views_title, R.string.onboarding_spot_views_body)
            SpotlightTarget.PinnedFolders -> Triple(Icons.Outlined.PushPin, R.string.onboarding_spot_pins_title, R.string.onboarding_spot_pins_body)
            SpotlightTarget.Locations -> Triple(Icons.Outlined.Devices, R.string.onboarding_spot_locations_title, R.string.onboarding_spot_locations_body)
            SpotlightTarget.NetworkStorage -> Triple(Icons.Outlined.CloudQueue, R.string.onboarding_spot_network_title, R.string.onboarding_spot_network_body)
        }

        Surface(
            modifier = Modifier
                .offset { IntOffset(placement.left.roundToInt(), placement.top.roundToInt()) }
                .testTag(ONBOARDING_SPOTLIGHT_CARD_TAG)
                .width(cardWidthDp)
                .heightIn(max = cardMaxHeightDp),
            shape = RoundedCornerShape(24.dp),
            color = cs.surface,
            tonalElevation = 6.dp,
            shadowElevation = 12.dp,
            border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.35f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(cardScroll)
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(cs.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = cs.onPrimaryContainer)
                        }
                        OnboardingStepBadge(
                            stringResource(
                                R.string.onboarding_spotlight_counter,
                                state.spotlightIndex + 1,
                                state.totalSpotlightSteps,
                            ),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        repeat(state.totalSpotlightSteps) { idx ->
                            val active = idx == state.spotlightIndex
                            Box(
                                modifier = Modifier
                                    .size(width = if (active) 16.dp else 6.dp, height = 6.dp)
                                    .clip(CircleShape)
                                    .background(if (active) cs.primary else cs.outlineVariant),
                            )
                        }
                    }
                }

                Text(
                    text = stringResource(titleRes),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = cs.onSurface,
                    modifier = Modifier.semantics { heading() },
                )

                Text(
                    text = stringResource(bodyRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = onSkip,
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .focusRequester(skipFocus)
                            .focusRing(CircleShape),
                    ) {
                        Text(
                            stringResource(R.string.onboarding_spotlight_skip),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.spotlightIndex > 0) {
                            OutlinedButton(
                                onClick = onPrevious,
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(CircleShape),
                                shape = CircleShape,
                            ) {
                                Text(
                                    stringResource(R.string.onboarding_back),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Button(
                            onClick = onNext,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .focusRequester(cardPrimaryFocus)
                                .focusRing(CircleShape),
                            shape = CircleShape,
                        ) {
                            Text(
                                text = stringResource(if (isLastStep) R.string.onboarding_spotlight_done else R.string.onboarding_spotlight_next),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingStepBadge(text: String) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = cs.secondaryContainer,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = cs.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OnboardingFeatureRow(
    icon: ImageVector,
    title: String,
    body: String,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(cs.primaryContainer.copy(alpha = 0.7f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = cs.onPrimaryContainer,
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurface,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}
