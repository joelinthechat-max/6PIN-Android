package org.thoughtcrime.securesms.supabase

import android.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.thoughtcrime.securesms.BuildConfig

/**
 * Public client configuration for the 6PIN Supabase project.
 *
 * The publishable key is intended for mobile clients and is constrained by RLS.
 * A service-role/secret key must never be supplied here.
 */
data class SupabaseConfiguration(
  val baseUrl: HttpUrl,
  val publishableKey: String
) {
  init {
    require(baseUrl.isHttps) { "Supabase must use HTTPS." }
    require(baseUrl.encodedPath == "/" || baseUrl.encodedPath.isEmpty()) {
      "Supabase base URL must not contain a path."
    }
    require(publishableKey.isNotBlank()) { "SUPABASE_PUBLISHABLE_KEY is not configured." }
    require(!publishableKey.startsWith("sb_secret_") && !isLegacyPrivilegedKey(publishableKey)) {
      "A Supabase secret/service-role key must never be used in the Android app."
    }
  }

  companion object {
    private fun isLegacyPrivilegedKey(key: String): Boolean {
      val segments = key.split('.')
      if (segments.size != 3) return false

      return runCatching {
        val payload = Base64.decode(
          segments[1],
          Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val role = JSONObject(String(payload, Charsets.UTF_8)).optString("role")
        role == "service_role" || role == "supabase_admin"
      }.getOrDefault(false)
    }

    fun fromBuildConfig(): SupabaseConfiguration? {
      val url = BuildConfig.SUPABASE_URL.trim()
      val key = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
      if (url.isEmpty() || key.isEmpty()) return null

      val parsedUrl = url.toHttpUrlOrNull() ?: return null
      return SupabaseConfiguration(parsedUrl, key)
    }
  }
}

/**
 * The app must implement this with its encrypted, device-local session storage.
 * Do not persist access or refresh tokens in ordinary preferences or logs.
 */
fun interface SupabaseSessionProvider {
  fun currentSession(): SupabaseSession?
}

interface SupabaseSessionStore : SupabaseSessionProvider {
  fun saveSession(session: SupabaseSession)
  fun clearSession()
}

/**
 * Tokens are deliberately excluded from toString() to reduce accidental log exposure.
 */
class SupabaseSession(
  val userId: String,
  val email: String?,
  internal val accessToken: String,
  internal val refreshToken: String?,
  val expiresAtEpochSeconds: Long
) {
  init {
    require(userId.isNotBlank())
    require(accessToken.isNotBlank())
  }

  override fun toString(): String =
    "SupabaseSession(userId=$userId, email=$email, expiresAtEpochSeconds=$expiresAtEpochSeconds)"
}
