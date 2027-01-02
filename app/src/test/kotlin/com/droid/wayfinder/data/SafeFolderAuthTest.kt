// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * JCE AES-256-GCM test [TokenCipher] exercising full authenticated encryption in Robolectric tests.
 */
internal class JceAesGcmTestCipher : TokenCipher {
  private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
  private val rng = SecureRandom()

  override fun encrypt(plain: String): String? = runCatching {
    val iv = ByteArray(12).also(rng::nextBytes)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
    val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    Base64.encodeToString(iv + ct, Base64.NO_WRAP)
  }
    .getOrNull()

  override fun decrypt(encoded: String): String? = runCatching {
    val raw = Base64.decode(encoded, Base64.NO_WRAP)
    if (raw.size <= 12) return null
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw.copyOfRange(0, 12)))
    String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
  }
    .getOrNull()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafeFolderAuthTest {
  private lateinit var context: Context
  private lateinit var cipher: TokenCipher
  private var epochMs = 1_700_000_000_000L
  private var elapsedMs = 100_000L

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    context
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    cipher = JceAesGcmTestCipher()
    epochMs = 1_700_000_000_000L
    elapsedMs = 100_000L
  }

  private fun newAuth(): SafeFolderAuth =
    SafeFolderAuth(
      context = context,
      cipher = cipher,
      iterations = 2_000,
      nowEpochMs = { epochMs },
      nowElapsedMs = { elapsedMs },
    )

  @Test
  fun pinAndPasswordValidationEnforceFormatAndBounds() {
    assertEquals(
      SafeCredentialValidation.TooShort(4),
      SafeFolderAuth.validateNewCredential(SafeLockType.Pin, "123", "123"),
    )
    assertEquals(
      SafeCredentialValidation.PinDigitsOnly,
      SafeFolderAuth.validateNewCredential(SafeLockType.Pin, "12a4", "12a4"),
    )
    assertEquals(
      SafeCredentialValidation.TooLong(16),
      SafeFolderAuth.validateNewCredential(SafeLockType.Pin, "1".repeat(17), "1".repeat(17)),
    )
    assertEquals(
      SafeCredentialValidation.ConfirmationMismatch,
      SafeFolderAuth.validateNewCredential(SafeLockType.Pin, "1234", "1235"),
    )
    assertEquals(
      SafeCredentialValidation.Valid,
      SafeFolderAuth.validateNewCredential(SafeLockType.Pin, "9042", "9042"),
    )

    assertEquals(
      SafeCredentialValidation.TooShort(4),
      SafeFolderAuth.validateNewCredential(SafeLockType.Password, "abc", "abc"),
    )
    assertEquals(
      SafeCredentialValidation.TooLong(128),
      SafeFolderAuth.validateNewCredential(SafeLockType.Password, "x".repeat(129), "x".repeat(129)),
    )
    assertEquals(
      SafeCredentialValidation.Valid,
      SafeFolderAuth.validateNewCredential(
        SafeLockType.Password,
        "correct-horse-99!",
        "correct-horse-99!",
      ),
    )
  }

  @Test
  fun setupVerifyChangeLockAndResetPersistEncryptedRecord() {
    val auth = newAuth()
    assertFalse(auth.isConfigured())
    assertNull(auth.configuredLockType())
    assertEquals(SafeVerifyResult.NotConfigured, auth.verify("1234"))

    assertTrue(auth.setup(SafeLockType.Pin, "4829", "4829"))
    assertTrue(auth.isConfigured())
    assertEquals(SafeLockType.Pin, auth.configuredLockType())
    assertFalse(
      "Second setup without reset must be rejected",
      auth.setup(SafeLockType.Pin, "1111", "1111"),
    )

    // Verify raw SharedPreferences never stores the PIN in plaintext.
    val rawPrefs =
      context.getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE).all.toString()
    assertFalse("Raw prefs must not contain plaintext PIN", rawPrefs.contains("4829"))

    // Reload in a fresh SafeFolderAuth instance to confirm persistence across restarts.
    val reloaded = newAuth()
    assertEquals(SafeVerifyResult.Verified, reloaded.verify("4829"))
    assertTrue(reloaded.verify("0000") is SafeVerifyResult.WrongCredential)

    // Rotate from PIN to Password.
    assertTrue(
      reloaded.changeLock("9999", SafeLockType.Password, "newPass!42", "newPass!42")
        is SafeVerifyResult.WrongCredential,
    )
    assertEquals(
      SafeVerifyResult.Verified,
      reloaded.changeLock("4829", SafeLockType.Password, "newPass!42", "newPass!42"),
    )
    assertEquals(SafeLockType.Password, reloaded.configuredLockType())
    assertTrue(reloaded.verify("4829") is SafeVerifyResult.WrongCredential)
    assertEquals(SafeVerifyResult.Verified, reloaded.verify("newPass!42"))

    // Reset clears configuration completely.
    reloaded.reset()
    assertFalse(reloaded.isConfigured())
    assertEquals(SafeVerifyResult.NotConfigured, reloaded.verify("newPass!42"))
  }

  @Test
  fun bruteForceCooldownPersistsAcrossRestartsAndEscalates() {
    val auth = newAuth()
    assertTrue(auth.setup(SafeLockType.Pin, "7391", "7391"))

    for (attempt in 1..4) {
      val res = auth.verify("0000") as SafeVerifyResult.WrongCredential
      assertEquals(attempt, res.failedAttempts)
      assertEquals(0L, res.cooldownRemainingMs)
    }
    val fifth = auth.verify("0000") as SafeVerifyResult.WrongCredential
    assertEquals(5, fifth.failedAttempts)
    assertEquals(30_000L, fifth.cooldownRemainingMs)

    // Even the right PIN is blocked while cooldown is active, including in a newly created
    // instance.
    val restarted = newAuth()
    val blocked = restarted.verify("7391") as SafeVerifyResult.CooldownActive
    assertEquals(30_000L, blocked.remainingMs)

    elapsedMs += 10_000L
    epochMs += 10_000L
    assertEquals(20_000L, restarted.remainingCooldownMs())

    // Advance past the 30s cooldown: escalating to 10 failures triggers a 60s cooldown.
    elapsedMs += 25_000L
    epochMs += 25_000L
    assertEquals(0L, restarted.remainingCooldownMs())
    for (attempt in 6..9) {
      val res = restarted.verify("0000") as SafeVerifyResult.WrongCredential
      assertEquals(attempt, res.failedAttempts)
      assertEquals(0L, res.cooldownRemainingMs)
    }
    val tenth = restarted.verify("0000") as SafeVerifyResult.WrongCredential
    assertEquals(10, tenth.failedAttempts)
    assertEquals(60_000L, tenth.cooldownRemainingMs)

    // After 60s cooldown expires, valid credential succeeds and resets failure count to 0.
    elapsedMs += 61_000L
    epochMs += 61_000L
    assertEquals(SafeVerifyResult.Verified, restarted.verify("7391"))
    val afterResetFail = restarted.verify("0000") as SafeVerifyResult.WrongCredential
    assertEquals(1, afterResetFail.failedAttempts)
  }

  @Test
  fun tamperedCiphertextFailsClosedAsStorageCorrupted() {
    val auth = newAuth()
    assertTrue(auth.setup(SafeLockType.Password, "topSecret123", "topSecret123"))

    context
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString("auth_record_v1", "corrupted_payload")
      .commit()

    assertEquals(SafeVerifyResult.StorageCorrupted, auth.verify("topSecret123"))
  }

  @Test
  fun newLocksUseArgon2idAndLegacyPbkdf2RecordsAutoUpgradeOnVerify() {
    val auth = newAuth()
    assertTrue(auth.setup(SafeLockType.Pin, "2580", "2580"))
    assertTrue("New Safe Folder verifiers must use Argon2id (v2)", auth.isUsingArgon2idForTesting())
    assertEquals(SafeVerifyResult.Verified, auth.verify("2580"))

    // Manually inject a legacy v1 PBKDF2-HMAC-SHA256 encrypted record and confirm backward
    // compatibility
    // plus transparent upgrade to Argon2id v2 on the next successful verification.
    val salt = ByteArray(16) { (it + 1).toByte() }
    val iterations = 1_000
    val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
    val hash =
      factory
        .generateSecret(javax.crypto.spec.PBEKeySpec("6174".toCharArray(), salt, iterations, 256))
        .encoded
    val legacyJson =
      org.json
        .JSONObject()
        .apply {
          put("v", 1)
          put("type", SafeLockType.Pin.name)
          put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
          put("hash", Base64.encodeToString(hash, Base64.NO_WRAP))
          put("iter", iterations)
          put("fails", 0)
          put("cdDur", 0L)
          put("cdEpoch", 0L)
          put("cdElapsed", 0L)
          put("boot", -1)
        }
        .toString()
    val encryptedLegacy = cipher.encrypt(legacyJson)!!
    context
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString("auth_record_v1", encryptedLegacy)
      .commit()

    val upgraded = newAuth()
    assertFalse(
      "Injected legacy record must start as v1 PBKDF2",
      upgraded.isUsingArgon2idForTesting(),
    )
    assertTrue(upgraded.verify("0000") is SafeVerifyResult.WrongCredential)
    assertFalse(
      "Wrong credential must not migrate legacy v1 record",
      upgraded.isUsingArgon2idForTesting(),
    )

    assertEquals(SafeVerifyResult.Verified, upgraded.verify("6174"))
    assertTrue(
      "Successful verification must transparently upgrade v1 record to v2 Argon2id",
      upgraded.isUsingArgon2idForTesting(),
    )
    assertEquals(SafeVerifyResult.Verified, newAuth().verify("6174"))
  }

  @Test
  fun exportPasswordEnforcesEightCharMinimumRejectsWhitespaceAndRatesShortPasswordsWeak() {
    assertEquals(
      SafeCredentialValidation.TooShort(SafeFolderAuth.MIN_EXPORT_PASSWORD_LENGTH),
      SafeFolderAuth.validateExportPassword("1234567", "1234567"),
    )
    assertEquals(
      SafeCredentialValidation.TooShort(SafeFolderAuth.MIN_EXPORT_PASSWORD_LENGTH),
      SafeFolderAuth.validateExportPassword("        ", "        "),
    )
    assertEquals(
      SafeCredentialValidation.ConfirmationMismatch,
      SafeFolderAuth.validateExportPassword("12345678", "12345679"),
    )
    assertEquals(
      SafeCredentialValidation.Valid,
      SafeFolderAuth.validateExportPassword("12345678", "12345678"),
    )
    assertEquals(0, SafeFolderAuth.exportPasswordStrength("12345678"))
    assertEquals(0, SafeFolderAuth.exportPasswordStrength("short123456"))
    assertTrue(SafeFolderAuth.exportPasswordStrength("CorrectHorse99!") >= 2)
    // Whitespace-only Safe Folder passwords must also be rejected.
    assertEquals(
      SafeCredentialValidation.TooShort(SafeFolderAuth.MIN_PASSWORD_LENGTH),
      SafeFolderAuth.validateNewCredential(SafeLockType.Password, "    ", "    "),
    )
  }

  @Test
  fun clearCooldownPreservesEscalatingFailuresAndCapsPer24hWindow() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    ctx
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    var epoch = 1_700_000_000_000L
    var elapsed = 10_000L
    val auth =
      SafeFolderAuth(
        context = ctx,
        cipher =
          object : TokenCipher {
            override fun encrypt(plain: String): String = plain

            override fun decrypt(encoded: String): String = encoded
          },
        iterations = 1_000,
        nowEpochMs = { epoch },
        nowElapsedMs = { elapsed },
        bootCountProvider = { 1 },
      )
    assertTrue(auth.setup(SafeLockType.Pin, "1357", "1357"))
    repeat(5) { auth.verify("0000") }
    assertEquals(30_000L, auth.remainingCooldownMs())

    // First device-lock cooldown clear succeeds, keeping failedAttempts at 5 (so 5 more failures
    // hit 60s tier, NOT 30s).
    assertTrue(auth.clearCooldownAfterDeviceAuth())
    assertEquals(0L, auth.remainingCooldownMs())
    repeat(5) { auth.verify("0000") }
    assertEquals(60_000L, auth.remainingCooldownMs())

    // Second cooldown clear within the same 24h window MUST be rejected!
    assertFalse(
      "Second cooldown clear inside 24h must be rate-limited",
      auth.clearCooldownAfterDeviceAuth(),
    )
    assertEquals(60_000L, auth.remainingCooldownMs())

    // Transient cipher failure must yield StorageUnavailable (NEVER StorageCorrupted /
    // isCorrupted).
    val transientAuth =
      SafeFolderAuth(
        context = ctx,
        cipher =
          object : SafeFolderAuth.Companion.DetailedTokenCipher {
            override fun encrypt(plain: String): String? = null

            override fun decrypt(encoded: String): String? = null

            override fun decryptDetailed(encoded: String): SafeFolderAuth.Companion.DecryptOutcome =
              SafeFolderAuth.Companion.DecryptOutcome.TransientUnavailable
          },
        iterations = 1_000,
      )
    assertFalse(
      "Transient keystore outage must not mark auth corrupted",
      transientAuth.isCorrupted(),
    )
    assertTrue(transientAuth.isStorageUnavailable())
    assertEquals(SafeVerifyResult.StorageUnavailable, transientAuth.verify("1357"))
  }
}
