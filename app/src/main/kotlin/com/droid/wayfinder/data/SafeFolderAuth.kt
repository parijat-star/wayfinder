// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.VisibleForTesting
import java.nio.CharBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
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
 * New verifiers (`v2`) use OWASP 2023 recommended memory-hard **Argon2id** (`19 MiB`, `t = 2`, `p =
 * 1`) with a fresh 256-bit CSPRNG salt (~100–250 ms on mobile ARM64, dramatically faster AND
 * stronger against GPU/ASIC attacks than pure-Java 600k PBKDF2). Legacy `v1` PBKDF2-HMAC-SHA256
 * records remain verifiable and are transparently upgraded to `v2` Argon2id on the next successful
 * unlock. The entire verifier + attempt counter record is encrypted at rest with a cached
 * hardware-backed `AndroidKeyStore` AES-256-GCM key (`wayfinder_safe_folder`) in
 * `safe_folder_auth.xml`.
 *
 * Security invariants:
 * - Failed-attempt counters and exponential backoff cooldowns are persisted **before** key
 *   derivation runs, failing closed as [SafeVerifyResult.StorageUnavailable] if persistence fails
 *   so transient Keystore or disk-full errors can neither grant unlimited guessing nor trigger
 *   lock-recreation recovery (N1).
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
    /**
     * Minimum length for offline WinZip AE-2 (1,000 PBKDF2-SHA1 iterations) backup ZIP passwords;
     * 12+ recommended.
     */
    const val MIN_EXPORT_PASSWORD_LENGTH = 8
    /** Recommended password length for offline encrypted backup ZIPs stored in public Downloads. */
    const val RECOMMENDED_EXPORT_PASSWORD_LENGTH = 12

    // OWASP 2023 recommended Argon2id baseline (19 MiB, 2 iterations, 1 lane).
    const val DEFAULT_ARGON2_MEMORY_KIB = 19_456
    const val DEFAULT_ARGON2_ITERATIONS = 2
    const val DEFAULT_ARGON2_PARALLELISM = 1
    private const val MIN_ALLOWED_ARGON2_MEMORY_KIB = 1_024
    private const val MIN_ALLOWED_ARGON2_ITERATIONS = 1
    private const val MIN_ALLOWED_ARGON2_PARALLELISM = 1
    private const val MAX_ALLOWED_ARGON2_MEMORY_KIB = 262_144 // 256 MiB DoS cap
    private const val MAX_ALLOWED_ARGON2_ITERATIONS = 16
    private const val MAX_ALLOWED_ARGON2_PARALLELISM = 4

    // Legacy v1 PBKDF2-HMAC-SHA256 default (kept for backward compatibility & auto-migration).
    const val DEFAULT_PBKDF2_ITERATIONS = 600_000
    private const val MIN_ALLOWED_ITERATIONS = 1_000
    private const val MAX_ALLOWED_PBKDF2_ITERATIONS = 2_000_000
    private const val SALT_BYTES = 32
    private const val HASH_BITS = 256
    private const val HASH_BYTES = HASH_BITS / 8
    private const val RECORD_VERSION_PBKDF2 = 1
    private const val RECORD_VERSION_ARGON2ID = 2

    const val ATTEMPTS_PER_COOLDOWN_WINDOW = 5
    private const val COOLDOWN_TIER_1_MS = 30_000L // 30s at 5 failures
    private const val COOLDOWN_TIER_2_MS = 60_000L // 1m at 10 failures
    private const val COOLDOWN_TIER_3_MS = 300_000L // 5m at 15 failures
    private const val COOLDOWN_TIER_4_MS = 900_000L // 15m at 20 failures
    private const val COOLDOWN_TIER_5_MS = 3_600_000L // 1h at 25..29 failures
    private const val COOLDOWN_TIER_6_BASE_MS = 14_400_000L // 4h at 30+, doubling per 5 up to 24h
    private const val MAX_COOLDOWN_MS = 86_400_000L // 24h cap per attempt
    private const val COOLDOWN_CHECKPOINT_STEP_MS = 5_000L
    private const val COOLDOWN_CLEAR_WINDOW_MS =
      86_400_000L // 24h window for device-lock cooldown clears
    const val MAX_COOLDOWN_CLEARS_PER_24H = 1

    @VisibleForTesting internal var testCipherOverride: TokenCipher? = null

    @VisibleForTesting internal var testIterationsOverride: Int? = null

    @VisibleForTesting internal var testArgon2MemoryKiBOverride: Int? = null

    internal sealed interface DecryptOutcome {
      data class Plain(val text: String) : DecryptOutcome

      data object PermanentCorrupted : DecryptOutcome

      data object TransientUnavailable : DecryptOutcome
    }

    internal interface DetailedTokenCipher : TokenCipher {
      fun decryptDetailed(encoded: String): DecryptOutcome

      fun deleteKey() {}
    }

    fun defaultCipher(): TokenCipher =
      object : DetailedTokenCipher {
        private val keystore = CachedKeystoreTokenCipher(KEYSTORE_ALIAS)

        override fun encrypt(plain: String): String? =
          (testCipherOverride ?: keystore).encrypt(plain)

        override fun decrypt(encoded: String): String? =
          (testCipherOverride ?: keystore).decrypt(encoded)

        override fun decryptDetailed(encoded: String): DecryptOutcome {
          val override = testCipherOverride
          if (override != null) {
            return if (override is DetailedTokenCipher) {
              override.decryptDetailed(encoded)
            } else {
              override.decrypt(encoded)?.let(DecryptOutcome::Plain)
                ?: DecryptOutcome.PermanentCorrupted
            }
          }
          return keystore.decryptDetailed(encoded)
        }

        override fun deleteKey() {
          val override = testCipherOverride
          if (override is DetailedTokenCipher) {
            override.deleteKey()
          } else if (override == null) {
            keystore.deleteKey()
          }
        }
      }

    /**
     * Caches the [AndroidKeyStore] AES-256-GCM [SecretKey] handle in memory so verifying a Safe
     * Folder credential avoids redundant `KeyStore.load(null)` + `getKey()` Binder IPCs while still
     * invalidating and retrying once if the handle becomes stale.
     */
    private class CachedKeystoreTokenCipher(private val alias: String) : DetailedTokenCipher {
      @Volatile private var cachedKey: SecretKey? = null
      private val keyLock = Any()

      private fun loadOrCreateKey(forceReload: Boolean = false): SecretKey {
        if (!forceReload)
          cachedKey?.let {
            return it
          }
        synchronized(keyLock) {
          if (!forceReload)
            cachedKey?.let {
              return it
            }
          val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
          val existing = ks.getKey(alias, null) as? SecretKey
          if (existing != null) {
            cachedKey = existing
            return existing
          }
          val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
          gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
              )
              .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
              .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
              .setKeySize(256)
              .setRandomizedEncryptionRequired(true)
              .setUnlockedDeviceRequired(true)
              .build(),
          )
          return gen.generateKey().also { cachedKey = it }
        }
      }

      override fun deleteKey() {
        synchronized(keyLock) {
          cachedKey = null
          runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
          }
        }
      }

      override fun encrypt(plain: String): String? = runCatching {
        encryptWithKey(loadOrCreateKey(forceReload = false), plain)
      }
        .recoverCatching {
          cachedKey = null
          encryptWithKey(loadOrCreateKey(forceReload = true), plain)
        }
        .getOrNull()

      override fun decrypt(encoded: String): String? =
        (decryptDetailed(encoded) as? DecryptOutcome.Plain)?.text

      override fun decryptDetailed(encoded: String): DecryptOutcome {
        val first = runCatching { decryptWithKey(loadOrCreateKey(forceReload = false), encoded) }
        if (first.isSuccess) {
          return first.getOrNull()?.let(DecryptOutcome::Plain) ?: DecryptOutcome.PermanentCorrupted
        }
        cachedKey = null
        val second = runCatching { decryptWithKey(loadOrCreateKey(forceReload = true), encoded) }
        if (second.isSuccess) {
          return second.getOrNull()?.let(DecryptOutcome::Plain) ?: DecryptOutcome.PermanentCorrupted
        }
        val err = second.exceptionOrNull()
        return classifyDecryptError(err)
      }

      private fun classifyDecryptError(err: Throwable?): DecryptOutcome {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
          when (cur) {
            is android.security.keystore.UserNotAuthenticatedException ->
              return DecryptOutcome.TransientUnavailable
            is android.security.keystore.KeyPermanentlyInvalidatedException,
            is javax.crypto.AEADBadTagException,
            is javax.crypto.BadPaddingException,
            is javax.crypto.IllegalBlockSizeException,
            is java.security.UnrecoverableKeyException,
            is IllegalArgumentException -> return DecryptOutcome.PermanentCorrupted
            is java.security.InvalidKeyException -> return DecryptOutcome.PermanentCorrupted
          }
          cur = cur.cause
        }
        return DecryptOutcome.TransientUnavailable
      }

      private fun encryptWithKey(key: SecretKey, plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
      }

      private fun decryptWithKey(key: SecretKey, encoded: String): String? {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        if (raw.size <= 12) return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        return String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
      }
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
     * Validates an offline encrypted backup password (minimum [MIN_EXPORT_PASSWORD_LENGTH] = 8
     * characters because WinZip AE-2 mandates 1,000 PBKDF2-HMAC-SHA1 iterations;
     * [RECOMMENDED_EXPORT_PASSWORD_LENGTH] = 12+ characters is surfaced as a strength advisory).
     */
    fun validateExportPassword(
      password: String,
      confirmation: String? = null,
    ): SafeCredentialValidation {
      if (password.isBlank() || password.length < MIN_EXPORT_PASSWORD_LENGTH) {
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
      if (password.length < RECOMMENDED_EXPORT_PASSWORD_LENGTH) return 0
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
        password.length >= RECOMMENDED_EXPORT_PASSWORD_LENGTH && classes >= 3 && uniqueChars >= 7 ->
          2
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
          if (secret.isBlank() || secret.length < MIN_PASSWORD_LENGTH)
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

  private enum class KdfAlgorithm {
    Pbkdf2HmacSha256,
    Argon2id,
  }

  private data class StoredAuthRecord(
    val lockType: SafeLockType,
    val kdf: KdfAlgorithm = KdfAlgorithm.Argon2id,
    val iterations: Int,
    val memoryKiB: Int = 0,
    val parallelism: Int = 1,
    val salt: ByteArray,
    val hash: ByteArray,
    val failedAttempts: Int,
    val cooldownDurationMs: Long,
    val cooldownStartedEpochMs: Long,
    val cooldownStartedElapsedMs: Long,
    val bootCount: Int = -1,
    val cooldownClearWindowStartEpochMs: Long = 0L,
    val cooldownClearsInWindow: Int = 0,
  )

  private sealed interface RecordReadResult {
    data object Missing : RecordReadResult

    data class Ok(val record: StoredAuthRecord) : RecordReadResult

    data object Corrupted : RecordReadResult

    data object Unavailable : RecordReadResult
  }

  @Synchronized fun isConfigured(): Boolean = prefs.contains(KEY_RECORD)

  @Synchronized
  fun isCorrupted(): Boolean =
    prefs.contains(KEY_RECORD) && readRecordDetailed() is RecordReadResult.Corrupted

  @Synchronized
  fun isStorageUnavailable(): Boolean =
    prefs.contains(KEY_RECORD) && readRecordDetailed() is RecordReadResult.Unavailable

  @Synchronized
  fun configuredLockType(): SafeLockType? =
    (readRecordDetailed() as? RecordReadResult.Ok)?.record?.lockType

  @Synchronized
  fun remainingCooldownMs(): Long {
    val rec = (readRecordDetailed() as? RecordReadResult.Ok)?.record ?: return 0L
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
   * device screen lock (N5). NEVER unlocks Safe Folder, NEVER modifies the Safe Folder
   * PIN/password, preserves the escalating [StoredAuthRecord.failedAttempts] counter, and allows at
   * most [MAX_COOLDOWN_CLEARS_PER_24H] clear per 24-hour window so device-lock auth cannot be
   * cycled to brute-force a short PIN.
   */
  @Synchronized
  fun clearCooldownAfterDeviceAuth(): Boolean {
    val rec = (readRecordDetailed() as? RecordReadResult.Ok)?.record ?: return false
    if (rec.cooldownDurationMs == 0L) return true
    val now = nowEpochMs()
    val windowActive =
      rec.cooldownClearWindowStartEpochMs > 0L &&
        now >= rec.cooldownClearWindowStartEpochMs &&
        (now - rec.cooldownClearWindowStartEpochMs) < COOLDOWN_CLEAR_WINDOW_MS
    val usedInWindow = if (windowActive) rec.cooldownClearsInWindow else 0
    if (usedInWindow >= MAX_COOLDOWN_CLEARS_PER_24H) return false
    val nextWindowStart = if (windowActive) rec.cooldownClearWindowStartEpochMs else now
    return persistRecord(
      rec.copy(
        cooldownDurationMs = 0L,
        cooldownStartedEpochMs = 0L,
        cooldownStartedElapsedMs = 0L,
        bootCount = -1,
        cooldownClearWindowStartEpochMs = nextWindowStart,
        cooldownClearsInWindow = usedInWindow + 1,
      ),
    )
  }

  @Synchronized
  fun verify(secret: String): SafeVerifyResult {
    if (!prefs.contains(KEY_RECORD)) return SafeVerifyResult.NotConfigured
    val rec =
      when (val read = readRecordDetailed()) {
        RecordReadResult.Missing -> return SafeVerifyResult.NotConfigured
        RecordReadResult.Corrupted -> return SafeVerifyResult.StorageCorrupted
        RecordReadResult.Unavailable -> return SafeVerifyResult.StorageUnavailable
        is RecordReadResult.Ok -> read.record
      }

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
    var upgradedHash: ByteArray? = null
    return try {
      candidateHash = deriveKeyForRecord(chars, rec)
      val matches = MessageDigest.isEqual(candidateHash, rec.hash)
      if (matches) {
        // Transparently upgrade legacy v1 PBKDF2 records to v2 OWASP Argon2id on successful unlock.
        val cleared =
          if (rec.kdf != KdfAlgorithm.Argon2id) {
            val freshSalt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
            val (memKiB, argonIters, argonParallel) = effectiveArgon2Params()
            upgradedHash = deriveArgon2id(chars, freshSalt, memKiB, argonIters, argonParallel)
            StoredAuthRecord(
              lockType = rec.lockType,
              kdf = KdfAlgorithm.Argon2id,
              iterations = argonIters,
              memoryKiB = memKiB,
              parallelism = argonParallel,
              salt = freshSalt,
              hash = upgradedHash,
              failedAttempts = 0,
              cooldownDurationMs = 0L,
              cooldownStartedEpochMs = 0L,
              cooldownStartedElapsedMs = 0L,
              bootCount = -1,
            )
          } else {
            rec.copy(
              failedAttempts = 0,
              cooldownDurationMs = 0L,
              cooldownStartedEpochMs = 0L,
              cooldownStartedElapsedMs = 0L,
              bootCount = -1,
              cooldownClearWindowStartEpochMs = 0L,
              cooldownClearsInWindow = 0,
            )
          }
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
      upgradedHash?.fill(0)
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
    (cipher as? DetailedTokenCipher)?.deleteKey()
  }

  private fun effectiveArgon2Params(): Triple<Int, Int, Int> {
    val customTest =
      testArgon2MemoryKiBOverride
        ?: if (testIterationsOverride != null || iterations != DEFAULT_PBKDF2_ITERATIONS) {
          MIN_ALLOWED_ARGON2_MEMORY_KIB
        } else null
    val memKiB =
      (customTest ?: DEFAULT_ARGON2_MEMORY_KIB).coerceIn(
        MIN_ALLOWED_ARGON2_MEMORY_KIB,
        MAX_ALLOWED_ARGON2_MEMORY_KIB,
      )
    val iters =
      if (customTest != null) {
        MIN_ALLOWED_ARGON2_ITERATIONS
      } else {
        DEFAULT_ARGON2_ITERATIONS
      }
    return Triple(memKiB, iters, DEFAULT_ARGON2_PARALLELISM)
  }

  private fun writeFreshVerifier(type: SafeLockType, secret: String): Boolean {
    val (memKiB, argonIters, argonParallel) = effectiveArgon2Params()
    val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
    val chars = secret.toCharArray()
    var hash: ByteArray? = null
    return try {
      hash = deriveArgon2id(chars, salt, memKiB, argonIters, argonParallel)
      persistRecord(
        StoredAuthRecord(
          lockType = type,
          kdf = KdfAlgorithm.Argon2id,
          iterations = argonIters,
          memoryKiB = memKiB,
          parallelism = argonParallel,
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

  private fun deriveKeyForRecord(chars: CharArray, rec: StoredAuthRecord): ByteArray =
    when (rec.kdf) {
      KdfAlgorithm.Argon2id ->
        deriveArgon2id(chars, rec.salt, rec.memoryKiB, rec.iterations, rec.parallelism)
      KdfAlgorithm.Pbkdf2HmacSha256 -> derivePbkdf2(chars, rec.salt, rec.iterations)
    }

  private fun deriveArgon2id(
    chars: CharArray,
    salt: ByteArray,
    memoryKiB: Int,
    iterCount: Int,
    parallelism: Int,
  ): ByteArray {
    val byteBuf = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
    val pwBytes = ByteArray(byteBuf.remaining())
    byteBuf.get(pwBytes)
    if (byteBuf.hasArray()) byteBuf.array().fill(0)
    return try {
      val params =
        Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
          .withVersion(Argon2Parameters.ARGON2_VERSION_13)
          .withSalt(salt)
          .withMemoryAsKB(memoryKiB)
          .withIterations(iterCount)
          .withParallelism(parallelism)
          .build()
      val gen = Argon2BytesGenerator()
      gen.init(params)
      ByteArray(HASH_BYTES).also { out -> gen.generateBytes(pwBytes, out) }
    } finally {
      pwBytes.fill(0)
    }
  }

  private fun derivePbkdf2(chars: CharArray, salt: ByteArray, iterCount: Int): ByteArray {
    val spec = PBEKeySpec(chars, salt, iterCount, HASH_BITS)
    return try {
      SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
      spec.clearPassword()
    }
  }

  @VisibleForTesting
  internal fun isUsingArgon2idForTesting(): Boolean =
    (readRecordDetailed() as? RecordReadResult.Ok)?.record?.kdf == KdfAlgorithm.Argon2id

  private fun persistRecord(rec: StoredAuthRecord): Boolean {
    val json =
      JSONObject()
        .apply {
          val version =
            if (rec.kdf == KdfAlgorithm.Argon2id) RECORD_VERSION_ARGON2ID else RECORD_VERSION_PBKDF2
          put("v", version)
          put("type", rec.lockType.name)
          put("iter", rec.iterations)
          if (rec.kdf == KdfAlgorithm.Argon2id) {
            put("memKiB", rec.memoryKiB)
            put("par", rec.parallelism)
          }
          put("salt", Base64.encodeToString(rec.salt, Base64.NO_WRAP))
          put("hash", Base64.encodeToString(rec.hash, Base64.NO_WRAP))
          put("fails", rec.failedAttempts)
          put("cdDur", rec.cooldownDurationMs)
          put("cdEpoch", rec.cooldownStartedEpochMs)
          put("cdElapsed", rec.cooldownStartedElapsedMs)
          put("boot", rec.bootCount)
          put("cdClrWin", rec.cooldownClearWindowStartEpochMs)
          put("cdClrCnt", rec.cooldownClearsInWindow)
        }
        .toString()
    val encrypted = cipher.encrypt(json) ?: return false
    return prefs.edit().putString(KEY_RECORD, encrypted).commit()
  }

  private fun readRecordDetailed(): RecordReadResult {
    val encoded = prefs.getString(KEY_RECORD, null) ?: return RecordReadResult.Missing
    val plain =
      if (cipher is DetailedTokenCipher) {
        when (val dec = cipher.decryptDetailed(encoded)) {
          is DecryptOutcome.Plain -> dec.text
          DecryptOutcome.PermanentCorrupted -> return RecordReadResult.Corrupted
          DecryptOutcome.TransientUnavailable -> return RecordReadResult.Unavailable
        }
      } else {
        cipher.decrypt(encoded) ?: return RecordReadResult.Corrupted
      }
    val parsed = runCatching {
      val obj = JSONObject(plain)
      val version = obj.optInt("v", 0)
      val type =
        SafeLockType.entries.firstOrNull { it.name == obj.optString("type") }
          ?: return@runCatching null
      val salt = Base64.decode(obj.optString("salt", ""), Base64.NO_WRAP)
      val hash = Base64.decode(obj.optString("hash", ""), Base64.NO_WRAP)
      if (salt.size < 16 || hash.size != HASH_BYTES) return@runCatching null

      val kdf: KdfAlgorithm
      val iter: Int
      val memKiB: Int
      val par: Int
      when (version) {
        RECORD_VERSION_PBKDF2 -> {
          kdf = KdfAlgorithm.Pbkdf2HmacSha256
          iter = obj.optInt("iter", 0)
          if (iter !in MIN_ALLOWED_ITERATIONS..MAX_ALLOWED_PBKDF2_ITERATIONS)
            return@runCatching null
          memKiB = 0
          par = 1
        }
        RECORD_VERSION_ARGON2ID -> {
          kdf = KdfAlgorithm.Argon2id
          iter = obj.optInt("iter", 0)
          memKiB = obj.optInt("memKiB", 0)
          par = obj.optInt("par", 0)
          if (iter !in MIN_ALLOWED_ARGON2_ITERATIONS..MAX_ALLOWED_ARGON2_ITERATIONS)
            return@runCatching null
          if (memKiB !in MIN_ALLOWED_ARGON2_MEMORY_KIB..MAX_ALLOWED_ARGON2_MEMORY_KIB)
            return@runCatching null
          if (par !in MIN_ALLOWED_ARGON2_PARALLELISM..MAX_ALLOWED_ARGON2_PARALLELISM)
            return@runCatching null
        }
        else -> return@runCatching null
      }

      StoredAuthRecord(
        lockType = type,
        kdf = kdf,
        iterations = iter,
        memoryKiB = memKiB,
        parallelism = par,
        salt = salt,
        hash = hash,
        failedAttempts = obj.optInt("fails", 0).coerceAtLeast(0),
        cooldownDurationMs = obj.optLong("cdDur", 0L).coerceAtLeast(0L),
        cooldownStartedEpochMs = obj.optLong("cdEpoch", 0L).coerceAtLeast(0L),
        cooldownStartedElapsedMs = obj.optLong("cdElapsed", 0L).coerceAtLeast(0L),
        bootCount = obj.optInt("boot", -1),
        cooldownClearWindowStartEpochMs = obj.optLong("cdClrWin", 0L).coerceAtLeast(0L),
        cooldownClearsInWindow = obj.optInt("cdClrCnt", 0).coerceAtLeast(0),
      )
    }
      .getOrNull()
    return if (parsed != null) RecordReadResult.Ok(parsed) else RecordReadResult.Corrupted
  }
}
