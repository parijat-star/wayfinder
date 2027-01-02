// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.graphics.Bitmap
import com.droid.wayfinder.data.AiCacheKey
import com.droid.wayfinder.data.AiDownloadProgress
import com.droid.wayfinder.data.AiFailureClassification
import com.droid.wayfinder.data.AiFeatureAvailability
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.OcrExtractionResult
import com.droid.wayfinder.data.OcrSpatialLayout
import com.droid.wayfinder.data.QuickLookAiCache
import com.droid.wayfinder.data.QuickLookAiClient
import com.droid.wayfinder.data.QuickLookAiFeature
import com.droid.wayfinder.data.QuickLookAiSupport
import com.droid.wayfinder.data.QuickLookAiTarget
import com.droid.wayfinder.data.QuickLookFilenameSuggester
import com.droid.wayfinder.data.QuickLookPromptSanitizer
import com.droid.wayfinder.data.classifyAiThrowable
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class QuickLookAiAction {
  RecognizeText,
  DescribeImage,
  SuggestRename,
  SummarizeDocument,
}

sealed interface SuggestedRenameOutcome {
  data class Ready(val suggestedName: String) : SuggestedRenameOutcome

  data object NeedsModelDownload : SuggestedRenameOutcome

  data object Unavailable : SuggestedRenameOutcome

  data class Failed(val detail: String) : SuggestedRenameOutcome
}

data class PendingBatchAiRename(
  val dir: String,
  val items: List<FileEntry>,
  val needsModelDownload: Boolean = false,
)

enum class BatchAiRenameStopReason {
  Completed,
  Cancelled,
  QuotaExceeded,
  BackgroundBlocked,
  ModelUnavailable,
}

data class BatchAiRenameResult(
  val renamedPairs: List<Pair<String, String>>,
  val totalCount: Int,
  val skippedCount: Int,
  val unchangedCount: Int,
  val stopReason: BatchAiRenameStopReason,
  val retryDelayMinutes: Long? = null,
)

sealed interface QuickLookAiPanelState {
  data object Hidden : QuickLookAiPanelState

  data class ConfirmDownload(
    val feature: QuickLookAiFeature,
    val pendingAction: QuickLookAiAction,
  ) : QuickLookAiPanelState

  data class DownloadingModel(
    val feature: QuickLookAiFeature,
    val pendingAction: QuickLookAiAction,
    val progress: AiDownloadProgress = AiDownloadProgress(),
  ) : QuickLookAiPanelState

  data class Running(
    val action: QuickLookAiAction,
    val partialText: String? = null,
  ) : QuickLookAiPanelState

  data class OcrReady(
    val result: OcrExtractionResult,
  ) : QuickLookAiPanelState

  data class DescriptionReady(
    val description: String,
    val canSuggestRename: Boolean,
  ) : QuickLookAiPanelState

  data class SummaryReady(
    val summary: String,
  ) : QuickLookAiPanelState

  data object EmptyDocument : QuickLookAiPanelState

  data class Error(
    val action: QuickLookAiAction,
    val detail: String,
  ) : QuickLookAiPanelState
}

data class QuickLookAiUiState(
  val aiFeaturesEnabled: Boolean = false,
  val activePath: String? = null,
  val target: QuickLookAiTarget = QuickLookAiTarget.Unsupported,
  val ocrSupported: Boolean = true,
  val imageGenAiSupported: Boolean = false,
  val textSummarizationSupported: Boolean = false,
  val canRenameActiveEntry: Boolean = false,
  val menuExpanded: Boolean = false,
  val panel: QuickLookAiPanelState = QuickLookAiPanelState.Hidden,
  val pendingBatchRename: PendingBatchAiRename? = null,
) {
  val availableActions: List<QuickLookAiAction>
    get() {
      if (!aiFeaturesEnabled) return emptyList()
      return when (target) {
        QuickLookAiTarget.Image ->
          buildList {
            if (ocrSupported) {
              add(QuickLookAiAction.RecognizeText)
            }
            if (imageGenAiSupported) {
              add(QuickLookAiAction.DescribeImage)
              if (canRenameActiveEntry) {
                add(QuickLookAiAction.SuggestRename)
              }
            }
          }
        QuickLookAiTarget.Text ->
          if (textSummarizationSupported) {
            listOf(QuickLookAiAction.SummarizeDocument)
          } else {
            emptyList()
          }
        QuickLookAiTarget.Unsupported -> emptyList()
      }
    }

  val isSparkleVisible: Boolean
    get() = availableActions.isNotEmpty()

  val isPanelOpen: Boolean
    get() = panel != QuickLookAiPanelState.Hidden
}

/**
 * Coordinates Quick Look on-device AI actions, AICore capability gating, Google Play Services model
 * download prompts, and temporary description/summary caching across Describe and Rename.
 */
class QuickLookAiController(
  private val scope: CoroutineScope,
  private val client: QuickLookAiClient,
  private val cache: QuickLookAiCache = QuickLookAiCache(),
  initialEnabled: Boolean = false,
  private val syncAcrossWindows: Boolean = false,
  private val canThumbnail: (FileEntry) -> Boolean,
  private val isWritableForRename: (FileEntry) -> Boolean,
  private val loadImageBitmap: suspend (FileEntry) -> Bitmap?,
  private val loadTextContent: suspend (FileEntry) -> String?,
  private val activeLocaleProvider: () -> Locale,
  private val existingNamesInParentDir: suspend (FileEntry) -> Collection<String>,
  private val openRenameDialog: (path: String, suggestedName: String) -> Unit,
  private val unreadableTargetMessage: () -> String = { "Unreadable file" },
  private val serviceUnavailableMessage: () -> String = { "Unavailable" },
) : Closeable {
  companion object {
    const val LARGE_BATCH_QUOTA_WARNING_THRESHOLD = 15
    private const val MAX_BUSY_RETRIES_PER_IMAGE = 2
  }

  /** Optional seam for tests to avoid real wall-clock sleep during AICore BUSY backoff tests. */
  internal var busyRetryDelayMapper: (Long) -> Long = { it }

  private class InFlightDescription(
    @Volatile var key: AiCacheKey,
    val deferred: Deferred<String>,
    val waiters: AtomicInteger = AtomicInteger(0),
  )

  private val _state = MutableStateFlow(QuickLookAiUiState(aiFeaturesEnabled = initialEnabled))
  val state: StateFlow<QuickLookAiUiState> = _state.asStateFlow()

  @Volatile private var currentEntry: FileEntry? = null
  private var activeJob: Job? = null
  private var batchProbeJob: Job? = null
  private var enabledSyncJob: Job? = null
  private var ocrProbeJob: Job? = null
  private var imageProbeJob: Job? = null
  private var textProbeJob: Job? = null
  private var probedOcr = false
  private var probedImageGenAi = false
  private var probedTextSummarization = false

  private val descriptionMutex = Mutex()
  private var inFlightDescription: InFlightDescription? = null

  init {
    if (initialEnabled) {
      probeAllGenAiCapabilitiesIfNeeded()
    }
    if (syncAcrossWindows) {
      enabledSyncJob = scope.launch {
        SharedUi.aiFeaturesEnabled.collect { enabled ->
          applyEnabledState(enabled)
        }
      }
    }
  }

  fun setAiFeaturesEnabled(enabled: Boolean) {
    applyEnabledState(enabled)
    if (syncAcrossWindows) {
      SharedUi.setAiFeaturesEnabled(enabled)
    }
  }

  fun invalidateCachePaths(paths: Collection<String>) {
    cache.invalidatePaths(paths)
  }

  fun clearCache() {
    cache.clear()
  }

  private fun applyEnabledState(enabled: Boolean) {
    if (_state.value.aiFeaturesEnabled == enabled) return
    if (!enabled) {
      activeJob?.cancel()
      activeJob = null
      batchProbeJob?.cancel()
      batchProbeJob = null
      cancelInFlightDescription()
      ocrProbeJob?.cancel()
      ocrProbeJob = null
      imageProbeJob?.cancel()
      imageProbeJob = null
      textProbeJob?.cancel()
      textProbeJob = null
      cache.clear()
      _state.update {
        it.copy(
          aiFeaturesEnabled = false,
          menuExpanded = false,
          panel = QuickLookAiPanelState.Hidden,
          pendingBatchRename = null,
        )
      }
    } else {
      _state.update { it.copy(aiFeaturesEnabled = true) }
      probeAllGenAiCapabilitiesIfNeeded()
    }
  }

  fun onEntryChanged(entry: FileEntry?) {
    if (entry == null) {
      activeJob?.cancel()
      activeJob = null
      cancelInFlightDescription()
      currentEntry = null
      _state.update {
        it.copy(
          activePath = null,
          target = QuickLookAiTarget.Unsupported,
          canRenameActiveEntry = false,
          menuExpanded = false,
          panel = QuickLookAiPanelState.Hidden,
        )
      }
      return
    }

    val target = QuickLookAiSupport.classify(entry, canPreviewRemoteImage = canThumbnail(entry))
    val writable = isWritableForRename(entry)
    val samePath = currentEntry?.path == entry.path
    currentEntry = entry

    if (!samePath) {
      activeJob?.cancel()
      activeJob = null
      cancelInFlightDescription()
    }

    _state.update { prev ->
      prev.copy(
        activePath = entry.path,
        target = target,
        canRenameActiveEntry = writable,
        menuExpanded = if (samePath) prev.menuExpanded else false,
        panel =
          if (samePath) {
            val p = prev.panel
            if (p is QuickLookAiPanelState.DescriptionReady) p.copy(canSuggestRename = writable)
            else p
          } else {
            QuickLookAiPanelState.Hidden
          },
      )
    }

    ensureCapabilitiesProbed(target)
  }

  private fun probeAllGenAiCapabilitiesIfNeeded() {
    ensureCapabilitiesProbed(QuickLookAiTarget.Image)
    ensureCapabilitiesProbed(QuickLookAiTarget.Text)
  }

  private fun ensureCapabilitiesProbed(target: QuickLookAiTarget) {
    if (!_state.value.aiFeaturesEnabled) return
    if (target == QuickLookAiTarget.Image && !probedOcr && ocrProbeJob?.isActive != true) {
      ocrProbeJob = scope.launch {
        try {
          val status = client.checkFeatureAvailability(QuickLookAiFeature.OcrAndEntities)
          probedOcr = true
          _state.update { it.copy(ocrSupported = status != AiFeatureAvailability.Unavailable) }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Throwable) {
          _state.update { it.copy(ocrSupported = false) }
        }
      }
    }
    if (target == QuickLookAiTarget.Image && !probedImageGenAi && imageProbeJob?.isActive != true) {
      imageProbeJob = scope.launch {
        try {
          val status = client.checkFeatureAvailability(QuickLookAiFeature.ImageDescription)
          probedImageGenAi = true
          _state.update {
            it.copy(imageGenAiSupported = status != AiFeatureAvailability.Unavailable)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Throwable) {
          _state.update { it.copy(imageGenAiSupported = false) }
        }
      }
    }
    if (
      target == QuickLookAiTarget.Text && !probedTextSummarization && textProbeJob?.isActive != true
    ) {
      textProbeJob = scope.launch {
        try {
          val status = client.checkFeatureAvailability(QuickLookAiFeature.TextSummarization)
          probedTextSummarization = true
          _state.update {
            it.copy(textSummarizationSupported = status != AiFeatureAvailability.Unavailable)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Throwable) {
          _state.update { it.copy(textSummarizationSupported = false) }
        }
      }
    }
  }

  fun setMenuExpanded(expanded: Boolean) {
    if (!_state.value.aiFeaturesEnabled) {
      _state.update { it.copy(menuExpanded = false) }
      return
    }
    _state.update { it.copy(menuExpanded = expanded && it.isSparkleVisible) }
  }

  fun dismissPanel() {
    activeJob?.cancel()
    activeJob = null
    _state.update { it.copy(panel = QuickLookAiPanelState.Hidden) }
  }

  fun onFileRenamed(oldPath: String, newPath: String) {
    cache.remapPath(oldPath, newPath)
    inFlightDescription?.let { flight ->
      if (flight.key.path == oldPath) {
        flight.key = flight.key.copy(path = newPath)
      }
    }
    val cur = currentEntry
    if (cur != null && cur.path == oldPath) {
      val newName = FsPath.name(newPath)
      currentEntry = cur.copy(path = newPath, name = newName, isHidden = newName.startsWith("."))
    }
    _state.update { prev ->
      if (prev.activePath == oldPath) prev.copy(activePath = newPath) else prev
    }
  }

  fun triggerAction(action: QuickLookAiAction) {
    if (!_state.value.aiFeaturesEnabled) return
    val entry = currentEntry ?: return
    _state.update { it.copy(menuExpanded = false) }

    val cacheKey = cacheKeyOf(entry)
    when (action) {
      QuickLookAiAction.RecognizeText -> {
        cache.getOcrResult(cacheKey)?.let { cached ->
          _state.update { it.copy(panel = QuickLookAiPanelState.OcrReady(cached)) }
          return
        }
      }
      QuickLookAiAction.DescribeImage -> {
        cache.getImageDescription(cacheKey)?.let { cached ->
          _state.update {
            it.copy(
              panel =
                QuickLookAiPanelState.DescriptionReady(
                  description = cached,
                  canSuggestRename = isWritableForRename(entry),
                ),
            )
          }
          return
        }
      }
      QuickLookAiAction.SuggestRename -> {
        if (!isWritableForRename(entry)) return
        cache.getImageDescription(cacheKey)?.let { cached ->
          activeJob?.cancel()
          activeJob = scope.launch {
            presentSuggestedRename(entry, cached)
          }
          return
        }
      }
      QuickLookAiAction.SummarizeDocument -> {
        cache.getTextSummary(cacheKey)?.let { cached ->
          _state.update { it.copy(panel = QuickLookAiPanelState.SummaryReady(cached)) }
          return
        }
      }
    }

    val requiredFeature = featureForAction(action)
    activeJob?.cancel()
    activeJob = scope.launch {
      try {
        val availability = client.checkFeatureAvailability(requiredFeature)
        when (availability) {
          AiFeatureAvailability.Unavailable -> {
            when (requiredFeature) {
              QuickLookAiFeature.ImageDescription -> {
                _state.update {
                  it.copy(
                    imageGenAiSupported = false,
                    panel = QuickLookAiPanelState.Hidden,
                  )
                }
              }
              QuickLookAiFeature.TextSummarization -> {
                _state.update {
                  it.copy(
                    textSummarizationSupported = false,
                    panel = QuickLookAiPanelState.Hidden,
                  )
                }
              }
              QuickLookAiFeature.OcrAndEntities -> {
                _state.update {
                  it.copy(
                    ocrSupported = false,
                    panel = QuickLookAiPanelState.Error(action, serviceUnavailableMessage()),
                  )
                }
              }
            }
          }
          AiFeatureAvailability.Downloadable -> {
            _state.update {
              it.copy(
                panel =
                  QuickLookAiPanelState.ConfirmDownload(
                    feature = requiredFeature,
                    pendingAction = action,
                  ),
              )
            }
          }
          AiFeatureAvailability.Downloading -> {
            startModelDownloadAndExecute(requiredFeature, action, entry)
          }
          AiFeatureAvailability.Available -> {
            executeActionNow(action, entry)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        _state.update {
          it.copy(
            panel =
              QuickLookAiPanelState.Error(action, QuickLookPromptSanitizer.sanitizeErrorDetail(t)),
          )
        }
      }
    }
  }

  fun confirmModelDownload() {
    if (!_state.value.aiFeaturesEnabled) return
    val currentPanel = _state.value.panel as? QuickLookAiPanelState.ConfirmDownload ?: return
    val entry = currentEntry ?: return
    activeJob?.cancel()
    activeJob = scope.launch {
      try {
        startModelDownloadAndExecute(currentPanel.feature, currentPanel.pendingAction, entry)
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        _state.update {
          it.copy(
            panel =
              QuickLookAiPanelState.Error(
                action = currentPanel.pendingAction,
                detail = QuickLookPromptSanitizer.sanitizeErrorDetail(t),
              ),
          )
        }
      }
    }
  }

  private suspend fun startModelDownloadAndExecute(
    feature: QuickLookAiFeature,
    pendingAction: QuickLookAiAction,
    entry: FileEntry,
  ) {
    _state.update {
      it.copy(
        panel =
          QuickLookAiPanelState.DownloadingModel(
            feature = feature,
            pendingAction = pendingAction,
            progress = AiDownloadProgress(),
          ),
      )
    }
    client.downloadFeatureModel(feature).collect { progress ->
      _state.update { prev ->
        if (prev.activePath == entry.path) {
          prev.copy(
            panel =
              QuickLookAiPanelState.DownloadingModel(
                feature = feature,
                pendingAction = pendingAction,
                progress = progress,
              ),
          )
        } else {
          prev
        }
      }
    }
    if (currentEntry?.path != entry.path) return
    executeActionNow(pendingAction, entry)
  }

  private suspend fun executeActionNow(action: QuickLookAiAction, entry: FileEntry) {
    if (currentEntry?.path != entry.path) return
    _state.update { it.copy(panel = QuickLookAiPanelState.Running(action)) }

    val key = cacheKeyOf(entry)
    when (action) {
      QuickLookAiAction.RecognizeText -> {
        val bitmap = loadImageBitmap(entry) ?: throw IOException(unreadableTargetMessage())
        val ocr =
          try {
            sanitizeOcrResult(client.recognizeTextAndEntities(bitmap, activeLocaleProvider()))
          } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
          }
        if (_state.value.aiFeaturesEnabled) {
          cache.putOcrResult(key, ocr)
        }
        if (_state.value.aiFeaturesEnabled && currentEntry?.path == entry.path) {
          _state.update { it.copy(panel = QuickLookAiPanelState.OcrReady(ocr)) }
        }
      }
      QuickLookAiAction.DescribeImage -> {
        val desc =
          getOrGenerateImageDescription(entry) { partial ->
            val cleanPartial = QuickLookPromptSanitizer.sanitizeModelOutput(partial)
            if (_state.value.aiFeaturesEnabled && currentEntry?.path == entry.path) {
              _state.update { prev ->
                if (prev.panel is QuickLookAiPanelState.Running) {
                  prev.copy(
                    panel = QuickLookAiPanelState.Running(action, partialText = cleanPartial),
                  )
                } else {
                  prev
                }
              }
            }
          }
        val activeNow = currentEntry
        if (_state.value.aiFeaturesEnabled && activeNow != null && activeNow.path == entry.path) {
          _state.update {
            it.copy(
              panel =
                QuickLookAiPanelState.DescriptionReady(
                  description = desc,
                  canSuggestRename = isWritableForRename(activeNow),
                ),
            )
          }
        }
      }
      QuickLookAiAction.SuggestRename -> {
        val desc = getOrGenerateImageDescription(entry)
        val activeNow = currentEntry
        if (_state.value.aiFeaturesEnabled && activeNow != null && activeNow.path == entry.path) {
          _state.update { it.copy(panel = QuickLookAiPanelState.Hidden) }
          presentSuggestedRename(activeNow, desc)
        }
      }
      QuickLookAiAction.SummarizeDocument -> {
        val rawText = loadTextContent(entry) ?: throw IOException(unreadableTargetMessage())
        val cleanInput = QuickLookPromptSanitizer.sanitizeTextForSummarization(rawText)
        if (cleanInput.isBlank()) {
          if (_state.value.aiFeaturesEnabled && currentEntry?.path == entry.path) {
            _state.update { it.copy(panel = QuickLookAiPanelState.EmptyDocument) }
          }
          return
        }
        val summary =
          QuickLookPromptSanitizer.sanitizeModelOutput(
            runInteractiveWithBusyRetry {
              client.summarizeText(cleanInput) { partial ->
                val cleanPartial = QuickLookPromptSanitizer.sanitizeModelOutput(partial)
                if (_state.value.aiFeaturesEnabled && currentEntry?.path == entry.path) {
                  _state.update { prev ->
                    if (prev.panel is QuickLookAiPanelState.Running) {
                      prev.copy(
                        panel = QuickLookAiPanelState.Running(action, partialText = cleanPartial),
                      )
                    } else {
                      prev
                    }
                  }
                }
              }
            },
          )
        if (_state.value.aiFeaturesEnabled) {
          cache.putTextSummary(key, summary)
        }
        if (_state.value.aiFeaturesEnabled && currentEntry?.path == entry.path) {
          _state.update { it.copy(panel = QuickLookAiPanelState.SummaryReady(summary)) }
        }
      }
    }
  }

  private fun sanitizeOcrResult(raw: OcrExtractionResult): OcrExtractionResult {
    val cleanFull =
      QuickLookPromptSanitizer.sanitizeModelOutput(
        raw.fullText,
        maxChars = QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
      )
    val cleanBlocks =
      ArrayList<String>(minOf(raw.blocks.size, QuickLookPromptSanitizer.MAX_OCR_BLOCKS))
    var blockChars = 0
    for (block in raw.blocks) {
      if (cleanBlocks.size >= QuickLookPromptSanitizer.MAX_OCR_BLOCKS) break
      val budget =
        (QuickLookPromptSanitizer.MAX_OCR_TOTAL_CHARS - blockChars).coerceAtMost(
          QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
        )
      if (budget <= 0) break
      val sanitized = QuickLookPromptSanitizer.sanitizeModelOutput(block, maxChars = budget)
      if (sanitized.isNotEmpty()) {
        cleanBlocks += sanitized
        blockChars += sanitized.length
      }
    }
    val cappedLines =
      if (raw.lines.size > QuickLookPromptSanitizer.MAX_OCR_LINES) {
        raw.lines.take(QuickLookPromptSanitizer.MAX_OCR_LINES)
      } else {
        raw.lines
      }
    val intermediate =
      OcrExtractionResult(
        fullText = cleanFull,
        blocks = cleanBlocks,
        entities = raw.entities,
        imageWidthPx = raw.imageWidthPx,
        imageHeightPx = raw.imageHeightPx,
        lines = cappedLines,
      )
    return intermediate.copy(lines = OcrSpatialLayout.resolveDisplayLines(intermediate))
  }

  private suspend fun getOrGenerateImageDescription(
    entry: FileEntry,
    onPartial: ((String) -> Unit)? = null,
  ): String {
    val key = cacheKeyOf(entry)
    cache.getImageDescription(key)?.let {
      return it
    }

    val flight = descriptionMutex.withLock {
      cache.getImageDescription(key)?.let { cached ->
        return@withLock InFlightDescription(key, scope.async { cached }).also {
          it.waiters.incrementAndGet()
        }
      }
      val existing = inFlightDescription
      if (existing != null && existing.key == key && existing.deferred.isActive) {
        existing.waiters.incrementAndGet()
        return@withLock existing
      }
      lateinit var holder: InFlightDescription
      val created =
        scope.async(Dispatchers.IO) {
          val bmp = loadImageBitmap(entry) ?: throw IOException(unreadableTargetMessage())
          val generated =
            try {
              QuickLookPromptSanitizer.sanitizeModelOutput(
                runInteractiveWithBusyRetry { client.describeImage(bmp, onPartial) },
              )
            } finally {
              if (!bmp.isRecycled) bmp.recycle()
            }
          if (_state.value.aiFeaturesEnabled) {
            val finalKey = holder.key
            cache.putImageDescription(finalKey, generated)
            if (finalKey != key) {
              cache.putImageDescription(key, generated)
            }
          }
          generated
        }
      holder =
        InFlightDescription(key, created).also {
          it.waiters.incrementAndGet()
          inFlightDescription = it
        }
      holder
    }

    return try {
      flight.deferred.await()
    } catch (e: CancellationException) {
      if (flight.waiters.decrementAndGet() <= 0) {
        flight.deferred.cancel()
      }
      throw e
    } finally {
      withContext(NonCancellable) {
        descriptionMutex.withLock {
          if (inFlightDescription === flight && !flight.deferred.isActive) {
            inFlightDescription = null
          }
        }
      }
    }
  }

  private fun cancelInFlightDescription() {
    val existing = inFlightDescription
    inFlightDescription = null
    existing?.deferred?.cancel()
  }

  internal fun tryBuildCachedRenameSuggestionImmediate(
    entry: FileEntry,
    siblingNames: Collection<String>,
  ): String? {
    if (!_state.value.aiFeaturesEnabled || !isWritableForRename(entry)) return null
    val cached = cache.getImageDescription(cacheKeyOf(entry)) ?: return null
    return QuickLookFilenameSuggester.suggest(
      description = cached,
      originalName = entry.name,
      existingNamesInDir = siblingNames,
    )
  }

  internal suspend fun computeSuggestedRenameForEntry(entry: FileEntry): SuggestedRenameOutcome {
    if (!_state.value.aiFeaturesEnabled || !isWritableForRename(entry)) {
      return SuggestedRenameOutcome.Unavailable
    }
    val key = cacheKeyOf(entry)
    cache.getImageDescription(key)?.let { cached ->
      val siblings = runCatching { existingNamesInParentDir(entry) }.getOrDefault(emptyList())
      return SuggestedRenameOutcome.Ready(
        QuickLookFilenameSuggester.suggest(
          description = cached,
          originalName = entry.name,
          existingNamesInDir = siblings,
        ),
      )
    }
    return try {
      when (client.checkFeatureAvailability(QuickLookAiFeature.ImageDescription)) {
        AiFeatureAvailability.Unavailable -> {
          _state.update { it.copy(imageGenAiSupported = false) }
          SuggestedRenameOutcome.Unavailable
        }
        AiFeatureAvailability.Downloadable,
        AiFeatureAvailability.Downloading -> SuggestedRenameOutcome.NeedsModelDownload
        AiFeatureAvailability.Available -> {
          val desc = getOrGenerateImageDescription(entry)
          val siblings = runCatching { existingNamesInParentDir(entry) }.getOrDefault(emptyList())
          SuggestedRenameOutcome.Ready(
            QuickLookFilenameSuggester.suggest(
              description = desc,
              originalName = entry.name,
              existingNamesInDir = siblings,
            ),
          )
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (t: Throwable) {
      SuggestedRenameOutcome.Failed(QuickLookPromptSanitizer.sanitizeErrorDetail(t))
    }
  }

  fun requestBatchAiRename(dir: String, items: List<FileEntry>) {
    if (!_state.value.aiFeaturesEnabled || !_state.value.imageGenAiSupported) return
    if (!QuickLookAiSupport.isStrictImageBatch(items, canThumbnail, isWritableForRename)) return
    val pending = PendingBatchAiRename(dir = dir, items = items, needsModelDownload = false)
    _state.update { it.copy(pendingBatchRename = pending) }
    batchProbeJob?.cancel()
    batchProbeJob = scope.launch {
      try {
        val status = client.checkFeatureAvailability(QuickLookAiFeature.ImageDescription)
        _state.update { prev ->
          val cur = prev.pendingBatchRename
          if (cur !== pending) return@update prev
          when (status) {
            AiFeatureAvailability.Unavailable ->
              prev.copy(
                imageGenAiSupported = false,
                pendingBatchRename = null,
              )
            AiFeatureAvailability.Downloadable,
            AiFeatureAvailability.Downloading ->
              prev.copy(pendingBatchRename = cur.copy(needsModelDownload = true))
            AiFeatureAvailability.Available -> prev
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        // Keep confirmation dialog open; execution will re-check availability cleanly.
      }
    }
  }

  fun dismissBatchAiRenamePrompt() {
    batchProbeJob?.cancel()
    batchProbeJob = null
    _state.update { it.copy(pendingBatchRename = null) }
  }

  internal fun consumePendingBatchAiRename(): PendingBatchAiRename? {
    batchProbeJob?.cancel()
    batchProbeJob = null
    val cur = _state.value.pendingBatchRename ?: return null
    _state.update { it.copy(pendingBatchRename = null) }
    return cur
  }

  /**
   * Sequentially generates on-device image descriptions and renames each image incrementally in
   * [pending], respecting AICore quota (`PER_APP_BATTERY_USE_QUOTA_EXCEEDED`), short-term `BUSY`
   * backoff, foreground-only enforcement (`BACKGROUND_USE_BLOCKED`), and live Cancel (`✕`)
   * requests.
   */
  internal suspend fun executeBatchAiRename(
    pending: PendingBatchAiRename,
    resolveSiblingsInDir: suspend (dirPath: String) -> Collection<String>,
    renameOnDisk: suspend (entry: FileEntry, targetName: String) -> String?,
    onItemRenamed: (oldPath: String, newPath: String) -> Unit,
    onDownloadProgress: (AiDownloadProgress) -> Unit,
    onItemProgress: (doneItems: Int, totalItems: Int, currentLabel: String) -> Unit,
  ): BatchAiRenameResult {
    val items = pending.items
    val total = items.size
    if (!_state.value.aiFeaturesEnabled || total < 2) {
      return BatchAiRenameResult(emptyList(), total, 0, 0, BatchAiRenameStopReason.ModelUnavailable)
    }

    val availability =
      try {
        client.checkFeatureAvailability(QuickLookAiFeature.ImageDescription)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        AiFeatureAvailability.Unavailable
      }

    when (availability) {
      AiFeatureAvailability.Unavailable -> {
        _state.update { it.copy(imageGenAiSupported = false) }
        return BatchAiRenameResult(
          emptyList(),
          total,
          0,
          0,
          BatchAiRenameStopReason.ModelUnavailable,
        )
      }
      AiFeatureAvailability.Downloadable,
      AiFeatureAvailability.Downloading -> {
        client.downloadFeatureModel(QuickLookAiFeature.ImageDescription).collect { prog ->
          currentCoroutineContext().ensureActive()
          if (!_state.value.aiFeaturesEnabled) {
            throw CancellationException("AI features disabled during download")
          }
          onDownloadProgress(prog)
        }
      }
      AiFeatureAvailability.Available -> Unit
    }

    if (!_state.value.aiFeaturesEnabled) {
      throw CancellationException("AI features disabled")
    }

    val needsInference = items.any { cache.getImageDescription(cacheKeyOf(it)) == null }
    if (needsInference) {
      client.prepareImageDescriber()
    }

    val liveSiblingsByParent = HashMap<String, LinkedHashSet<String>>()
    suspend fun siblingsForParent(parentDir: String): LinkedHashSet<String> {
      val normParent = FsPath.normalize(parentDir)
      liveSiblingsByParent[normParent]?.let {
        return it
      }
      val fetched = runCatching { resolveSiblingsInDir(normParent) }.getOrDefault(emptyList())
      return LinkedHashSet<String>(fetched.size + total)
        .apply {
          addAll(fetched)
          items.forEach { item ->
            if (FsPath.normalize(FsPath.parent(item.path) ?: pending.dir) == normParent) {
              add(item.name)
            }
          }
        }
        .also { liveSiblingsByParent[normParent] = it }
    }

    val renamedPairs = ArrayList<Pair<String, String>>(total)
    var skippedCount = 0
    var unchangedCount = 0
    var stopReason = BatchAiRenameStopReason.Completed
    var retryDelayMinutes: Long? = null

    try {
      for (index in items.indices) {
        currentCoroutineContext().ensureActive()
        if (!_state.value.aiFeaturesEnabled) {
          if (renamedPairs.isEmpty()) {
            throw CancellationException("AI features disabled")
          }
          stopReason = BatchAiRenameStopReason.Cancelled
          break
        }
        val entry = items[index]
        onItemProgress(index, total, "${entry.name} (${index + 1}/$total)")

        if (!isWritableForRename(entry)) {
          skippedCount++
          continue
        }

        val key = cacheKeyOf(entry)
        var description = cache.getImageDescription(key)
        if (description == null) {
          val bitmap = loadImageBitmap(entry)
          if (bitmap == null) {
            skippedCount++
            continue
          }
          val generatedOutcome =
            try {
              describeImageWithBusyBackoff(bitmap)
            } finally {
              if (!bitmap.isRecycled) bitmap.recycle()
            }
          when (generatedOutcome) {
            is BatchDescribeOutcome.Success -> {
              description = generatedOutcome.description
              if (_state.value.aiFeaturesEnabled) {
                cache.putImageDescription(key, description)
              }
            }
            is BatchDescribeOutcome.QuotaExceeded -> {
              stopReason = BatchAiRenameStopReason.QuotaExceeded
              retryDelayMinutes = generatedOutcome.retryDelayMinutes
              break
            }
            BatchDescribeOutcome.BackgroundBlocked -> {
              stopReason = BatchAiRenameStopReason.BackgroundBlocked
              break
            }
            BatchDescribeOutcome.SkippedItem -> {
              skippedCount++
              continue
            }
          }
        }

        if (!QuickLookFilenameSuggester.isUsableDescriptionForBatchRename(description)) {
          skippedCount++
          continue
        }

        val parentDir = FsPath.parent(entry.path) ?: pending.dir
        val liveSiblings = siblingsForParent(parentDir)
        val suggestedName =
          QuickLookFilenameSuggester.suggest(
            description = description,
            originalName = entry.name,
            existingNamesInDir = liveSiblings,
          )
        if (suggestedName.equals(entry.name, ignoreCase = true)) {
          unchangedCount++
          continue
        }

        currentCoroutineContext().ensureActive()
        if (!_state.value.aiFeaturesEnabled) {
          if (renamedPairs.isEmpty()) {
            throw CancellationException("AI features disabled")
          }
          stopReason = BatchAiRenameStopReason.Cancelled
          break
        }

        val newPath =
          try {
            renameOnDisk(entry, suggestedName)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Throwable) {
            null
          }
        if (newPath != null) {
          liveSiblings.remove(entry.name)
          liveSiblings.add(FsPath.name(newPath))
          renamedPairs += entry.path to newPath
          onItemRenamed(entry.path, newPath)
        } else {
          skippedCount++
        }
        onItemProgress(index + 1, total, "${entry.name} (${index + 1}/$total)")
      }
    } catch (e: CancellationException) {
      if (renamedPairs.isEmpty()) throw e
      stopReason = BatchAiRenameStopReason.Cancelled
    }

    return BatchAiRenameResult(
      renamedPairs = renamedPairs,
      totalCount = total,
      skippedCount = skippedCount,
      unchangedCount = unchangedCount,
      stopReason = stopReason,
      retryDelayMinutes = retryDelayMinutes,
    )
  }

  private suspend fun <T> runInteractiveWithBusyRetry(block: suspend () -> T): T {
    return try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (t: Throwable) {
      val classified = classifyAiThrowable(t)
      if (classified is AiFailureClassification.Busy) {
        val waitMs = busyRetryDelayMapper(classified.retryDelayMs)
        if (waitMs > 0L) delay(waitMs)
        block()
      } else {
        throw t
      }
    }
  }

  private sealed interface BatchDescribeOutcome {
    data class Success(val description: String) : BatchDescribeOutcome

    data class QuotaExceeded(val retryDelayMinutes: Long?) : BatchDescribeOutcome

    data object BackgroundBlocked : BatchDescribeOutcome

    data object SkippedItem : BatchDescribeOutcome
  }

  private suspend fun describeImageWithBusyBackoff(bitmap: Bitmap): BatchDescribeOutcome {
    var attempt = 0
    while (true) {
      currentCoroutineContext().ensureActive()
      try {
        val raw = client.describeImage(bitmap)
        val clean = QuickLookPromptSanitizer.sanitizeModelOutput(raw)
        return if (clean.isEmpty()) BatchDescribeOutcome.SkippedItem
        else BatchDescribeOutcome.Success(clean)
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        when (val classified = classifyAiThrowable(t)) {
          is AiFailureClassification.QuotaExceeded -> {
            return BatchDescribeOutcome.QuotaExceeded(classified.retryDelayMinutes)
          }
          AiFailureClassification.BackgroundBlocked -> {
            return BatchDescribeOutcome.BackgroundBlocked
          }
          is AiFailureClassification.Busy -> {
            if (attempt >= MAX_BUSY_RETRIES_PER_IMAGE) {
              return BatchDescribeOutcome.QuotaExceeded(retryDelayMinutes = null)
            }
            val backoffMs =
              (classified.retryDelayMs * (1L shl attempt)).coerceAtMost(
                com.droid.wayfinder.data.QuickLookAiErrorClassifier.MAX_BUSY_BACKOFF_MS,
              )
            val waitMs = busyRetryDelayMapper(backoffMs)
            if (waitMs > 0L) delay(waitMs)
            attempt++
          }
          AiFailureClassification.ItemError -> {
            return BatchDescribeOutcome.SkippedItem
          }
        }
      }
    }
  }

  private suspend fun presentSuggestedRename(entry: FileEntry, description: String) {
    val siblings = runCatching { existingNamesInParentDir(entry) }.getOrDefault(emptyList())
    if (currentEntry?.path != entry.path) return
    val suggested =
      QuickLookFilenameSuggester.suggest(
        description = description,
        originalName = entry.name,
        existingNamesInDir = siblings,
      )
    openRenameDialog(entry.path, suggested)
  }

  private fun featureForAction(action: QuickLookAiAction): QuickLookAiFeature =
    when (action) {
      QuickLookAiAction.RecognizeText -> QuickLookAiFeature.OcrAndEntities
      QuickLookAiAction.DescribeImage,
      QuickLookAiAction.SuggestRename -> QuickLookAiFeature.ImageDescription
      QuickLookAiAction.SummarizeDocument -> QuickLookAiFeature.TextSummarization
    }

  private fun cacheKeyOf(entry: FileEntry): AiCacheKey =
    AiCacheKey(path = entry.path, size = entry.size, modified = entry.modified)

  override fun close() {
    enabledSyncJob?.cancel()
    enabledSyncJob = null
    batchProbeJob?.cancel()
    batchProbeJob = null
    activeJob?.cancel()
    activeJob = null
    cancelInFlightDescription()
    ocrProbeJob?.cancel()
    ocrProbeJob = null
    imageProbeJob?.cancel()
    imageProbeJob = null
    textProbeJob?.cancel()
    textProbeJob = null
    cache.clear()
    runCatching { client.close() }
  }
}
