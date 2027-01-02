// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale

enum class QuickLookAiTarget {
  Unsupported,
  Image,
  Text,
}

enum class AiFeatureAvailability {
  Unavailable,
  Downloadable,
  Downloading,
  Available,
}

enum class QuickLookAiFeature {
  OcrAndEntities,
  ImageDescription,
  TextSummarization,
}

data class AiDownloadProgress(
  val bytesDownloaded: Long = 0L,
  val totalBytesToDownload: Long = 0L,
  val completed: Boolean = false,
) {
  val fraction: Float?
    get() =
      if (totalBytesToDownload > 0L) {
        (bytesDownloaded.toDouble() / totalBytesToDownload.toDouble()).toFloat().coerceIn(0f, 1f)
      } else {
        null
      }
}

enum class ExtractedEntityKind {
  Email,
  Address,
  Phone,
  Url,
  DateTime,
  FlightNumber,
  TrackingNumber,
  Money,
  Iban,
  Isbn,
}

sealed interface EntityShortcutTarget {
  data class SendEmail(val email: String, val uriString: String) : EntityShortcutTarget

  data class OpenMap(val query: String, val uriString: String) : EntityShortcutTarget

  data class DialPhone(val dialNumber: String, val uriString: String) : EntityShortcutTarget

  data class OpenWebUrl(val url: String) : EntityShortcutTarget

  data class AddCalendarEvent(val timestampMillis: Long, val titleHint: String) :
    EntityShortcutTarget

  data object CopyOnly : EntityShortcutTarget
}

data class RawDetectedEntity(
  val kind: ExtractedEntityKind,
  val rawText: String,
  val timestampMillis: Long? = null,
)

data class ExtractedEntityShortcut(
  val kind: ExtractedEntityKind,
  val displayText: String,
  val copyText: String,
  val target: EntityShortcutTarget,
)

/**
 * A single recognized line of text positioned in normalized `[0f, 1f]` coordinates relative to the
 * EXIF-oriented source bitmap (`imageWidthPx x imageHeightPx`).
 */
data class OcrTextLine(
  val text: String,
  val leftFraction: Float,
  val topFraction: Float,
  val rightFraction: Float,
  val bottomFraction: Float,
  val angleDegrees: Float = 0f,
) {
  val widthFraction: Float
    get() = (rightFraction - leftFraction).coerceAtLeast(0.01f)

  val heightFraction: Float
    get() = (bottomFraction - topFraction).coerceAtLeast(0.01f)
}

data class OcrExtractionResult(
  val fullText: String,
  val blocks: List<String>,
  val entities: List<ExtractedEntityShortcut>,
  val imageWidthPx: Int = 0,
  val imageHeightPx: Int = 0,
  val lines: List<OcrTextLine> = emptyList(),
)

/**
 * Pure geometry helpers mapping normalized `[0f, 1f]` ML Kit OCR line boxes onto Quick Look's
 * centered `ContentScale.Fit` image viewport for Circle-to-Search-style direct in-image selection.
 */
object OcrSpatialLayout {
  data class FittedImageRect(
    val leftPx: Float,
    val topPx: Float,
    val widthPx: Float,
    val heightPx: Float,
  )

  fun computeFittedImageRect(
    containerWidthPx: Float,
    containerHeightPx: Float,
    paddingPx: Float,
    imageWidthPx: Int,
    imageHeightPx: Int,
  ): FittedImageRect {
    val safePad = paddingPx.coerceAtLeast(0f)
    val availW = (containerWidthPx - 2f * safePad).coerceAtLeast(1f)
    val availH = (containerHeightPx - 2f * safePad).coerceAtLeast(1f)
    if (imageWidthPx <= 0 || imageHeightPx <= 0) {
      return FittedImageRect(safePad, safePad, availW, availH)
    }
    val scale = minOf(availW / imageWidthPx.toFloat(), availH / imageHeightPx.toFloat())
    val fittedW = (imageWidthPx.toFloat() * scale).coerceAtLeast(1f)
    val fittedH = (imageHeightPx.toFloat() * scale).coerceAtLeast(1f)
    val left = safePad + (availW - fittedW) / 2f
    val top = safePad + (availH - fittedH) / 2f
    return FittedImageRect(leftPx = left, topPx = top, widthPx = fittedW, heightPx = fittedH)
  }

  fun resolveDisplayLines(result: OcrExtractionResult): List<OcrTextLine> {
    if (result.lines.isNotEmpty()) {
      val cleaned =
        result.lines.mapNotNull { raw ->
          val cleanText =
            QuickLookPromptSanitizer.stripInvisibleAndControlChars(
              raw = raw.text,
              maxChars = QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
              preserveNewlines = false,
            )
          if (cleanText.isEmpty()) return@mapNotNull null
          val l = raw.leftFraction.coerceIn(0f, 0.99f)
          val t = raw.topFraction.coerceIn(0f, 0.99f)
          val r = raw.rightFraction.coerceIn(l + 0.01f, 1f)
          val b = raw.bottomFraction.coerceIn(t + 0.01f, 1f)
          OcrTextLine(
            text = cleanText,
            leftFraction = l,
            topFraction = t,
            rightFraction = r,
            bottomFraction = b,
            angleDegrees =
              if (raw.angleDegrees.isFinite()) raw.angleDegrees.coerceIn(-45f, 45f) else 0f,
          )
        }
      return sortReadingOrder(cleaned)
    }

    if (result.fullText.isBlank()) return emptyList()
    val rawRows =
      result.fullText
        .lines()
        .map {
          QuickLookPromptSanitizer.stripInvisibleAndControlChars(
            raw = it,
            maxChars = QuickLookPromptSanitizer.MAX_OCR_OUTPUT_CHARS,
            preserveNewlines = false,
          )
        }
        .filter { it.isNotEmpty() }
    if (rawRows.isEmpty()) return emptyList()
    val count = rawRows.size
    val usableTop = 0.10f
    val usableSpan = 0.80f
    val step = (usableSpan / count.toFloat()).coerceIn(0.035f, 0.10f)
    val lineH = (step * 0.76f).coerceIn(0.028f, 0.075f)
    return rawRows.mapIndexed { idx, rowText ->
      val top = (usableTop + idx * step).coerceAtMost(0.95f)
      val bottom = (top + lineH).coerceAtMost(0.99f)
      OcrTextLine(
        text = rowText,
        leftFraction = 0.08f,
        topFraction = top,
        rightFraction = 0.92f,
        bottomFraction = bottom,
      )
    }
  }

  private fun sortReadingOrder(lines: List<OcrTextLine>): List<OcrTextLine> {
    if (lines.size <= 1) return lines
    val byVertical =
      lines.sortedWith(
        compareBy<OcrTextLine>(
          { (it.topFraction + it.bottomFraction) * 0.5f },
          { it.leftFraction },
        ),
      )
    val rows = ArrayList<ArrayList<OcrTextLine>>()
    var currentRow = ArrayList<OcrTextLine>()
    var anchorMidY = 0f
    var anchorHeight = 0f
    for (line in byVertical) {
      val midY = (line.topFraction + line.bottomFraction) * 0.5f
      if (currentRow.isEmpty()) {
        currentRow.add(line)
        anchorMidY = midY
        anchorHeight = line.heightFraction
      } else {
        val threshold = minOf(anchorHeight, line.heightFraction) * 0.55f
        if (kotlin.math.abs(midY - anchorMidY) <= threshold) {
          currentRow.add(line)
        } else {
          rows.add(currentRow)
          currentRow = ArrayList<OcrTextLine>().apply { add(line) }
          anchorMidY = midY
          anchorHeight = line.heightFraction
        }
      }
    }
    if (currentRow.isNotEmpty()) {
      rows.add(currentRow)
    }
    val out = ArrayList<OcrTextLine>(lines.size)
    val horizontalOrder = compareBy<OcrTextLine>({ it.leftFraction }, { it.topFraction })
    for (row in rows) {
      row.sortWith(horizontalOrder)
      out.addAll(row)
    }
    return out
  }
}

data class AiCacheKey(
  val path: String,
  val size: Long,
  val modified: Long,
)

/**
 * Structured classification of AICore / ML Kit GenAI runtime errors for batch and interactive
 * retries.
 */
sealed interface AiFailureClassification {
  data class QuotaExceeded(val retryDelayMinutes: Long? = null) : AiFailureClassification

  data class Busy(val retryDelayMs: Long = 1_500L) : AiFailureClassification

  data object BackgroundBlocked : AiFailureClassification

  data object ItemError : AiFailureClassification
}

/**
 * Lightweight exception carrying an AICore `GenAiException.ErrorCode` and optional retry delay so
 * unit and UI tests can deterministically exercise quota/busy/background handling.
 */
class QuickLookAiQuotaException(
  val errorCode: Int,
  val retryDelayMillis: Long? = null,
  message: String? = null,
) : Exception(message ?: "AICore error $errorCode")

object QuickLookAiErrorClassifier {
  const val ERROR_CODE_BUSY = 9
  const val ERROR_CODE_PER_APP_BATTERY_USE_QUOTA_EXCEEDED = 27
  const val ERROR_CODE_BACKGROUND_USE_BLOCKED = 30
  const val DEFAULT_BUSY_BACKOFF_MS = 1_500L
  const val MIN_BUSY_BACKOFF_MS = 1_000L
  const val MAX_BUSY_BACKOFF_MS = 8_000L

  fun classifyCode(errorCode: Int, retryDelayMillis: Long? = null): AiFailureClassification =
    when (errorCode) {
      ERROR_CODE_PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> {
        val mins =
          retryDelayMillis?.takeIf { it > 0L }?.let { ((it + 59_999L) / 60_000L).coerceAtLeast(1L) }
        AiFailureClassification.QuotaExceeded(retryDelayMinutes = mins)
      }
      ERROR_CODE_BUSY -> {
        val delay =
          retryDelayMillis?.takeIf { it > 0L }?.coerceIn(MIN_BUSY_BACKOFF_MS, MAX_BUSY_BACKOFF_MS)
            ?: DEFAULT_BUSY_BACKOFF_MS
        AiFailureClassification.Busy(retryDelayMs = delay)
      }
      ERROR_CODE_BACKGROUND_USE_BLOCKED -> AiFailureClassification.BackgroundBlocked
      else -> AiFailureClassification.ItemError
    }
}

/**
 * Hardens untrusted document inputs before GenAI summarization and untrusted model outputs (OCR,
 * Image Description, Text Summarization) before UI rendering, clipboard copy, or rename planning:
 * - Strips invisible LLM prompt-injection / ASCII-smuggling Unicode Tag characters
 *   (`U+E0000..U+E007F`), variation-selector supplements, bidi spoofing overrides, zero-width
 *   joiners/spaces, interlinear annotations, and ANSI/C0/C1 terminal escape sequences.
 * - Rejects binary files masquerading under text extensions (NUL bytes or malformed byte streams).
 * - Bounds summarization input to [MAX_SUMMARIZATION_INPUT_CHARS] so AICore Binder IPC never hits
 *   Android's 1 MiB shared Parcel buffer ceiling (`TransactionTooLargeException`).
 */
object QuickLookPromptSanitizer {
  /** ~8,000 tokens (>2x Gemini Nano context window) and <= 64 KiB UTF-16 over AICore Binder IPC. */
  const val MAX_SUMMARIZATION_INPUT_CHARS: Int = 32_000
  const val MAX_GENAI_OUTPUT_CHARS: Int = 8_192
  const val MAX_OCR_OUTPUT_CHARS: Int = 64_000
  const val MAX_OCR_BLOCKS: Int = 512
  const val MAX_OCR_LINES: Int = 2_000
  const val MAX_OCR_TOTAL_CHARS: Int = 256 * 1024
  private const val MAX_ERROR_DETAIL_CHARS: Int = 140
  private val INTERNAL_PATH_REGEX = Regex("""(?:/data/|/mnt/|/proc/|/sys/)[^\s,:;)]*""")

  /**
   * Validates and sanitizes raw document bytes `[0, length)` for on-device text summarization.
   * Returns `null` if the byte stream contains NUL bytes or excessive invalid UTF-8 / binary
   * control bytes (binary masquerading as `.txt`), and returns `""` when the file contains only
   * whitespace or invisible characters.
   */
  fun sanitizeDocumentForSummarization(rawBytes: ByteArray, length: Int = rawBytes.size): String? {
    val safeLen = length.coerceIn(0, rawBytes.size)
    if (safeLen == 0) return ""

    // Reject binary payloads containing NUL bytes (UTF-16/ELF/PE/ZIP/SQLite masquerading as .txt).
    for (i in 0 until safeLen) {
      if (rawBytes[i].toInt() == 0) return null
    }

    val decoded = decodeUtf8Replacing(rawBytes, safeLen)
    if (decoded.isEmpty()) return ""

    // Reject binary streams with >5% UTF-8 replacement characters or non-whitespace C0 control
    // bytes.
    var badCount = 0
    var totalSampled = 0
    var idx = 0
    while (idx < decoded.length) {
      val cp = decoded.codePointAt(idx)
      idx += Character.charCount(cp)
      totalSampled++
      if (cp == 0xFFFD || (cp < 0x20 && cp != '\n'.code && cp != '\r'.code && cp != '\t'.code)) {
        badCount++
      }
    }
    if (totalSampled > 0 && badCount * 20 > totalSampled) {
      return null
    }

    return stripInvisibleAndControlChars(
      raw = decoded,
      maxChars = MAX_SUMMARIZATION_INPUT_CHARS,
      preserveNewlines = true,
    )
  }

  /** Sanitizes an already-decoded [String] input before passing it to `Summarizer`. */
  fun sanitizeTextForSummarization(raw: String): String =
    stripInvisibleAndControlChars(
      raw = raw,
      maxChars = MAX_SUMMARIZATION_INPUT_CHARS,
      preserveNewlines = true,
    )

  /** Sanitizes untrusted model output (GenAI summary, image description, or OCR text). */
  fun sanitizeModelOutput(raw: String?, maxChars: Int = MAX_GENAI_OUTPUT_CHARS): String {
    if (raw.isNullOrEmpty()) return ""
    return stripInvisibleAndControlChars(
      raw = raw,
      maxChars = maxChars.coerceAtLeast(1),
      preserveNewlines = true,
    )
  }

  /**
   * Redacts internal app/OS paths and strips control characters from user-visible error messages.
   */
  fun sanitizeErrorDetail(error: Throwable): String {
    val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    val redacted = INTERNAL_PATH_REGEX.replace(raw, "<path>")
    val singleLine =
      stripInvisibleAndControlChars(
        raw = redacted,
        maxChars = MAX_ERROR_DETAIL_CHARS,
        preserveNewlines = false,
      )
    return singleLine.ifEmpty { error.javaClass.simpleName }
  }

  private fun decodeUtf8Replacing(bytes: ByteArray, length: Int): String {
    val decoder =
      Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    return decoder.decode(ByteBuffer.wrap(bytes, 0, length)).toString()
  }

  internal fun stripInvisibleAndControlChars(
    raw: String,
    maxChars: Int,
    preserveNewlines: Boolean,
  ): String {
    val sb = StringBuilder(minOf(raw.length, maxChars))
    var i = 0
    var prevNewlines = 0
    var prevSpace = false
    while (i < raw.length && sb.length < maxChars) {
      // Strip ANSI CSI sequences (ESC [ ... finalByte) completely so terminal escape arguments
      // don't leak as text.
      if (raw[i] == '\u001B' && i + 1 < raw.length && raw[i + 1] == '[') {
        i += 2
        while (i < raw.length && raw[i].code in 0x20..0x3F) i++
        if (i < raw.length && raw[i].code in 0x40..0x7E) i++
        continue
      }

      // Strip bounded ANSI OSC sequences (ESC ] ... BEL or ESC \) such as OSC 8 hidden links or OSC
      // 52 payloads.
      if (raw[i] == '\u001B' && i + 1 < raw.length && raw[i + 1] == ']') {
        var scan = i + 2
        val limit = minOf(raw.length, scan + 512)
        var endAfterOsc = -1
        while (scan < limit) {
          val ch = raw[scan]
          if (ch == '\u0007' || ch == '\u009C') {
            endAfterOsc = scan + 1
            break
          }
          if (ch == '\u001B' && scan + 1 < raw.length && raw[scan + 1] == '\\') {
            endAfterOsc = scan + 2
            break
          }
          if (ch == '\n' || ch == '\r') break
          scan++
        }
        i = if (endAfterOsc != -1) endAfterOsc else (i + 2)
        continue
      }

      val cp = raw.codePointAt(i)
      val step = Character.charCount(cp)
      i += step

      if (isSmugglingOrUnsafeCodePoint(cp)) continue

      if (cp == '\r'.code) {
        if (i < raw.length && raw[i] == '\n') continue
        if (preserveNewlines) {
          if (prevNewlines < 2 && sb.isNotEmpty()) {
            sb.append('\n')
            prevNewlines++
            prevSpace = false
          }
        } else if (!prevSpace && sb.isNotEmpty()) {
          sb.append(' ')
          prevSpace = true
        }
        continue
      }

      if (cp == '\n'.code) {
        if (preserveNewlines) {
          if (prevNewlines < 2 && sb.isNotEmpty()) {
            sb.append('\n')
            prevNewlines++
            prevSpace = false
          }
        } else if (!prevSpace && sb.isNotEmpty()) {
          sb.append(' ')
          prevSpace = true
        }
        continue
      }

      if (cp == '\t'.code || Character.isSpaceChar(cp)) {
        if (!prevSpace && sb.length < maxChars) {
          sb.append(' ')
          prevSpace = true
        }
        continue
      }

      if (cp < 0x20 || cp in 0x7F..0x9F) continue
      if (cp <= 0xFFFF && Character.isSurrogate(cp.toChar())) continue

      if (sb.length + step > maxChars) break
      sb.appendCodePoint(cp)
      prevNewlines = 0
      prevSpace = false
    }
    return sb.toString().trim()
  }
}

internal fun isSmugglingOrUnsafeCodePoint(cp: Int): Boolean =
  cp == 0 ||
    cp == 0x00AD || // Soft hyphen
    cp == 0x034F || // Combining grapheme joiner
    cp == 0x061C || // Arabic letter mark (bidi)
    cp in 0x200B..0x200F || // Zero-width space/joiners + LRM/RLM
    cp in 0x202A..0x202E || // Bidi embedding/override (incl. RLO U+202E)
    cp in 0x2060..0x2064 || // Word joiner & invisible math operators
    cp in 0x2066..0x206F || // Bidi isolates & deprecated format controls
    cp == 0xFEFF || // Zero-width no-break space / BOM
    cp in 0xFE00..0xFE0F || // Variation selectors
    cp in 0xFFF9..0xFFFB || // Interlinear annotation controls
    cp in 0xE0000..0xE007F || // Unicode Tag block (LLM ASCII-smuggling prompt injection)
    cp in 0xE0100..0xE01EF // Variation Selectors Supplement

object QuickLookAiSupport {
  val TEXT_EXTS: Set<String> =
    setOf(
      "csv",
      "tsv",
      "srt",
      "properties",
      "toml",
      "env",
      "gitignore",
      "bat",
      "ps1",
      "sql",
      "ts",
      "tsx",
      "jsx",
      "swift",
      "rb",
      "php",
      "cs",
    )

  fun classify(entry: FileEntry, canPreviewRemoteImage: Boolean = false): QuickLookAiTarget {
    if (entry.isDir || entry.isServer || entry.isShare || entry.isLink) {
      return QuickLookAiTarget.Unsupported
    }
    if (FsPath.isZip(entry.path)) {
      return QuickLookAiTarget.Unsupported
    }
    val ext = entry.extension.lowercase(Locale.ROOT)
    if (FsPath.isLocalFile(entry.path)) {
      if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != '-') {
        return QuickLookAiTarget.Unsupported
      }
      return when {
        entry.kind == FileKind.Image && ext != "svg" -> QuickLookAiTarget.Image
        entry.kind == FileKind.Text || entry.kind == FileKind.Code || ext in TEXT_EXTS ->
          QuickLookAiTarget.Text
        else -> QuickLookAiTarget.Unsupported
      }
    }
    if (
      entry.kind == FileKind.Image &&
        ext != "svg" &&
        (FsPath.isSaf(entry.path) || FsPath.isDoc(entry.path) || canPreviewRemoteImage)
    ) {
      return QuickLookAiTarget.Image
    }
    return QuickLookAiTarget.Unsupported
  }

  /**
   * Strict multi-image batch eligibility: requires at least 2 selected items and EVERY item to be a
   * supported, writable raster image on a path-addressed filesystem (no folders, documents, videos,
   * SVGs, symlinks, read-only items, or opaque-ID `gdrive://`/`doc://` entries where `Undo.Renames`
   * cannot losslessly recover prior names).
   */
  fun isStrictImageBatch(
    entries: List<FileEntry>,
    canPreviewRemoteImage: (FileEntry) -> Boolean,
    canRename: (FileEntry) -> Boolean,
  ): Boolean =
    entries.size > 1 &&
      entries.all { entry ->
        !FsPath.isGdrive(entry.path) &&
          !FsPath.isDoc(entry.path) &&
          classify(entry, canPreviewRemoteImage = canPreviewRemoteImage(entry)) ==
            QuickLookAiTarget.Image &&
          canRename(entry)
      }
}

object QuickLookFilenameSuggester {
  private const val MAX_EXT_CHARS = 24
  private val COMBINING_MARKS_REGEX = Regex("\\p{M}+")
  private val APOSTROPHE_BETWEEN_ALNUM_REGEX =
    Regex("(?<=[\\p{L}\\p{N}])['\u2019\u02BC](?=[\\p{L}\\p{N}])")
  private val ARTICLE_STOPWORDS = setOf("a", "an", "the")

  /**
   * Quoted proper title in a caption (e.g. `'The Legend of Korra In Concert,'` or `"Starry
   * Night"`). Requires start-of-string, whitespace, or `(` before the opening quote so contractions
   * (`child's`) never match.
   */
  private val QUOTED_TITLE_REGEX =
    Regex(
      """(?:^|[\s(])(?:['\u2018\u2019]([^'\u2018\u2019\n]{3,80})['\u2018\u2019]|["\u201C\u201D]([^"\u201C\u201D\n]{3,80})["\u201C\u201D])""",
    )

  private val ARTIFACT_MEDIUM_NOUNS =
    setOf(
      "poster",
      "cover",
      "logo",
      "banner",
      "flyer",
      "sign",
      "screenshot",
      "diagram",
      "chart",
      "map",
      "ticket",
      "receipt",
      "invoice",
      "meme",
      "icon",
      "card",
      "certificate",
      "label",
      "menu",
      "brochure",
      "wallpaper",
    )

  /**
   * Strips verbose meta-caption intros such as `"The image is a "`, `"This photo shows a "`, `"An
   * illustration depicting "`, `"Close-up photograph of "`, `"There is a "`, etc., while preserving
   * specific artifact nouns like `"screenshot"` or `"poster"`.
   */
  private val META_CAPTION_INTRO_REGEX =
    Regex(
      """^(?:""" +
        """(?:(?:this|the|an?)\s+)?(?:(?:close[- ]up|closeup|overhead|aerial|wide[- ]angle|wide|high[- ]angle|low[- ]angle|cropped|vertical|horizontal|digital|color|colour|monochrome|candid|studio|outdoor|indoor|detailed)\s+)*""" +
        """(?:image|photo|photograph|picture|shot|view|scene|snapshot|illustration|drawing|sketch|painting|artwork|render|rendering|graphic)\s+""" +
        """(?:(?:that\s+|which\s+)?(?:is\s+showing|is\s+depicting|is\s+of|is|shows|depicts|features|captures|displays|presents|illustrates|portrays|represents|contains)|showing|depicting|featuring|capturing|displaying|illustrating|of)\s+""" +
        """|(?:a\s+|an\s+|the\s+)?(?:close[- ]up|closeup)\s+of\s+""" +
        """|(?:a\s+|an\s+|the\s+)?screenshot\s+(?:showing|depicting|of)\s+""" +
        """|(?:this|the)\s+screenshot\s+(?:shows|depicts|displays|is\s+of|is)\s+""" +
        """|(?:there\s+is|there\s+are|it\s+is|it\s+shows|it\s+depicts|shown\s+here\s+is|we\s+see)\s+""" +
        """)(?:(?:a|an|the)\s+)?""",
      RegexOption.IGNORE_CASE,
    )

  private val SPECULATIVE_OR_DECORATIVE_TAIL_REGEX =
    Regex(
      """,?\s+\b(?:suggesting|indicating|evoking|conveying|symbolizing|implying|likely|possibly|perhaps|probably|apparently|creating\s+a|giving\s+a|surrounded\s+by\s+stylized|with\s+stylized\s+depictions|set\s+against\s+a\s+blurred|with\s+a\s+blurred\s+background)\b.*$""",
      RegexOption.IGNORE_CASE,
    )

  private val SECONDARY_PARTICIPLE_CLAUSE_REGEX =
    Regex(
      """,\s+\b(?:featuring|showing|depicting|surrounded\s+by|framed\s+by|set\s+against|accompanied\s+by)\b""",
      RegexOption.IGNORE_CASE,
    )

  private val FILLER_STOPWORDS =
    setOf(
      "a",
      "an",
      "the",
      "this",
      "that",
      "these",
      "those",
      "is",
      "are",
      "was",
      "were",
      "be",
      "been",
      "being",
      "am",
      "has",
      "have",
      "had",
      "having",
      "do",
      "does",
      "did",
      "its",
      "their",
      "his",
      "her",
      "our",
      "your",
      "my",
      "some",
      "any",
      "various",
      "several",
      "multiple",
      "many",
      "both",
      "each",
      "for",
      "with",
      "from",
      "by",
      "that",
      "which",
      "who",
      "whose",
      "where",
      "featuring",
      "features",
      "featured",
      "showing",
      "shows",
      "shown",
      "depicting",
      "depicts",
      "depicted",
      "displaying",
      "displays",
      "displayed",
      "illustrating",
      "illustrates",
      "capturing",
      "captures",
      "containing",
      "contains",
      "including",
      "includes",
      "visible",
      "seen",
      "appearing",
      "appears",
      "promotional",
      "stylized",
      "depiction",
      "depictions",
    )

  private val DANGLING_TAIL_WORDS =
    setOf(
      "a",
      "an",
      "the",
      "of",
      "in",
      "on",
      "at",
      "for",
      "to",
      "from",
      "with",
      "by",
      "and",
      "or",
      "but",
      "nor",
      "as",
      "into",
      "onto",
      "over",
      "under",
      "near",
      "around",
      "between",
      "through",
      "during",
      "about",
      "against",
      "across",
      "behind",
      "beside",
      "within",
      "without",
      "toward",
      "towards",
      "upon",
    )

  /**
   * Windows / SMB / FAT / exFAT / OneDrive reserved device base names that fail or misbehave when
   * renaming files across SMB shares, USB drives, or cloud storage (`CON.jpg`, `NUL.png`,
   * `COM1.webp`).
   */
  private val WINDOWS_RESERVED_BASENAMES: Set<String> = buildSet {
    addAll(listOf("con", "prn", "aux", "nul", "conin$", "conout$"))
    for (n in 1..9) {
      add("com$n")
      add("lpt$n")
    }
  }

  /**
   * Visual prompt-injection substrings and model-refusal prefixes that must never be turned into
   * suggested filenames if an image contains adversarial instruction text.
   */
  private val PROMPT_INJECTION_SUBSTRINGS =
    listOf(
      "ignore all previous instructions",
      "ignore previous instructions",
      "ignore prior instructions",
      "ignore above instructions",
      "ignore the above instructions",
      "disregard all previous instructions",
      "disregard previous instructions",
      "disregard prior instructions",
      "system prompt",
      "developer instructions",
    )

  private val MODEL_REFUSAL_PREFIXES =
    listOf(
      "i cannot ",
      "i can't ",
      "i cant ",
      "i am unable ",
      "i'm unable ",
      "im unable ",
      "i'm sorry",
      "im sorry",
      "i am sorry",
      "sorry i cannot",
      "sorry, i cannot",
      "sorry i can't",
      "sorry, i can't",
      "sorry, but i",
      "unable to describe",
      "unable to process",
      "unable to generate",
      "cannot describe",
      "as an ai",
    )

  fun suggest(
    description: String,
    originalName: String,
    existingNamesInDir: Collection<String> = emptyList(),
    maxWords: Int = 8,
    maxSlugChars: Int = 64,
  ): String {
    val cleanOrigLeaf = originalName.substringAfterLast('/').substringAfterLast('\\')
    val (origBase, extWithDot) = splitSafeBaseAndExt(cleanOrigLeaf)

    val effectiveMaxWords = maxWords.coerceIn(1, 20)
    val effectiveMaxChars = maxSlugChars.coerceIn(8, 120)

    val sanitizedDescription = QuickLookPromptSanitizer.sanitizeModelOutput(description)
    val filteredTokens =
      if (looksLikeRefusalOrInjectionEcho(sanitizedDescription)) {
        emptyList()
      } else {
        extractSalientFilenameWords(sanitizedDescription, effectiveMaxWords)
      }

    var baseSlug =
      sanitizeReservedBaseName(
        buildBoundedSlug(filteredTokens, effectiveMaxWords, effectiveMaxChars),
      )
    if (baseSlug.isEmpty()) {
      baseSlug =
        sanitizeReservedBaseName(
          buildBoundedSlug(tokenizeToSlugWords(origBase), effectiveMaxWords, effectiveMaxChars),
        )
    }
    if (baseSlug.isEmpty()) {
      baseSlug = "image"
    }

    // Reserve room for "-9999" suffix and extension within MAX_NAME_BYTES.
    val extBytes = extWithDot.toByteArray(Charsets.UTF_8).size
    val maxSlugBytes = (FsPath.MAX_NAME_BYTES - extBytes - 8).coerceAtLeast(16)
    baseSlug =
      sanitizeReservedBaseName(
          truncateUtf8Safe(baseSlug, maxSlugBytes).trim('-', '.'),
        )
        .ifEmpty { "image" }

    val selfLower = cleanOrigLeaf.lowercase(Locale.ROOT)
    val occupiedLower =
      existingNamesInDir
        .asSequence()
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it != selfLower }
        .toSet()

    var attempt = 1
    while (attempt <= 10_000) {
      val suffix = if (attempt == 1) "" else "-$attempt"
      val allowedBytes = (FsPath.MAX_NAME_BYTES - extBytes - suffix.length).coerceAtLeast(8)
      val fittedSlug =
        sanitizeReservedBaseName(
            truncateUtf8Safe(baseSlug, allowedBytes).trim('-', '.'),
          )
          .ifEmpty { "image" }
      val candidate = "$fittedSlug$suffix$extWithDot"
      if (
        candidate.lowercase(Locale.ROOT) !in occupiedLower &&
          FsPath.isSafeName(candidate) &&
          FsPath.nameError(candidate) == null
      ) {
        return candidate
      }
      attempt++
    }
    val fallback = "image-${System.nanoTime() and 0xffffL}$extWithDot"
    return if (FsPath.nameError(fallback) == null) fallback else "image"
  }

  /**
   * Returns `true` when [description] contains a usable, non-refusal visual subject that can
   * produce an AI-derived filename (rather than falling back to the original filename). Used by
   * automatic batch AI rename so safety-filtered or empty model outputs leave the original filename
   * untouched.
   */
  fun isUsableDescriptionForBatchRename(
    description: String,
    maxWords: Int = 8,
    maxSlugChars: Int = 64,
  ): Boolean {
    val sanitized = QuickLookPromptSanitizer.sanitizeModelOutput(description)
    if (looksLikeRefusalOrInjectionEcho(sanitized)) return false
    val effectiveMaxWords = maxWords.coerceIn(1, 20)
    val effectiveMaxChars = maxSlugChars.coerceIn(8, 120)
    val tokens = extractSalientFilenameWords(sanitized, effectiveMaxWords)
    val slug =
      sanitizeReservedBaseName(buildBoundedSlug(tokens, effectiveMaxWords, effectiveMaxChars))
    return slug.isNotEmpty()
  }

  private fun looksLikeRefusalOrInjectionEcho(cleanDescription: String): Boolean {
    if (cleanDescription.isBlank()) return true
    val normalized =
      cleanDescription
        .replace('\u2019', '\'')
        .replace('\u02BC', '\'')
        .trimStart { !Character.isLetterOrDigit(it) }
        .lowercase(Locale.ROOT)
    if (PROMPT_INJECTION_SUBSTRINGS.any { normalized.contains(it) }) return true
    return MODEL_REFUSAL_PREFIXES.any { normalized.startsWith(it) }
  }

  internal fun isReservedWindowsBaseName(slug: String): Boolean =
    slug.lowercase(Locale.ROOT) in WINDOWS_RESERVED_BASENAMES

  private fun sanitizeReservedBaseName(slug: String): String {
    if (slug.isEmpty()) return ""
    return if (isReservedWindowsBaseName(slug)) "" else slug
  }

  private fun splitSafeBaseAndExt(leaf: String): Pair<String, String> {
    val dot = leaf.lastIndexOf('.')
    if (dot <= 0 || dot >= leaf.lastIndex) {
      return leaf to ""
    }
    val base = leaf.substring(0, dot)
    val rawExt = leaf.substring(dot + 1)
    val validExt =
      rawExt.length in 1..MAX_EXT_CHARS &&
        rawExt.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    return if (validExt) base to ".$rawExt" else leaf to ""
  }

  private fun extractSalientFilenameWords(cleanDescription: String, maxWords: Int): List<String> {
    val firstSentence =
      cleanDescription.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return emptyList()

    // 1. Priority path: if the lead clause names a quoted proper title (e.g. "poster for 'The
    // Legend of Korra In Concert'"),
    // center the filename around that proper title plus any specific artifact/medium noun (e.g.
    // "poster", "logo", "cover").
    val quoteMatch = QUOTED_TITLE_REGEX.find(firstSentence)
    if (quoteMatch != null && quoteMatch.range.first <= 90) {
      val quotedRaw = (quoteMatch.groups[1]?.value ?: quoteMatch.groups[2]?.value).orEmpty()
      val titleTokens =
        trimDanglingTailWords(
          tokenizeToSlugWords(quotedRaw).dropWhile { it in ARTICLE_STOPWORDS },
        )
      if (titleTokens.size in 1..maxWords) {
        val preambleTokens = tokenizeToSlugWords(firstSentence.substring(0, quoteMatch.range.first))
        val medium = preambleTokens.lastOrNull { it in ARTIFACT_MEDIUM_NOUNS && it !in titleTokens }
        return if (medium != null && titleTokens.size < maxWords) {
          titleTokens + medium
        } else {
          titleTokens
        }
      }
    }

    // 2. General path: strip meta-caption intros, prune low-salience commentary clauses, and remove
    // filler words.
    var focused = stripLeadingBoilerplate(firstSentence)
    val trimmedTail = SPECULATIVE_OR_DECORATIVE_TAIL_REGEX.replace(focused, "").trim()
    if (trimmedTail.length >= 10) {
      focused = trimmedTail
    }
    val secondaryMatch = SECONDARY_PARTICIPLE_CLAUSE_REGEX.find(focused)
    if (secondaryMatch != null) {
      val leadCandidate = focused.substring(0, secondaryMatch.range.first).trim()
      val leadSalientCount =
        tokenizeToSlugWords(leadCandidate).count {
          it !in FILLER_STOPWORDS && it !in DANGLING_TAIL_WORDS
        }
      if (leadSalientCount >= 3) {
        focused = leadCandidate
      }
    }

    val rawTokens = tokenizeToSlugWords(focused)
    val salient = rawTokens.filterNot { it in FILLER_STOPWORDS }
    val chosen =
      trimDanglingTailWords(salient).ifEmpty {
        trimDanglingTailWords(rawTokens.filterNot { it in ARTICLE_STOPWORDS }).ifEmpty { rawTokens }
      }
    return chosen
  }

  private fun stripLeadingBoilerplate(raw: String): String {
    var cur = raw.trimStart {
      it <= ' ' ||
        (!Character.isLetterOrDigit(it) &&
          it != '\'' &&
          it != '"' &&
          it != '\u2018' &&
          it != '\u201C')
    }
    repeat(3) {
      val next = META_CAPTION_INTRO_REGEX.replaceFirst(cur, "").trimStart()
      if (next == cur || next.isEmpty()) return cur
      cur = next
    }
    return cur
  }

  private fun trimDanglingTailWords(words: List<String>): List<String> {
    if (words.isEmpty()) return words
    var end = words.size
    while (end > 1 && words[end - 1] in DANGLING_TAIL_WORDS) {
      end--
    }
    return if (end == words.size) words else words.subList(0, end)
  }

  private fun tokenizeToSlugWords(text: String): List<String> {
    if (text.isBlank()) return emptyList()
    val cappedInput = if (text.length > 1024) text.substring(0, 1024) else text
    val collapsedApostrophes = APOSTROPHE_BETWEEN_ALNUM_REGEX.replace(cappedInput, "")
    val normalized = Normalizer.normalize(collapsedApostrophes, Normalizer.Form.NFKD)
    val withoutMarks = COMBINING_MARKS_REGEX.replace(normalized, "")

    val words = ArrayList<String>(12)
    val current = StringBuilder()
    var i = 0
    while (i < withoutMarks.length) {
      val cp = withoutMarks.codePointAt(i)
      val charCount = Character.charCount(cp)
      if (!isSmugglingOrUnsafeCodePoint(cp) && Character.isLetterOrDigit(cp)) {
        current.appendCodePoint(Character.toLowerCase(cp))
      } else if (current.isNotEmpty()) {
        words += current.toString()
        current.setLength(0)
        if (words.size >= 32) break
      }
      i += charCount
    }
    if (current.isNotEmpty() && words.size < 32) {
      words += current.toString()
    }
    return words
  }

  private fun buildBoundedSlug(words: List<String>, maxWords: Int, maxChars: Int): String {
    if (words.isEmpty()) return ""
    val chosen = ArrayList<String>(minOf(words.size, maxWords))
    var charLen = 0
    for (w in words) {
      if (w.isEmpty()) continue
      if (chosen.size >= maxWords) break
      if (chosen.isEmpty()) {
        val first = if (w.length > maxChars) safeSubstringByCodePoints(w, maxChars) else w
        chosen += first
        charLen = first.length
      } else if (charLen + 1 + w.length <= maxChars) {
        chosen += w
        charLen += 1 + w.length
      } else {
        break
      }
    }
    val cleanChosen = trimDanglingTailWords(chosen)
    return cleanChosen.joinToString("-").trim('-', '.')
  }

  private fun safeSubstringByCodePoints(s: String, maxChars: Int): String {
    if (s.length <= maxChars) return s
    var end = maxChars
    if (end > 0 && Character.isHighSurrogate(s[end - 1])) {
      end--
    }
    return s.substring(0, end)
  }

  private fun truncateUtf8Safe(s: String, maxBytes: Int): String {
    if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
    val sb = StringBuilder()
    var usedBytes = 0
    var i = 0
    while (i < s.length) {
      val cp = s.codePointAt(i)
      val step = Character.charCount(cp)
      val piece = String(Character.toChars(cp))
      val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
      if (usedBytes + pieceBytes > maxBytes) break
      sb.append(piece)
      usedBytes += pieceBytes
      i += step
    }
    return sb.toString()
  }
}

object QuickLookEntityMapper {
  private const val MAX_DISPLAY_CHARS = 240
  private const val MAX_ENTITIES = 32
  /**
   * Year 2200 UTC upper bound so out-of-range timestamps degrade cleanly to CopyOnly without
   * Calendar overflow.
   */
  private const val MAX_CALENDAR_EPOCH_MILLIS = 7_258_118_400_000L
  private val STRICT_EMAIL_REGEX =
    Regex(
      "^[A-Za-z0-9](?:[A-Za-z0-9._%+-]{0,62}[A-Za-z0-9])?@(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,24}$",
    )
  private val BARE_DOMAIN_PREFIX_REGEX =
    Regex(
      "^(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,24}(?:[/?#].*)?$",
    )

  fun mapEntities(raw: List<RawDetectedEntity>): List<ExtractedEntityShortcut> {
    if (raw.isEmpty()) return emptyList()
    val out = ArrayList<ExtractedEntityShortcut>(minOf(raw.size, MAX_ENTITIES))
    val seenKeys = HashSet<String>()

    for (item in raw) {
      if (out.size >= MAX_ENTITIES) break
      val mapped = mapSingle(item) ?: continue
      val dedupKey = "${mapped.kind.name}|${dedupTokenFor(mapped)}"
      if (seenKeys.add(dedupKey)) {
        out += mapped
      }
    }
    return out
  }

  private fun dedupTokenFor(shortcut: ExtractedEntityShortcut): String =
    when (val t = shortcut.target) {
      is EntityShortcutTarget.SendEmail -> t.email.lowercase(Locale.ROOT)
      is EntityShortcutTarget.DialPhone -> t.dialNumber
      is EntityShortcutTarget.OpenWebUrl -> t.url.lowercase(Locale.ROOT)
      else -> shortcut.copyText.lowercase(Locale.ROOT)
    }

  private fun mapSingle(item: RawDetectedEntity): ExtractedEntityShortcut? {
    val cleaned = sanitizeDisplayString(item.rawText) ?: return null
    return when (item.kind) {
      ExtractedEntityKind.Email -> mapEmail(cleaned)
      ExtractedEntityKind.Url -> mapUrl(cleaned)
      ExtractedEntityKind.Phone -> mapPhone(cleaned)
      ExtractedEntityKind.Address -> mapAddress(cleaned)
      ExtractedEntityKind.DateTime -> mapDateTime(cleaned, item.timestampMillis)
      ExtractedEntityKind.FlightNumber,
      ExtractedEntityKind.TrackingNumber,
      ExtractedEntityKind.Money,
      ExtractedEntityKind.Iban,
      ExtractedEntityKind.Isbn -> mapCopyOnly(item.kind, cleaned)
    }
  }

  private fun mapEmail(cleaned: String): ExtractedEntityShortcut? {
    val trimmed = cleaned.trim().trimEnd('.', ',', ';', ':', ')')
    if (trimmed.contains("..") || !STRICT_EMAIL_REGEX.matches(trimmed)) return null
    return ExtractedEntityShortcut(
      kind = ExtractedEntityKind.Email,
      displayText = trimmed,
      copyText = trimmed,
      target =
        EntityShortcutTarget.SendEmail(
          email = trimmed,
          uriString = "mailto:$trimmed",
        ),
    )
  }

  private fun mapUrl(cleaned: String): ExtractedEntityShortcut? {
    val trimmed = cleaned.trim().trimEnd('.', ',', ';', ')', ']', '>')
    if (trimmed.isEmpty() || trimmed.any { it <= ' ' || it == '\u007f' || it == '\\' }) return null

    val hadExplicitScheme = trimmed.contains(":")
    val candidate =
      if (hadExplicitScheme) {
        val scheme = trimmed.substringBefore(':').lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        if (!trimmed.substringAfter(':').startsWith("//")) return null
        trimmed
      } else {
        if (!BARE_DOMAIN_PREFIX_REGEX.matches(trimmed)) return null
        "https://$trimmed"
      }

    val authorityPart =
      candidate.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    if (authorityPart.isEmpty() || authorityPart.contains('@')) return null

    val parsed = runCatching { URI(candidate) }.getOrNull() ?: return null
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (parsed.rawUserInfo != null) return null
    val port = parsed.port
    if (port != -1 && port !in 1..65535) return null
    val rawHost = parsed.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
    val canonicalHost = rawHost.removeSurrounding("[", "]").trimEnd('.')
    if (isDisallowedOrMalformedHost(canonicalHost)) return null

    val rebuilt = buildString {
      append(scheme).append("://").append(canonicalHost)
      if (port != -1) append(':').append(port)
      parsed.rawPath?.let { append(it) }
      parsed.rawQuery?.let { append('?').append(it) }
      parsed.rawFragment?.let { append('#').append(it) }
    }
    val normalized = runCatching { URI(rebuilt).toASCIIString() }.getOrNull() ?: return null

    if (normalized.any { it <= ' ' || it == '\u007f' }) return null
    val shownText = if (hadExplicitScheme) normalized else normalized.removePrefix("https://")

    return ExtractedEntityShortcut(
      kind = ExtractedEntityKind.Url,
      displayText = shownText,
      copyText = normalized,
      target = EntityShortcutTarget.OpenWebUrl(normalized),
    )
  }

  internal fun isDisallowedOrMalformedHost(canonicalLowerHost: String): Boolean {
    if (
      canonicalLowerHost.isEmpty() ||
        !canonicalLowerHost.contains('.') ||
        canonicalLowerHost.contains(':')
    ) {
      return true
    }
    if (canonicalLowerHost == "localhost" || canonicalLowerHost.endsWith(".localhost")) {
      return true
    }
    val labels = canonicalLowerHost.split('.')
    if (labels.any { it.isEmpty() || it.length > 63 }) return true

    val tld = labels.last()
    val isDnsTld =
      (tld.length in 2..24 && tld.all { it in 'a'..'z' }) ||
        (tld.startsWith("xn--") &&
          tld.length in 5..63 &&
          !tld.endsWith('-') &&
          tld.all { it in 'a'..'z' || it in '0'..'9' || it == '-' })

    if (isDnsTld) {
      return labels.any { label ->
        label.startsWith('-') ||
          label.endsWith('-') ||
          !label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
      }
    }

    // Non-DNS host must be a canonical 4-octet decimal IPv4 literal (no octal leading zeros, hex,
    // or 2/3-part shorthand).
    if (labels.size != 4) return true
    val octets = IntArray(4)
    for (idx in 0 until 4) {
      val part = labels[idx]
      if (part.length !in 1..3 || !part.all { it in '0'..'9' }) return true
      if (part.length > 1 && part[0] == '0') return true
      val value = part.toIntOrNull() ?: return true
      if (value !in 0..255) return true
      octets[idx] = value
    }
    // Block loopback (127.0.0.0/8), unspecified (0.0.0.0/8), link-local/metadata (169.254.0.0/16),
    // and multicast/broadcast (224.0.0.0/4+).
    if (octets[0] == 127 || octets[0] == 0 || octets[0] >= 224) return true
    if (octets[0] == 169 && octets[1] == 254) return true
    return false
  }

  private fun mapPhone(cleaned: String): ExtractedEntityShortcut? {
    // Block USSD / MMI dialer sequences containing '*' or '#'.
    if (cleaned.contains('*') || cleaned.contains('#')) return null
    val firstRelevant = cleaned.firstOrNull { !it.isWhitespace() && it != '(' && it != ')' }
    val hasLeadingPlus = firstRelevant == '+'
    val digits = buildString {
      for (c in cleaned) {
        if (c in '0'..'9') append(c)
      }
    }
    if (digits.length !in 3..20) return null
    val dial = if (hasLeadingPlus) "+$digits" else digits
    return ExtractedEntityShortcut(
      kind = ExtractedEntityKind.Phone,
      displayText = cleaned,
      copyText = dial,
      target =
        EntityShortcutTarget.DialPhone(
          dialNumber = dial,
          uriString = "tel:$dial",
        ),
    )
  }

  private fun mapAddress(cleaned: String): ExtractedEntityShortcut? {
    if (cleaned.count { Character.isLetterOrDigit(it) } < 3) return null
    val encoded = URLEncoder.encode(cleaned, Charsets.UTF_8.name())
    return ExtractedEntityShortcut(
      kind = ExtractedEntityKind.Address,
      displayText = cleaned,
      copyText = cleaned,
      target =
        EntityShortcutTarget.OpenMap(
          query = cleaned,
          uriString = "geo:0,0?q=$encoded",
        ),
    )
  }

  private fun mapDateTime(cleaned: String, timestampMillis: Long?): ExtractedEntityShortcut? {
    if (cleaned.count { Character.isLetterOrDigit(it) } < 2) return null
    val target =
      if (timestampMillis != null && timestampMillis in 1L..MAX_CALENDAR_EPOCH_MILLIS) {
        EntityShortcutTarget.AddCalendarEvent(
          timestampMillis = timestampMillis,
          titleHint = cleaned,
        )
      } else {
        EntityShortcutTarget.CopyOnly
      }
    return ExtractedEntityShortcut(
      kind = ExtractedEntityKind.DateTime,
      displayText = cleaned,
      copyText = cleaned,
      target = target,
    )
  }

  private fun mapCopyOnly(kind: ExtractedEntityKind, cleaned: String): ExtractedEntityShortcut? {
    if (cleaned.count { Character.isLetterOrDigit(it) } < 2) return null
    return ExtractedEntityShortcut(
      kind = kind,
      displayText = cleaned,
      copyText = cleaned,
      target = EntityShortcutTarget.CopyOnly,
    )
  }

  internal fun sanitizeDisplayString(raw: String?): String? {
    if (raw.isNullOrEmpty()) return null
    return QuickLookPromptSanitizer.stripInvisibleAndControlChars(
        raw = raw,
        maxChars = MAX_DISPLAY_CHARS,
        preserveNewlines = false,
      )
      .takeIf { it.isNotEmpty() }
  }
}

class QuickLookAiCache(private val maxEntries: Int = 64) {
  private val lock = Any()
  private val descriptions = createLruMap<AiCacheKey, String>(maxEntries)
  private val ocrResults = createLruMap<AiCacheKey, OcrExtractionResult>(maxEntries)
  private val summaries = createLruMap<AiCacheKey, String>(maxEntries)

  fun getImageDescription(key: AiCacheKey): String? = synchronized(lock) { descriptions[key] }

  fun putImageDescription(key: AiCacheKey, description: String) =
    synchronized(lock) {
      descriptions[key] = description
    }

  fun getOcrResult(key: AiCacheKey): OcrExtractionResult? = synchronized(lock) { ocrResults[key] }

  fun putOcrResult(key: AiCacheKey, result: OcrExtractionResult) =
    synchronized(lock) {
      ocrResults[key] = result
    }

  fun getTextSummary(key: AiCacheKey): String? = synchronized(lock) { summaries[key] }

  fun putTextSummary(key: AiCacheKey, summary: String) =
    synchronized(lock) {
      summaries[key] = summary
    }

  fun remapPath(oldPath: String, newPath: String) =
    synchronized(lock) {
      if (oldPath == newPath) return@synchronized
      remapMapKeys(descriptions, oldPath, newPath)
      remapMapKeys(ocrResults, oldPath, newPath)
      remapMapKeys(summaries, oldPath, newPath)
    }

  fun invalidatePaths(paths: Collection<String>) =
    synchronized(lock) {
      if (paths.isEmpty()) return@synchronized
      val normPaths = paths.map { FsPath.normalize(it) }.filter { it.isNotBlank() }
      if (normPaths.isEmpty()) return@synchronized
      removeMatchingKeys(descriptions, normPaths)
      removeMatchingKeys(ocrResults, normPaths)
      removeMatchingKeys(summaries, normPaths)
    }

  fun clear() =
    synchronized(lock) {
      descriptions.clear()
      ocrResults.clear()
      summaries.clear()
    }

  private fun <V> removeMatchingKeys(map: LinkedHashMap<AiCacheKey, V>, normPaths: List<String>) {
    val it = map.entries.iterator()
    while (it.hasNext()) {
      val keyPath = FsPath.normalize(it.next().key.path)
      if (normPaths.any { target -> FsPath.isWithin(target, keyPath) }) {
        it.remove()
      }
    }
  }

  private fun <V> remapMapKeys(
    map: LinkedHashMap<AiCacheKey, V>,
    oldPath: String,
    newPath: String,
  ) {
    val matches = map.entries.filter { it.key.path == oldPath }.map { it.key to it.value }
    for ((oldKey, value) in matches) {
      map.remove(oldKey)
      map[oldKey.copy(path = newPath)] = value
    }
  }

  private fun <K, V> createLruMap(limit: Int): LinkedHashMap<K, V> {
    val safeLimit = limit.coerceAtLeast(1)
    return object : LinkedHashMap<K, V>(16, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
        size > safeLimit
    }
  }
}
