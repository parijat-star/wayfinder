// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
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

  data object StorageCorrupted : SafeVerifyResult
}

/**
 * Manages Safe Folder's dedicated PIN / password credential verifier and brute-force rate limiting.
 *
 * The credential is stretched with `PBKDF2WithHmacSHA256` and a fresh 256-bit CSPRNG salt, and the
 * entire verifier + attempt counter record is encrypted at rest with a hardware-backed
 * `AndroidKeyStore` AES-256-GCM key (`SecretBox("wayfinder_safe_folder")`) in
 * `safe_folder_auth.xml`.
 */
class SafeFolderAuth(
  context: Context,
  private val cipher: TokenCipher = defaultCipher(),
  private val iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
  private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
  private val nowElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
  private val prefs: SharedPreferences =
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val secureRandom = SecureRandom()

  companion object {
    const val PREFS_NAME = "safe_folder_auth"
    const val KEYSTORE_ALIAS = "wayfinder_safe_folder"
    private const val KEY_RECORD = "auth_record_v1"

    const val MIN_PIN_LENGTH = 4
    const val MAX_PIN_LENGTH = 16
    const val MIN_PASSWORD_LENGTH = 4
    const val MAX_PASSWORD_LENGTH = 128

    const val DEFAULT_PBKDF2_ITERATIONS = 120_000
    private const val MIN_ALLOWED_ITERATIONS = 1_000
    private const val SALT_BYTES = 32
    private const val HASH_BITS = 256

    const val ATTEMPTS_PER_COOLDOWN_WINDOW = 5
    private const val COOLDOWN_TIER_1_MS = 30_000L
    private const val COOLDOWN_TIER_2_MS = 60_000L
    private const val COOLDOWN_TIER_3_MS = 300_000L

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

    internal fun cooldownDurationForFailures(failedAttempts: Int): Long {
      if (
        failedAttempts < ATTEMPTS_PER_COOLDOWN_WINDOW ||
          failedAttempts % ATTEMPTS_PER_COOLDOWN_WINDOW != 0
      ) {
        return 0L
      }
      return when (failedAttempts) {
        5 -> COOLDOWN_TIER_1_MS
        10 -> COOLDOWN_TIER_2_MS
        else -> COOLDOWN_TIER_3_MS
      }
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
  )

  @Synchronized fun isConfigured(): Boolean = prefs.contains(KEY_RECORD)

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

  @Synchronized
  fun verify(secret: String): SafeVerifyResult {
    if (!prefs.contains(KEY_RECORD)) return SafeVerifyResult.NotConfigured
    val rec = readRecord() ?: return SafeVerifyResult.StorageCorrupted

    val activeCooldown = computeRemainingCooldownMs(rec)
    if (activeCooldown > 0L) {
      return SafeVerifyResult.CooldownActive(activeCooldown)
    }

    val chars = secret.toCharArray()
    var candidateHash: ByteArray? = null
    return try {
      candidateHash = deriveKey(chars, rec.salt, rec.iterations)
      val matches = MessageDigest.isEqual(candidateHash, rec.hash)
      if (matches) {
        if (rec.failedAttempts != 0 || rec.cooldownDurationMs != 0L) {
          persistRecord(
            rec.copy(
              failedAttempts = 0,
              cooldownDurationMs = 0L,
              cooldownStartedEpochMs = 0L,
              cooldownStartedElapsedMs = 0L,
            ),
          )
        }
        SafeVerifyResult.Verified
      } else {
        val nextFailures = (rec.failedAttempts + 1).coerceAtMost(10_000)
        val cooldownMs = cooldownDurationForFailures(nextFailures)
        val epoch = if (cooldownMs > 0L) nowEpochMs() else 0L
        val elapsed = if (cooldownMs > 0L) nowElapsedMs() else 0L
        persistRecord(
          rec.copy(
            failedAttempts = nextFailures,
            cooldownDurationMs = cooldownMs,
            cooldownStartedEpochMs = epoch,
            cooldownStartedElapsedMs = elapsed,
          ),
        )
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
    val check = verify(currentSecret)
    if (check != SafeVerifyResult.Verified) return check
    if (validateNewCredential(newType, newSecret, confirmation) != SafeCredentialValidation.Valid) {
      return SafeVerifyResult.WrongCredential(failedAttempts = 0, cooldownRemainingMs = 0L)
    }
    return if (writeFreshVerifier(newType, newSecret)) {
      SafeVerifyResult.Verified
    } else {
      SafeVerifyResult.StorageCorrupted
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
    if (rec.cooldownStartedElapsedMs > 0L && curElapsed >= rec.cooldownStartedElapsedMs) {
      val deltaElapsed = curElapsed - rec.cooldownStartedElapsedMs
      return (duration - deltaElapsed).coerceAtLeast(0L)
    }
    val curEpoch = nowEpochMs()
    if (rec.cooldownStartedEpochMs > 0L && curEpoch >= rec.cooldownStartedEpochMs) {
      val deltaEpoch = curEpoch - rec.cooldownStartedEpochMs
      return (duration - deltaEpoch).coerceAtLeast(0L)
    }
    // Clock rolled backwards (e.g. reboot + manual clock rollback): enforce the full remaining
    // duration once
    // and re-anchor timestamps so cooldown cannot get stuck forever nor bypassed immediately.
    persistRecord(
      rec.copy(
        cooldownStartedEpochMs = curEpoch,
        cooldownStartedElapsedMs = curElapsed,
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
      )
    }
      .getOrNull()
  }
}
