// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.LocaleList
import android.util.Log
import android.util.Patterns
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import android.view.textclassifier.TextLinks
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.android.gms.tasks.Task
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.mlkit.genai.common.DownloadCallback
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.imagedescription.ImageDescriber
import com.google.mlkit.genai.imagedescription.ImageDescriberOptions
import com.google.mlkit.genai.imagedescription.ImageDescription
import com.google.mlkit.genai.imagedescription.ImageDescriptionRequest
import com.google.mlkit.genai.summarization.Summarization
import com.google.mlkit.genai.summarization.SummarizationRequest
import com.google.mlkit.genai.summarization.Summarizer
import com.google.mlkit.genai.summarization.SummarizerOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private inline fun <T> catchNonFatal(block: () -> T): T? =
  try {
    block()
  } catch (e: CancellationException) {
    throw e
  } catch (e: Error) {
    throw e
  } catch (_: Throwable) {
    null
  }

/**
 * Abstraction over Google ML Kit on-device vision, language, and AICore GenAI engines so UI and
 * ViewModel flows can be unit- and Robolectric-tested deterministically without Play Services IPC.
 */
interface QuickLookAiClient : Closeable {
  suspend fun checkFeatureAvailability(feature: QuickLookAiFeature): AiFeatureAvailability

  fun downloadFeatureModel(feature: QuickLookAiFeature): Flow<AiDownloadProgress>

  suspend fun prepareImageDescriber() {}

  suspend fun recognizeTextAndEntities(
    bitmap: Bitmap,
    locale: Locale = Locale.getDefault(),
  ): OcrExtractionResult

  suspend fun describeImage(bitmap: Bitmap, onPartialText: ((String) -> Unit)? = null): String

  suspend fun summarizeText(text: String, onPartialText: ((String) -> Unit)? = null): String

  override fun close()
}

internal fun classifyAiThrowable(t: Throwable): AiFailureClassification {
  var cur: Throwable? = t
  var depth = 0
  while (cur != null && depth++ < 8) {
    when (cur) {
      is GenAiException -> {
        val retryMs = runCatching { cur.retryDelay.toMillis() }.getOrNull()
        return QuickLookAiErrorClassifier.classifyCode(cur.errorCode, retryMs)
      }
      is QuickLookAiQuotaException -> {
        return QuickLookAiErrorClassifier.classifyCode(cur.errorCode, cur.retryDelayMillis)
      }
    }
    cur = cur.cause
  }
  return AiFailureClassification.ItemError
}

/**
 * Safe downsampled + EXIF-oriented bitmap loader for Quick Look OCR and Image Description:
 * - Opens local files with `LinkOption.NOFOLLOW_LINKS` in a single bounded read (eliminating
 *   multi-open TOCTOU symlink-swap races between header, EXIF, and pixel reads).
 * - Bounds `content://` provider reads with a 15s timeout and [MAX_IMAGE_FILE_BYTES] cap.
 * - Rejects pixel-flood decompression bombs exceeding [MAX_SOURCE_EDGE_PX] or [MAX_SOURCE_PIXELS].
 */
object QuickLookBitmapLoader {
  private const val DEFAULT_MAX_DIMENSION_PX = 1536
  private const val DECODE_TIMEOUT_MS = 15_000L
  internal const val MAX_IMAGE_FILE_BYTES: Int =
    40 * 1024 * 1024 // 40 MiB ceiling matching REMOTE_THUMB_MAX_IMAGE_BYTES
  internal const val MAX_SOURCE_EDGE_PX: Int = 32_768
  internal const val MAX_SOURCE_PIXELS: Long = 134_217_728L // 128 MP ceiling

  suspend fun decodeBitmap(
    context: Context,
    localFile: File?,
    contentUri: Uri?,
    maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
  ): Bitmap? =
    withContext(Dispatchers.IO) {
      withTimeoutOrNull(DECODE_TIMEOUT_MS) {
        val bytes =
          when {
            localFile != null -> readBoundedRegularFileNoFollow(localFile, MAX_IMAGE_FILE_BYTES)
            contentUri != null ->
              readBoundedContentUri(context.applicationContext, contentUri, MAX_IMAGE_FILE_BYTES)
            else -> null
          } ?: return@withTimeoutOrNull null
        decodeFromVerifiedBytes(bytes, maxDimensionPx)
      }
    }

  internal fun isAcceptableSourceDimensions(width: Int, height: Int): Boolean {
    if (width <= 0 || height <= 0) return false
    if (width > MAX_SOURCE_EDGE_PX || height > MAX_SOURCE_EDGE_PX) return false
    return width.toLong() * height.toLong() <= MAX_SOURCE_PIXELS
  }

  internal fun decodeFromVerifiedBytes(
    bytes: ByteArray,
    maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
  ): Bitmap? = catchNonFatal {
    if (bytes.isEmpty() || bytes.size > MAX_IMAGE_FILE_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (!isAcceptableSourceDimensions(bounds.outWidth, bounds.outHeight)) return null

    val decodeOpts =
      BitmapFactory.Options().apply {
        inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDimensionPx)
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
    val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
    if (raw.width <= 0 || raw.height <= 0) {
      raw.recycle()
      return null
    }
    val orientation =
      catchNonFatal {
        ByteArrayInputStream(bytes).use {
          ExifInterface(it)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
      } ?: ExifInterface.ORIENTATION_NORMAL
    transformBitmap(raw, orientation, maxDimensionPx)
  }

  private suspend fun readBoundedRegularFileNoFollow(file: File, maxBytes: Int): ByteArray? {
    val path = file.toPath()
    val attrs =
      catchNonFatal {
        Files.readAttributes(
          path,
          java.nio.file.attribute.BasicFileAttributes::class.java,
          LinkOption.NOFOLLOW_LINKS,
        )
      } ?: return null
    val declaredSize = attrs.size()
    if (!attrs.isRegularFile || attrs.isSymbolicLink || declaredSize !in 1L..maxBytes.toLong()) {
      return null
    }
    val expected = declaredSize.toInt()
    return catchNonFatal {
      Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ).use { inp ->
        readBoundedStreamWithCancel(inp, maxBytes, expectedSizeHint = expected)
      }
    }
  }

  private suspend fun readBoundedContentUri(context: Context, uri: Uri, maxBytes: Int): ByteArray? {
    if (uri.scheme?.lowercase(Locale.ROOT) != "content") return null
    return catchNonFatal {
      context.contentResolver.openInputStream(uri)?.use { inp ->
        readBoundedStreamWithCancel(inp, maxBytes, expectedSizeHint = -1)
      }
    }
  }

  private suspend fun readBoundedStreamWithCancel(
    input: InputStream,
    maxBytes: Int,
    expectedSizeHint: Int,
  ): ByteArray? {
    // Close the underlying stream immediately if the timeout or parent coroutine cancels so a
    // stalled read() unblocks.
    val cancelHandle =
      currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
        if (cause != null) {
          runCatching { input.close() }
        }
      }
    try {
      if (expectedSizeHint in 1..maxBytes) {
        val exact = ByteArray(expectedSizeHint)
        var offset = 0
        while (offset < exact.size) {
          currentCoroutineContext().ensureActive()
          val n = input.read(exact, offset, exact.size - offset)
          if (n < 0) break
          offset += n
        }
        if (offset == 0) return null
        // Check if the file grew past declared size while reading; fall back to bounded tail read
        // if so.
        if (offset == exact.size) {
          currentCoroutineContext().ensureActive()
          val extra = input.read()
          if (extra < 0) return exact
          if (exact.size >= maxBytes) return null
          val out = ByteArrayOutputStream(minOf(maxBytes, exact.size + 64 * 1024))
          out.write(exact, 0, offset)
          out.write(extra)
          val buf = ByteArray(64 * 1024)
          var total = offset + 1
          while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            if (n > maxBytes - total) return null
            out.write(buf, 0, n)
            total += n
          }
          return out.toByteArray()
        }
        return exact.copyOf(offset)
      }

      val out = ByteArrayOutputStream(minOf(64 * 1024, maxBytes))
      val buf = ByteArray(64 * 1024)
      var total = 0
      while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buf)
        if (n < 0) break
        if (n > maxBytes - total) {
          return null
        }
        out.write(buf, 0, n)
        total += n
      }
      return if (total > 0) out.toByteArray() else null
    } finally {
      cancelHandle?.dispose()
    }
  }

  private fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
    var sample = 1
    val cap = maxDim.coerceAtLeast(128)
    while ((width / sample) > cap * 2 || (height / sample) > cap * 2) {
      // Stop halving before the shorter edge collapses to 0 pixels on extreme aspect ratios.
      if ((width / (sample * 2)) < 1 || (height / (sample * 2)) < 1) break
      sample *= 2
    }
    return sample
  }

  private fun transformBitmap(src: Bitmap, exifOrientation: Int, maxDim: Int): Bitmap {
    val matrix = Matrix()
    when (exifOrientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
      ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
        matrix.setRotate(180f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.setRotate(90f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.setRotate(-90f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
    }
    val swapAxes =
      exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
        exifOrientation == ExifInterface.ORIENTATION_ROTATE_270 ||
        exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
        exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE
    val orientedW = if (swapAxes) src.height else src.width
    val orientedH = if (swapAxes) src.width else src.height
    val maxSide = maxOf(orientedW, orientedH)
    val minSide = minOf(orientedW, orientedH)
    if (maxSide > maxDim && maxSide > 0 && minSide > 0) {
      val minSafeScale = 1f / minSide.toFloat()
      val scale = (maxDim.toFloat() / maxSide.toFloat()).coerceAtLeast(minSafeScale)
      if (scale < 1f) {
        matrix.postScale(scale, scale)
      }
    }
    if (matrix.isIdentity) return src
    val transformed =
      try {
        Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
      } catch (t: Throwable) {
        if (!src.isRecycled) src.recycle()
        throw t
      }
    if (transformed !== src) {
      src.recycle()
    }
    return transformed
  }
}

/**
 * Production [QuickLookAiClient] backed exclusively by Google ML Kit, Android's built-in
 * [TextClassifier], and Android AICore:
 * - Unbundled Text Recognition v2 (`com.google.android.gms:play-services-mlkit-text-recognition`)
 * - Platform `TextClassificationManager` / `TextClassifier` + `Patterns` for local entity
 *   extraction (zero bundled native `.so` libraries, zero WorkManager/Room overhead, zero separate
 *   model downloads)
 * - GenAI Image Description via AICore (`com.google.mlkit:genai-image-description`)
 * - GenAI Summarization via AICore (`com.google.mlkit:genai-summarization`)
 */
class MlKitQuickLookAiClient(context: Context) : QuickLookAiClient {
  companion object {
    private const val MAX_ENTITY_SCAN_CHARS = 32_768
    private const val MAX_PATTERN_MATCHES_PER_KIND = 32

    internal fun buildImageDescriberOptions(context: Context): ImageDescriberOptions =
      // AutoValue in com.google.mlkit:genai-image-description:1.0.0-beta2 requires non-null
      // context;
      // the no-arg ImageDescriberOptions.builder().build() throws IllegalStateException("Missing
      // required properties: context").
      @Suppress("DEPRECATION")
      ImageDescriberOptions.builder(context.applicationContext ?: context).build()

    internal fun extractEntitiesOnDevice(
      context: Context,
      fullText: String,
      locale: Locale,
    ): List<ExtractedEntityShortcut> {
      if (fullText.isBlank()) return emptyList()
      val bounded =
        if (fullText.length > MAX_ENTITY_SCAN_CHARS) {
          fullText.substring(0, MAX_ENTITY_SCAN_CHARS)
        } else {
          fullText
        }
      val rawEntities = ArrayList<RawDetectedEntity>(16)

      // 1. Platform TextClassifier (API 28+, always on-device with zero bundled .so libs or
      // downloads).
      catchNonFatal {
        val tcm = context.getSystemService(TextClassificationManager::class.java)
        val classifier = tcm?.textClassifier
        if (classifier != null && classifier !== TextClassifier.NO_OP) {
          val config =
            TextClassifier.EntityConfig.Builder()
              .setIncludedTypes(
                listOf(
                  TextClassifier.TYPE_URL,
                  TextClassifier.TYPE_EMAIL,
                  TextClassifier.TYPE_PHONE,
                  TextClassifier.TYPE_ADDRESS,
                  TextClassifier.TYPE_DATE,
                  TextClassifier.TYPE_DATE_TIME,
                  TextClassifier.TYPE_FLIGHT_NUMBER,
                ),
              )
              .includeTypesFromTextClassifier(false)
              .build()
          val request =
            TextLinks.Request.Builder(bounded)
              .setDefaultLocales(LocaleList(locale))
              .setEntityConfig(config)
              .build()
          val textLinks = classifier.generateLinks(request)
          for (link in textLinks.links) {
            val start = link.start.coerceIn(0, bounded.length)
            val end = link.end.coerceIn(start, bounded.length)
            if (end <= start) continue
            val spanText = bounded.substring(start, end)
            for (i in 0 until link.entityCount) {
              when (link.getEntity(i)) {
                TextClassifier.TYPE_EMAIL ->
                  rawEntities += RawDetectedEntity(ExtractedEntityKind.Email, spanText)
                TextClassifier.TYPE_ADDRESS ->
                  rawEntities += RawDetectedEntity(ExtractedEntityKind.Address, spanText)
                TextClassifier.TYPE_PHONE ->
                  rawEntities += RawDetectedEntity(ExtractedEntityKind.Phone, spanText)
                TextClassifier.TYPE_URL ->
                  rawEntities += RawDetectedEntity(ExtractedEntityKind.Url, spanText)
                TextClassifier.TYPE_DATE,
                TextClassifier.TYPE_DATE_TIME ->
                  rawEntities += RawDetectedEntity(ExtractedEntityKind.DateTime, spanText)
                TextClassifier.TYPE_FLIGHT_NUMBER ->
                  rawEntities += RawDetectedEntity(ExtractedEntityKind.FlightNumber, spanText)
              }
            }
          }
        }
      }

      // 2. Deterministic local fallback for URLs, emails, and phone numbers when TextClassifier is
      // NO_OP or sparse.
      appendPatternMatches(bounded, Patterns.EMAIL_ADDRESS, ExtractedEntityKind.Email, rawEntities)
      appendPatternMatches(bounded, Patterns.WEB_URL, ExtractedEntityKind.Url, rawEntities)
      appendPatternMatches(bounded, Patterns.PHONE, ExtractedEntityKind.Phone, rawEntities)

      return QuickLookEntityMapper.mapEntities(rawEntities)
    }

    private fun appendPatternMatches(
      text: String,
      pattern: java.util.regex.Pattern,
      kind: ExtractedEntityKind,
      out: MutableList<RawDetectedEntity>,
    ) {
      val matcher = pattern.matcher(text)
      var count = 0
      while (count < MAX_PATTERN_MATCHES_PER_KIND && matcher.find()) {
        val matched = matcher.group().takeIf { it.isNotBlank() } ?: continue
        // Skip bare email domains already matched as email addresses.
        if (
          kind == ExtractedEntityKind.Url && matcher.start() > 0 && text[matcher.start() - 1] == '@'
        ) {
          continue
        }
        out += RawDetectedEntity(kind, matched)
        count++
      }
    }
  }

  private val appContext = context.applicationContext
  private val lock = Any()

  private var textRecognizer: TextRecognizer? = null
  private var imageDescriber: ImageDescriber? = null
  private var summarizer: Summarizer? = null
  private var closed = false

  private fun getOrCreateTextRecognizer(): TextRecognizer =
    synchronized(lock) {
      check(!closed) { "QuickLookAiClient is closed" }
      textRecognizer
        ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
          textRecognizer = it
        }
    }

  private fun getOrCreateImageDescriber(): ImageDescriber =
    synchronized(lock) {
      check(!closed) { "QuickLookAiClient is closed" }
      imageDescriber
        ?: ImageDescription.getClient(
            buildImageDescriberOptions(appContext),
          )
          .also {
            imageDescriber = it
          }
    }

  private fun getOrCreateSummarizer(): Summarizer =
    synchronized(lock) {
      check(!closed) { "QuickLookAiClient is closed" }
      summarizer
        ?: Summarization.getClient(
            SummarizerOptions.builder(appContext)
              .setInputType(SummarizerOptions.InputType.ARTICLE)
              .setOutputType(SummarizerOptions.OutputType.THREE_BULLETS)
              .setLanguage(SummarizerOptions.Language.ENGLISH)
              .setLongInputAutoTruncationEnabled(true)
              .build(),
          )
          .also {
            summarizer = it
          }
    }

  override suspend fun checkFeatureAvailability(
    feature: QuickLookAiFeature,
  ): AiFeatureAvailability =
    withContext(Dispatchers.IO) {
      when (feature) {
        QuickLookAiFeature.OcrAndEntities -> checkOcrAndEntitiesAvailability()
        QuickLookAiFeature.ImageDescription ->
          try {
            mapGenAiFeatureStatus(getOrCreateImageDescriber().checkFeatureStatus().awaitFuture())
          } catch (e: CancellationException) {
            throw e
          } catch (t: Throwable) {
            Log.w("QuickLookAi", "ImageDescription availability check failed", t)
            AiFeatureAvailability.Unavailable
          }
        QuickLookAiFeature.TextSummarization ->
          try {
            mapGenAiFeatureStatus(getOrCreateSummarizer().checkFeatureStatus().awaitFuture())
          } catch (e: CancellationException) {
            throw e
          } catch (t: Throwable) {
            Log.w("QuickLookAi", "TextSummarization availability check failed", t)
            AiFeatureAvailability.Unavailable
          }
      }
    }

  private suspend fun checkOcrAndEntitiesAvailability(): AiFeatureAvailability {
    val recognizer =
      catchNonFatal { getOrCreateTextRecognizer() } ?: return AiFeatureAvailability.Unavailable

    val ocrReady =
      try {
        ModuleInstall.getClient(appContext)
          .areModulesAvailable(recognizer)
          .awaitTask()
          .areModulesAvailable()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Error) {
        throw e
      } catch (_: Throwable) {
        return AiFeatureAvailability.Unavailable
      }

    return if (ocrReady) {
      AiFeatureAvailability.Available
    } else {
      AiFeatureAvailability.Downloadable
    }
  }

  private fun mapGenAiFeatureStatus(status: Int): AiFeatureAvailability =
    when (status) {
      FeatureStatus.AVAILABLE -> AiFeatureAvailability.Available
      FeatureStatus.DOWNLOADABLE -> AiFeatureAvailability.Downloadable
      FeatureStatus.DOWNLOADING -> AiFeatureAvailability.Downloading
      else -> AiFeatureAvailability.Unavailable
    }

  override fun downloadFeatureModel(feature: QuickLookAiFeature): Flow<AiDownloadProgress> =
    when (feature) {
      QuickLookAiFeature.OcrAndEntities -> downloadOcrAndEntityModels()
      QuickLookAiFeature.ImageDescription -> downloadGenAiModel(isImageDescriber = true)
      QuickLookAiFeature.TextSummarization -> downloadGenAiModel(isImageDescriber = false)
    }

  private fun downloadOcrAndEntityModels(): Flow<AiDownloadProgress> = flow {
    emit(AiDownloadProgress(bytesDownloaded = 0L, totalBytesToDownload = 0L, completed = false))
    val recognizer = getOrCreateTextRecognizer()
    val moduleClient = ModuleInstall.getClient(appContext)
    val alreadyAvailable =
      catchNonFatal {
        moduleClient.areModulesAvailable(recognizer).awaitTask().areModulesAvailable()
      } ?: false

    if (!alreadyAvailable) {
      installPlayServicesOcrModule(moduleClient, recognizer).collect { progress ->
        if (!progress.completed) {
          emit(progress)
        }
      }
    }
    emit(AiDownloadProgress(bytesDownloaded = 1L, totalBytesToDownload = 1L, completed = true))
  }

  private fun installPlayServicesOcrModule(
    moduleClient: com.google.android.gms.common.moduleinstall.ModuleInstallClient,
    recognizer: TextRecognizer,
  ): Flow<AiDownloadProgress> = callbackFlow {
    val listener = InstallStatusListener { update ->
      val info = update.progressInfo
      val downloaded = info?.bytesDownloaded ?: 0L
      val total = info?.totalBytesToDownload ?: 0L
      when (update.installState) {
        ModuleInstallStatusUpdate.InstallState.STATE_DOWNLOADING,
        ModuleInstallStatusUpdate.InstallState.STATE_PENDING,
        ModuleInstallStatusUpdate.InstallState.STATE_INSTALLING -> {
          trySend(AiDownloadProgress(downloaded, total, completed = false))
        }
        ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED -> {
          trySend(
            AiDownloadProgress(total.coerceAtLeast(1L), total.coerceAtLeast(1L), completed = true),
          )
          close()
        }
        ModuleInstallStatusUpdate.InstallState.STATE_CANCELED -> {
          close(CancellationException())
        }
        ModuleInstallStatusUpdate.InstallState.STATE_FAILED -> {
          close(IOException("Play Services (${update.errorCode})"))
        }
        else -> {
          close(IOException("Play Services (${update.installState})"))
        }
      }
    }
    val request = ModuleInstallRequest.newBuilder().addApi(recognizer).setListener(listener).build()

    moduleClient
      .installModules(request)
      .addOnSuccessListener { response ->
        if (response.areModulesAlreadyInstalled()) {
          trySend(AiDownloadProgress(1L, 1L, completed = true))
          close()
        }
      }
      .addOnFailureListener { err ->
        close(err)
      }

    awaitClose {
      runCatching { moduleClient.unregisterListener(listener) }
    }
  }

  private fun downloadGenAiModel(isImageDescriber: Boolean): Flow<AiDownloadProgress> =
    callbackFlow {
      var totalBytes = 0L
      val terminalDelivered = AtomicBoolean(false)
      val callback =
        object : DownloadCallback {
          override fun onDownloadStarted(bytesToDownload: Long) {
            totalBytes = bytesToDownload.coerceAtLeast(0L)
            trySend(
              AiDownloadProgress(
                bytesDownloaded = 0L,
                totalBytesToDownload = totalBytes,
                completed = false,
              ),
            )
          }

          override fun onDownloadProgress(totalBytesDownloaded: Long) {
            trySend(
              AiDownloadProgress(
                bytesDownloaded = totalBytesDownloaded.coerceAtLeast(0L),
                totalBytesToDownload = totalBytes,
                completed = false,
              ),
            )
          }

          override fun onDownloadCompleted() {
            if (terminalDelivered.compareAndSet(false, true)) {
              val doneTotal = totalBytes.coerceAtLeast(1L)
              trySend(AiDownloadProgress(doneTotal, doneTotal, completed = true))
              close()
            }
          }

          override fun onDownloadFailed(e: GenAiException) {
            if (terminalDelivered.compareAndSet(false, true)) {
              close(e)
            }
          }
        }

      val future: ListenableFuture<Void> =
        try {
          if (isImageDescriber) {
            getOrCreateImageDescriber().downloadFeature(callback)
          } else {
            getOrCreateSummarizer().downloadFeature(callback)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Error) {
          throw e
        } catch (err: Throwable) {
          close(err)
          return@callbackFlow
        }

      future.addListener(
        {
          try {
            future.get()
            if (terminalDelivered.compareAndSet(false, true)) {
              val doneTotal = totalBytes.coerceAtLeast(1L)
              trySend(AiDownloadProgress(doneTotal, doneTotal, completed = true))
              close()
            }
          } catch (e: ExecutionException) {
            if (terminalDelivered.compareAndSet(false, true)) {
              close(e.cause ?: e)
            }
          } catch (t: Throwable) {
            if (t !is CancellationException && terminalDelivered.compareAndSet(false, true)) {
              close(t)
            }
          }
        },
        MoreExecutors.directExecutor(),
      )

      awaitClose {
        runCatching { future.cancel(true) }
      }
    }

  override suspend fun recognizeTextAndEntities(
    bitmap: Bitmap,
    locale: Locale,
  ): OcrExtractionResult =
    withContext(Dispatchers.IO) {
      val imgW = bitmap.width.coerceAtLeast(1)
      val imgH = bitmap.height.coerceAtLeast(1)
      val recognizer = getOrCreateTextRecognizer()
      val visionText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitTask()
      val fullText =
        QuickLookPromptSanitizer.sanitizeModelOutput(
          visionText.text,
          maxChars = QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
        )
      val blocks =
        ArrayList<String>(
          minOf(visionText.textBlocks.size, QuickLookPromptSanitizer.MAX_OCR_BLOCKS),
        )
      val spatialLines = ArrayList<OcrTextLine>()
      var totalBlockChars = 0
      var totalLineChars = 0
      for (block in visionText.textBlocks) {
        if (
          blocks.size >= QuickLookPromptSanitizer.MAX_OCR_BLOCKS &&
            spatialLines.size >= QuickLookPromptSanitizer.MAX_OCR_LINES
        ) {
          break
        }
        val remainingBlockBudget =
          (QuickLookPromptSanitizer.MAX_OCR_TOTAL_CHARS - totalBlockChars).coerceAtMost(
            QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
          )
        val cleanBlock =
          if (blocks.size < QuickLookPromptSanitizer.MAX_OCR_BLOCKS && remainingBlockBudget > 0) {
            QuickLookPromptSanitizer.sanitizeModelOutput(
              block.text,
              maxChars = remainingBlockBudget,
            )
          } else {
            ""
          }
        if (cleanBlock.isNotEmpty()) {
          blocks += cleanBlock
          totalBlockChars += cleanBlock.length
        }
        val blockLines = block.lines
        if (blockLines.isNotEmpty()) {
          for (line in blockLines) {
            if (spatialLines.size >= QuickLookPromptSanitizer.MAX_OCR_LINES) break
            val remainingLineBudget =
              (QuickLookPromptSanitizer.MAX_OCR_TOTAL_CHARS - totalLineChars).coerceAtMost(
                QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
              )
            if (remainingLineBudget <= 0) break
            val cleanLine =
              QuickLookPromptSanitizer.stripInvisibleAndControlChars(
                raw = line.text,
                maxChars = remainingLineBudget,
                preserveNewlines = false,
              )
            val box = line.boundingBox ?: block.boundingBox
            if (cleanLine.isNotEmpty() && box != null && box.width() > 0 && box.height() > 0) {
              val left = (box.left.toFloat() / imgW.toFloat()).coerceIn(0f, 0.99f)
              val top = (box.top.toFloat() / imgH.toFloat()).coerceIn(0f, 0.99f)
              val right = (box.right.toFloat() / imgW.toFloat()).coerceIn(left + 0.01f, 1f)
              val bottom = (box.bottom.toFloat() / imgH.toFloat()).coerceIn(top + 0.01f, 1f)
              spatialLines +=
                OcrTextLine(
                  text = cleanLine,
                  leftFraction = left,
                  topFraction = top,
                  rightFraction = right,
                  bottomFraction = bottom,
                  angleDegrees = line.angle,
                )
              totalLineChars += cleanLine.length
            }
          }
        } else if (spatialLines.size < QuickLookPromptSanitizer.MAX_OCR_LINES) {
          val remainingLineBudget =
            (QuickLookPromptSanitizer.MAX_OCR_TOTAL_CHARS - totalLineChars).coerceAtMost(
              QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
            )
          val box = block.boundingBox
          val cleanSingle =
            if (remainingLineBudget > 0) {
              QuickLookPromptSanitizer.stripInvisibleAndControlChars(
                raw = cleanBlock,
                maxChars = remainingLineBudget,
                preserveNewlines = false,
              )
            } else {
              ""
            }
          if (cleanSingle.isNotEmpty() && box != null && box.width() > 0 && box.height() > 0) {
            val left = (box.left.toFloat() / imgW.toFloat()).coerceIn(0f, 0.99f)
            val top = (box.top.toFloat() / imgH.toFloat()).coerceIn(0f, 0.99f)
            val right = (box.right.toFloat() / imgW.toFloat()).coerceIn(left + 0.01f, 1f)
            val bottom = (box.bottom.toFloat() / imgH.toFloat()).coerceIn(top + 0.01f, 1f)
            spatialLines +=
              OcrTextLine(
                text = cleanSingle,
                leftFraction = left,
                topFraction = top,
                rightFraction = right,
                bottomFraction = bottom,
              )
            totalLineChars += cleanSingle.length
          }
        }
      }
      if (fullText.isEmpty()) {
        return@withContext OcrExtractionResult(
          fullText = "",
          blocks = emptyList(),
          entities = emptyList(),
          imageWidthPx = imgW,
          imageHeightPx = imgH,
          lines = emptyList(),
        )
      }

      val entities = extractEntitiesOnDevice(appContext, fullText, locale)
      OcrExtractionResult(
        fullText = fullText,
        blocks = blocks,
        entities = entities,
        imageWidthPx = imgW,
        imageHeightPx = imgH,
        lines =
          OcrSpatialLayout.resolveDisplayLines(
            OcrExtractionResult(
              fullText = fullText,
              blocks = blocks,
              entities = emptyList(),
              imageWidthPx = imgW,
              imageHeightPx = imgH,
              lines = spatialLines,
            ),
          ),
      )
    }

  override suspend fun prepareImageDescriber() {
    withContext(Dispatchers.IO) {
      try {
        getOrCreateImageDescriber().prepareInferenceEngine().awaitFuture()
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        Log.w("QuickLookAi", "ImageDescriber warmup skipped", t)
      }
    }
  }

  override suspend fun describeImage(bitmap: Bitmap, onPartialText: ((String) -> Unit)?): String =
    withContext(Dispatchers.IO) {
      val describer = getOrCreateImageDescriber()
      val request = ImageDescriptionRequest.builder(bitmap).build()
      val future =
        if (onPartialText != null) {
          val sb = StringBuilder()
          describer.runInference(request) { chunk ->
            val clean =
              synchronized(sb) {
                if (sb.length < QuickLookPromptSanitizer.MAX_GENAI_OUTPUT_CHARS * 2) {
                  sb.append(chunk)
                }
                QuickLookPromptSanitizer.sanitizeModelOutput(sb.toString())
              }
            onPartialText(clean)
          }
        } else {
          describer.runInference(request)
        }
      QuickLookPromptSanitizer.sanitizeModelOutput(future.awaitFuture().description)
    }

  override suspend fun summarizeText(text: String, onPartialText: ((String) -> Unit)?): String =
    withContext(Dispatchers.IO) {
      val sanitizedInput = QuickLookPromptSanitizer.sanitizeTextForSummarization(text)
      if (sanitizedInput.isBlank()) return@withContext ""
      val client = getOrCreateSummarizer()
      val request = SummarizationRequest.builder(sanitizedInput).build()
      val future =
        if (onPartialText != null) {
          val sb = StringBuilder()
          client.runInference(request) { chunk ->
            val clean =
              synchronized(sb) {
                if (sb.length < QuickLookPromptSanitizer.MAX_GENAI_OUTPUT_CHARS * 2) {
                  sb.append(chunk)
                }
                QuickLookPromptSanitizer.sanitizeModelOutput(sb.toString())
              }
            onPartialText(clean)
          }
        } else {
          client.runInference(request)
        }
      QuickLookPromptSanitizer.sanitizeModelOutput(future.awaitFuture().summary)
    }

  override fun close() {
    synchronized(lock) {
      closed = true
      textRecognizer?.let { runCatching { it.close() } }
      textRecognizer = null
      imageDescriber?.let { runCatching { it.close() } }
      imageDescriber = null
      summarizer?.let { runCatching { it.close() } }
      summarizer = null
    }
  }
}

internal suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
  addOnCompleteListener { completed ->
    val err = completed.exception
    when {
      completed.isCanceled -> cont.cancel()
      err != null -> cont.resumeWithException(err)
      else -> cont.resume(completed.result)
    }
  }
}

internal suspend fun <T> ListenableFuture<T>.awaitFuture(): T =
  suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel(true) }
    addListener(
      {
        try {
          cont.resume(get())
        } catch (e: ExecutionException) {
          cont.resumeWithException(e.cause ?: e)
        } catch (e: java.util.concurrent.CancellationException) {
          cont.cancel(e)
        } catch (t: Throwable) {
          cont.resumeWithException(t)
        }
      },
      MoreExecutors.directExecutor(),
    )
  }
