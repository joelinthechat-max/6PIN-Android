package org.thoughtcrime.securesms.supabase

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class SupabaseClientContractTest {
  @Test
  fun encryptedTextPayloadAcceptsPositiveVersion() {
    val payload = SupabaseEncryptedTextPayload(
      encodedCiphertext = "base64-encoded-libsignal-ciphertext",
      encryptionVersion = 1
    )

    assertEquals(1, payload.encryptionVersion)
  }

  @Test
  fun encryptedTextPayloadRejectsBlankContent() {
    expectIllegalArgument {
      SupabaseEncryptedTextPayload(encodedCiphertext = " ", encryptionVersion = 1)
    }
  }

  @Test
  fun encryptedTextPayloadRejectsInvalidEncryptionVersions() {
    expectIllegalArgument {
      SupabaseEncryptedTextPayload(encodedCiphertext = "ciphertext", encryptionVersion = 0)
    }
  }

  @Test
  fun clientConfigurationRejectsSecretKeys() {
    expectIllegalArgument {
      SupabaseConfiguration(
        baseUrl = "https://example.supabase.co".toHttpUrl(),
        publishableKey = "sb_secret_do_not_use_in_mobile"
      )
    }
  }

  private fun expectIllegalArgument(block: () -> Unit) {
    try {
      block()
      fail("Expected IllegalArgumentException.")
    } catch (_: IllegalArgumentException) {
      // Expected.
    }
  }
}
