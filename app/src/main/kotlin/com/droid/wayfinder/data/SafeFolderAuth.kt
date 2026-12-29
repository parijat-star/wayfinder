// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.util.Base64
import androidx.annotation.VisibleForTesting
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import org.json.JSONObject

/** Credential type protecting Safe Folder (completely independent from Android's device lock). */
enum class SafeLockType {
  Pin,
  Password,
}

/** Validation outcome for a candidate Safe Folder PIN or password during setup or lock change. */
sealed interface SafeCredentialValidation {
  data object Valid : SafeCredentialValidation

  data class TooShort(val minLength: Int) : SafeCredentialValidation

  data class TooLong(val maxLength: Int) : SafeCredentialValidation

  data object PinDigitsOnly : SafeCredentialValidation

  data object ConfirmationMismatch : SafeCredentialValidation
}

/** Verification outcome when attempting to authenticate against Safe Folder. */
sealed interface SafeVerifyResult {
  data object Verified : SafeVerifyResult

  data class WrongCredential(val failedAttempts: Int, val cooldownRemainingMs: Long) :
    SafeVerifyResult

  data class CooldownActive(val remainingMs: Long) : SafeVerifyResult

  data object NotConfigured : SafeVerifyResult

  /**
   * Persisted auth record exists but cannot be decrypted or parsed (genuine Keystore/record
   * corruption).
   */
  data object StorageCorrupted : SafeVerifyResult

  /**
   * Persisted auth record is readable, but saving the updated attempt counter failed (e.g. disk
   * full).
   */
  data object StorageUnavailable : SafeVerifyResult

  data class InvalidNewCredential(val validation: SafeCredentialValidation) : SafeVerifyResult
}

/**
 * Manages Safe Folder's dedicated PIN / password credential verifier and brute-force rate limiting.
 *
 * The credential is stretched with `PBKDF2WithHmacSHA256` (OWASP 2023 default: 600,000 iterations)
 * and a fresh 256-bit CSPRNG salt, and the entire verifier + attempt counter record is encrypted at
 * rest with a hardware-backed `AndroidKeyStore` AES-256-GCM key
 * (`SecretBox("wayfinder_safe_folder")`) in `safe_folder_auth.xml`.
 *
 * Security invariants:
 * - Failed-attempt counters and exponential backoff cooldowns are persisted **before** PBKDF2 runs,
 *   failing closed as [SafeVerifyResult.StorageUnavailable] if persistence fails so transient
 *   Keystore or disk-full errors can neither grant unlimited guessing nor trigger lock-recreation
 *   recovery (N1).
 * - [recreateLockAfterCorruption] verifies [isCorrupted] under synchronization and refuses whenever
 *   the existing record is still readable.
 * - Cooldowns track monotonic `elapsedRealtime` plus device `BOOT_COUNT` so wall-clock jumps across
 *   reboots cannot shorten active lockouts, while honest progress is checkpointed so reboots do not
 *   restart elapsed cooldowns from zero.
 */
class SafeFolderAuth(
  context: Context,
  private val cipher: TokenCipher = defaultCipher(),
  private val iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
  private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
  private val nowElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
  private val bootCountProvider: () -> Int = { readDeviceBootCount(context) },
) {
  private val prefs: SharedPreferences =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val secureRandom = SecureRandom()

  companion object {
    const val PREFS_NAME = "safe_folder_auth"
    const val KEYSTORE_ALIAS = "wayfinder_safe_folder"
    private const val KEY_RECORD = "auth_record_v1"

    const val MIN_PIN_LENGTH = 4
    const val RECOMMENDED_PIN_LENGTH = 6
    const val MAX_PIN_LENGTH = 16
    const val MIN_PASSWORD_LENGTH = 4
    const val MAX_PASSWORD_LENGTH = 128
    /** Minimum password length for offline AES-256 backup ZIPs stored in public Downloads (N3). */
    const val MIN_EXPORT_PASSWORD_LENGTH = 12

    // OWASP 2023 recommendation for PBKDF2-HMAC-SHA256.
    const val DEFAULT_PBKDF2_ITERATIONS = 600_000
    private const val MIN_ALLOWED_ITERATIONS = 1_000
    private const val SALT_BYTES = 32
    private const val HASH_BITS = 256

    const val ATTEMPTS_PER_COOLDOWN_WINDOW = 5
    private const val COOLDOWN_TIER_1_MS = 30_000L // 30s at 5 failures
    private const val COOLDOWN_TIER_2_MS = 60_000L // 1m at 10 failures
    private const val COOLDOWN_TIER_3_MS = 300_000L // 5m at 15 failures
    private const val COOLDOWN_TIER_4_MS = 900_000L // 15m at 20 failures
    private const val COOLDOWN_TIER_5_MS = 3_600_000L // 1h at 25..29 failures
    private const val COOLDOWN_TIER_6_BASE_MS = 14_400_000L // 4h at 30+, doubling per 5 up to 24h
    private const val MAX_COOLDOWN_MS = 86_400_000L // 24h cap per attempt
    private const val COOLDOWN_CHECKPOINT_STEP_MS = 5_000L

    @VisibleForTesting internal var testCipherOverride: TokenCipher? = null

    @VisibleForTesting internal var testIterationsOverride: Int? = null

    fun defaultCipher(): TokenCipher =
      object : TokenCipher {
        private val keystore = KeystoreTokenCipher(KEYSTORE_ALIAS)

        override fun encrypt(plain: String): String? =
          (testCipherOverride ?: keystore).encrypt(plain)

        override fun decrypt(encoded: String): String? =
          (testCipherOverride ?: keystore).decrypt(encoded)
      }

    private fun readDeviceBootCount(context: Context): Int = runCatching {
      AndroidSettings.Global.getInt(context.contentResolver, AndroidSettings.Global.BOOT_COUNT, -1)
    }
      .getOrDefault(-1)

    /** True when a valid PIN is shorter than the recommended 6-digit threshold. */
    fun isWeakPin(type: SafeLockType, secret: String): Boolean =
      type == SafeLockType.Pin &&
        secret.length in MIN_PIN_LENGTH until RECOMMENDED_PIN_LENGTH &&
        secret.all { it in '0'..'9' }

    /**
     * Validates an offline encrypted backup password (minimum [MIN_EXPORT_PASSWORD_LENGTH] = 12
     * characters so exported archives in public Downloads resist offline GPU brute force).
     */
    fun validateExportPassword(
      password: String,
      confirmation: String? = null,
    ): SafeCredentialValidation {
      if (password.length < MIN_EXPORT_PASSWORD_LENGTH) {
        return SafeCredentialValidation.TooShort(MIN_EXPORT_PASSWORD_LENGTH)
      }
      if (password.length > MAX_PASSWORD_LENGTH) {
        return SafeCredentialValidation.TooLong(MAX_PASSWORD_LENGTH)
      }
      if (confirmation != null && password != confirmation) {
        return SafeCredentialValidation.ConfirmationMismatch
      }
      return SafeCredentialValidation.Valid
    }

    /** Returns 0 (weak), 1 (fair), or 2 (strong) for an offline backup password. */
    fun exportPasswordStrength(password: String): Int {
      if (password.length < MIN_EXPORT_PASSWORD_LENGTH) return 0
      val classes =
        listOf(
            password.any { it.isLowerCase() },
            password.any { it.isUpperCase() },
            password.any { it.isDigit() },
            password.any { !it.isLetterOrDigit() },
          )
          .count { it }
      val uniqueChars = password.toSet().size
      return when {
        password.length >= 20 && uniqueChars >= 8 -> 2
        password.length >= 16 && classes >= 2 && uniqueChars >= 8 -> 2
        password.length >= MIN_EXPORT_PASSWORD_LENGTH && classes >= 3 && uniqueChars >= 7 -> 2
        uniqueChars >= 5 -> 1
        else -> 0
      }
    }

    fun validateNewCredential(
      type: SafeLockType,
      secret: String,
      confirmation: String? = null,
    ): SafeCredentialValidation {
      when (type) {
        SafeLockType.Pin -> {
          if (secret.any { it !in '0'..'9' }) return SafeCredentialValidation.PinDigitsOnly
          if (secret.length < MIN_PIN_LENGTH)
            return SafeCredentialValidation.TooShort(MIN_PIN_LENGTH)
          if (secret.length > MAX_PIN_LENGTH)
            return SafeCredentialValidation.TooLong(MAX_PIN_LENGTH)
        }
        SafeLockType.Password -> {
          if (secret.length < MIN_PASSWORD_LENGTH)
            return SafeCredentialValidation.TooShort(MIN_PASSWORD_LENGTH)
          if (secret.length > MAX_PASSWORD_LENGTH)
            return SafeCredentialValidation.TooLong(MAX_PASSWORD_LENGTH)
        }
      }
      if (confirmation != null && secret != confirmation) {
        return SafeCredentialValidation.ConfirmationMismatch
      }
      return SafeCredentialValidation.Valid
    }

    /**
     * Exponential backoff schedule:
     * - 5 failures -> 30s
     * - 10 failures -> 1m
     * - 15 failures -> 5m
     * - 20 failures -> 15m
     * - 25..29 failures -> 1h on every wrong attempt
     * - 30+ failures -> 4h+, doubling every 5 additional failures up to 24h on every wrong attempt
     */
    internal fun cooldownDurationForFailures(failedAttempts: Int): Long {
      if (failedAttempts < ATTEMPTS_PER_COOLDOWN_WINDOW) return 0L
      if (failedAttempts < 25) {
        if (failedAttempts % ATTEMPTS_PER_COOLDOWN_WINDOW != 0) return 0L
        return when (failedAttempts) {
          5 -> COOLDOWN_TIER_1_MS
          10 -> COOLDOWN_TIER_2_MS
          15 -> COOLDOWN_TIER_3_MS
          20 -> COOLDOWN_TIER_4_MS
          else -> COOLDOWN_TIER_5_MS
        }
      }
      if (failedAttempts < 30) return COOLDOWN_TIER_5_MS
      val extraSteps = ((failedAttempts - 30) / ATTEMPTS_PER_COOLDOWN_WINDOW).coerceIn(0, 3)
      val scaled = COOLDOWN_TIER_6_BASE_MS shl extraSteps
      return scaled.coerceAtMost(MAX_COOLDOWN_MS)
    }
  }

  private data class StoredAuthRecord(
    val lockType: SafeLockType,
    val iterations: Int,
    val salt: ByteArray,
    val hash: ByteArray,
    val failedAttempts: Int,
    val cooldownDurationMs: Long,
    val cooldownStartedEpochMs: Long,
    val cooldownStartedElapsedMs: Long,
    val bootCount: Int = -1,
  )

  @Synchronized fun isConfigured(): Boolean = prefs.contains(KEY_RECORD)

  @Synchronized fun isCorrupted(): Boolean = prefs.contains(KEY_RECORD) && readRecord() == null

  @Synchronized fun configuredLockType(): SafeLockType? = readRecord()?.lockType

  @Synchronized
  fun remainingCooldownMs(): Long {
    val rec = readRecord() ?: return 0L
    return computeRemainingCooldownMs(rec)
  }

  @Synchronized
  fun setup(type: SafeLockType, secret: String, confirmation: String): Boolean {
    if (isConfigured()) return false
    if (validateNewCredential(type, secret, confirmation) != SafeCredentialValidation.Valid) {
      return false
    }
    return writeFreshVerifier(type, secret)
  }

  /**
   * Re-creates the Safe Folder lock verifier ONLY when the persisted record is genuinely
   * unreadable/corrupted ([isCorrupted] == true) so Android Keystore corruption does not cause
   * permanent data loss, while strictly refusing whenever the existing record can still be read
   * (N1).
   *
   * Callers MUST verify the Android device lock credential before invoking this recovery method.
   */
  @Synchronized
  fun recreateLockAfterCorruption(
    newType: SafeLockType,
    newSecret: String,
    confirmation: String,
  ): Boolean {
    if (!isCorrupted()) return false
    if (validateNewCredential(newType, newSecret, confirmation) != SafeCredentialValidation.Valid) {
      return false
    }
    return writeFreshVerifier(newType, newSecret)
  }

  /**
   * Clears an active brute-force lockout cooldown after the device owner proves their Android
   * device screen lock (N5). NEVER unlocks Safe Folder or modifies the Safe Folder PIN/password.
   */
  @Synchronized
  fun clearCooldownAfterDeviceAuth(): Boolean {
    val rec = readRecord() ?: return false
    if (rec.cooldownDurationMs == 0L && rec.failedAttempts == 0) return true
    return persistRecord(
      rec.copy(
        failedAttempts = 0,
        cooldownDurationMs = 0L,
        cooldownStartedEpochMs = 0L,
        cooldownStartedElapsedMs = 0L,
        bootCount = -1,
      ),
    )
  }

  @Synchronized
  fun verify(secret: String): SafeVerifyResult {
    if (!prefs.contains(KEY_RECORD)) return SafeVerifyResult.NotConfigured
    val rec = readRecord() ?: return SafeVerifyResult.StorageCorrupted

    val activeCooldown = computeRemainingCooldownMs(rec)
    if (activeCooldown > 0L) {
      return SafeVerifyResult.CooldownActive(activeCooldown)
    }

    // Persist the incremented attempt counter BEFORE running PBKDF2 so neither a transient
    // Keystore/disk persistence failure nor killing the app mid-PBKDF2 can bypass rate limiting.
    // Return StorageUnavailable (NEVER StorageCorrupted) on write failure so lock recreation
    // cannot be triggered by an attacker inducing a disk-full error (N1).
    val nextFailures = (rec.failedAttempts + 1).coerceAtMost(10_000)
    val cooldownMs = cooldownDurationForFailures(nextFailures)
    val epoch = if (cooldownMs > 0L) nowEpochMs() else 0L
    val elapsed = if (cooldownMs > 0L) nowElapsedMs() else 0L
    val boot = if (cooldownMs > 0L) bootCountProvider() else -1
    val preAttemptRec =
      rec.copy(
        failedAttempts = nextFailures,
        cooldownDurationMs = cooldownMs,
        cooldownStartedEpochMs = epoch,
        cooldownStartedElapsedMs = elapsed,
        bootCount = boot,
      )
    if (!persistRecord(preAttemptRec)) {
      return SafeVerifyResult.StorageUnavailable
    }

    val chars = secret.toCharArray()
    var candidateHash: ByteArray? = null
    return try {
      candidateHash = deriveKey(chars, rec.salt, rec.iterations)
      val matches = MessageDigest.isEqual(candidateHash, rec.hash)
      if (matches) {
        val cleared =
          rec.copy(
            failedAttempts = 0,
            cooldownDurationMs = 0L,
            cooldownStartedEpochMs = 0L,
            cooldownStartedElapsedMs = 0L,
            bootCount = -1,
          )
        if (!persistRecord(cleared)) {
          return SafeVerifyResult.StorageUnavailable
        }
        SafeVerifyResult.Verified
      } else {
        SafeVerifyResult.WrongCredential(
          failedAttempts = nextFailures,
          cooldownRemainingMs = cooldownMs,
        )
      }
    } finally {
      chars.fill('\u0000')
      candidateHash?.fill(0)
    }
  }

  @Synchronized
  fun changeLock(
    currentSecret: String,
    newType: SafeLockType,
    newSecret: String,
    confirmation: String,
  ): SafeVerifyResult {
    val validation = validateNewCredential(newType, newSecret, confirmation)
    if (validation != SafeCredentialValidation.Valid) {
      return SafeVerifyResult.InvalidNewCredential(validation)
    }
    val check = verify(currentSecret)
    if (check != SafeVerifyResult.Verified) return check
    return if (writeFreshVerifier(newType, newSecret)) {
      SafeVerifyResult.Verified
    } else {
      SafeVerifyResult.StorageUnavailable
    }
  }

  @Synchronized
  fun reset() {
    prefs.edit().clear().commit()
  }

  private fun writeFreshVerifier(type: SafeLockType, secret: String): Boolean {
    val effectiveIterations =
      (testIterationsOverride ?: iterations).coerceAtLeast(MIN_ALLOWED_ITERATIONS)
    val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
    val chars = secret.toCharArray()
    var hash: ByteArray? = null
    return try {
      hash = deriveKey(chars, salt, effectiveIterations)
      persistRecord(
        StoredAuthRecord(
          lockType = type,
          iterations = effectiveIterations,
          salt = salt,
          hash = hash,
          failedAttempts = 0,
          cooldownDurationMs = 0L,
          cooldownStartedEpochMs = 0L,
          cooldownStartedElapsedMs = 0L,
          bootCount = -1,
        ),
      )
    } finally {
      chars.fill('\u0000')
      hash?.fill(0)
    }
  }

  private fun computeRemainingCooldownMs(rec: StoredAuthRecord): Long {
    val duration = rec.cooldownDurationMs
    if (duration <= 0L) return 0L
    val curElapsed = nowElapsedMs()
    val curBoot = bootCountProvider()
    val sameBoot = rec.bootCount < 0 || curBoot < 0 || rec.bootCount == curBoot
    if (
      sameBoot && rec.cooldownStartedElapsedMs > 0L && curElapsed >= rec.cooldownStartedElapsedMs
    ) {
      val deltaElapsed = curElapsed - rec.cooldownStartedElapsedMs
      val remaining = (duration - deltaElapsed).coerceAtLeast(0L)
      // Checkpoint honest elapsed progress periodically so a subsequent reboot does not
      // restart an already partly-elapsed cooldown from its original full duration (N5).
      if (remaining > 0L && deltaElapsed >= COOLDOWN_CHECKPOINT_STEP_MS) {
        persistRecord(
          rec.copy(
            cooldownDurationMs = remaining,
            cooldownStartedEpochMs = nowEpochMs(),
            cooldownStartedElapsedMs = curElapsed,
            bootCount = curBoot,
          ),
        )
      }
      return remaining
    }
    // Device rebooted or monotonic clock reset while cooldown was active: re-anchor the
    // checkpointed remaining duration to the new boot's monotonic elapsed clock rather than
    // trusting mutable wall time.
    val curEpoch = nowEpochMs()
    persistRecord(
      rec.copy(
        cooldownStartedEpochMs = curEpoch,
        cooldownStartedElapsedMs = curElapsed,
        bootCount = curBoot,
      ),
    )
    return duration
  }

  private fun deriveKey(chars: CharArray, salt: ByteArray, iterCount: Int): ByteArray {
    val spec = PBEKeySpec(chars, salt, iterCount, HASH_BITS)
    return try {
      SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
      spec.clearPassword()
    }
  }

  private fun persistRecord(rec: StoredAuthRecord): Boolean {
    val json =
      JSONObject()
        .apply {
          put("v", 1)
          put("type", rec.lockType.name)
          put("iter", rec.iterations)
          put("salt", Base64.encodeToString(rec.salt, Base64.NO_WRAP))
          put("hash", Base64.encodeToString(rec.hash, Base64.NO_WRAP))
          put("fails", rec.failedAttempts)
          put("cdDur", rec.cooldownDurationMs)
          put("cdEpoch", rec.cooldownStartedEpochMs)
          put("cdElapsed", rec.cooldownStartedElapsedMs)
          put("boot", rec.bootCount)
        }
        .toString()
    val encrypted = cipher.encrypt(json) ?: return false
    return prefs.edit().putString(KEY_RECORD, encrypted).commit()
  }

  private fun readRecord(): StoredAuthRecord? {
    val encoded = prefs.getString(KEY_RECORD, null) ?: return null
    val plain = cipher.decrypt(encoded) ?: return null
    return runCatching {
      val obj = JSONObject(plain)
      if (obj.optInt("v", 0) != 1) return null
      val type =
        SafeLockType.entries.firstOrNull { it.name == obj.optString("type") } ?: return null
      val iter = obj.optInt("iter", 0)
      if (iter < MIN_ALLOWED_ITERATIONS) return null
      val salt = Base64.decode(obj.optString("salt", ""), Base64.NO_WRAP)
      val hash = Base64.decode(obj.optString("hash", ""), Base64.NO_WRAP)
      if (salt.size < 16 || hash.size != HASH_BITS / 8) return null
      StoredAuthRecord(
        lockType = type,
        iterations = iter,
        salt = salt,
        hash = hash,
        failedAttempts = obj.optInt("fails", 0).coerceAtLeast(0),
        cooldownDurationMs = obj.optLong("cdDur", 0L).coerceAtLeast(0L),
        cooldownStartedEpochMs = obj.optLong("cdEpoch", 0L).coerceAtLeast(0L),
        cooldownStartedElapsedMs = obj.optLong("cdElapsed", 0L).coerceAtLeast(0L),
        bootCount = obj.optInt("boot", -1),
      )
    }
      .getOrNull()
  }
}
