package org.thoughtcrime.securesms.supabase

import org.json.JSONObject

data class SupabaseSignUpResult(
  val userId: String,
  val email: String?,
  val session: SupabaseSession?
)

/**
 * Password-based Supabase Auth endpoints.
 *
 * The returned session must be handed to an encrypted session store by the app.
 * This class does not persist credentials or write them to logs.
 */
class SupabaseAuthApi(
  private val restClient: SupabaseRestClient,
  private val sessionStore: SupabaseSessionStore? = null
) {
  suspend fun signUp(email: String, password: String): SupabaseSignUpResult {
    require(email.isNotBlank()) { "Email is required." }
    require(password.isNotEmpty()) { "Password is required." }

    val response = JSONObject(
      restClient.request(
        method = "POST",
        path = "auth/v1/signup",
        body = JSONObject()
          .put("email", email.trim())
          .put("password", password)
          .toString(),
        authenticated = false
      )
    )

    val user = response.optJSONObject("user") ?: response
    val userId = user.optString("id")
    require(userId.isNotBlank()) { "Supabase Auth did not return a user ID." }

    val session = parseSession(response)
    session?.let { sessionStore?.saveSession(it) }

    return SupabaseSignUpResult(
      userId = userId,
      email = user.optString("email").takeIf { it.isNotBlank() },
      session = session
    )
  }

  suspend fun signInWithPassword(email: String, password: String): SupabaseSession {
    require(email.isNotBlank()) { "Email is required." }
    require(password.isNotEmpty()) { "Password is required." }

    val response = JSONObject(
      restClient.request(
        method = "POST",
        path = "auth/v1/token",
        queryParameters = mapOf("grant_type" to "password"),
        body = JSONObject()
          .put("email", email.trim())
          .put("password", password)
          .toString(),
        authenticated = false
      )
    )

    val session = parseSession(response)
      ?: throw IllegalStateException("Supabase Auth returned no usable session.")
    sessionStore?.saveSession(session)
    return session
  }

  suspend fun refreshSession(refreshToken: String): SupabaseSession {
    require(refreshToken.isNotBlank()) { "Refresh token is required." }

    val response = JSONObject(
      restClient.request(
        method = "POST",
        path = "auth/v1/token",
        queryParameters = mapOf("grant_type" to "refresh_token"),
        body = JSONObject().put("refresh_token", refreshToken).toString(),
        authenticated = false
      )
    )

    val session = parseSession(response)
      ?: throw IllegalStateException("Supabase Auth returned no refreshed session.")
    sessionStore?.saveSession(session)
    return session
  }

  /**
   * Refreshes the persisted session before it expires.
   *
   * Call this from the app's foreground/session lifecycle before authenticated
   * repository requests. Invalid refresh tokens clear the local session.
   */
  suspend fun refreshSessionIfNeeded(minimumRemainingSeconds: Long = 60L): SupabaseSession? {
    require(minimumRemainingSeconds >= 0L)
    val current = sessionStore?.currentSession() ?: return null
    val now = System.currentTimeMillis() / 1000L
    if (current.expiresAtEpochSeconds > now + minimumRemainingSeconds) return current

    val refreshToken = current.refreshToken
    if (refreshToken.isNullOrBlank()) {
      sessionStore.clearSession()
      return null
    }

    return try {
      refreshSession(refreshToken)
    } catch (error: SupabaseApiException) {
      if (error.statusCode == 400 || error.statusCode == 401) {
        sessionStore.clearSession()
      }
      throw error
    }
  }

  suspend fun getCurrentUser(session: SupabaseSession): JSONObject {
    return JSONObject(
      restClient.request(
        method = "GET",
        path = "auth/v1/user",
        authenticated = false,
        bearerToken = session.accessToken
      )
    )
  }

  suspend fun signOut(session: SupabaseSession) {
    restClient.request(
      method = "POST",
      path = "auth/v1/logout",
      authenticated = false,
      bearerToken = session.accessToken
    )
    sessionStore?.clearSession()
  }

  private fun parseSession(response: JSONObject): SupabaseSession? {
    val accessToken = response.optString("access_token")
    if (accessToken.isBlank()) return null

    val user = response.optJSONObject("user") ?: response
    val userId = user.optString("id")
    if (userId.isBlank()) return null

    val expiresAt = response.optLong(
      "expires_at",
      System.currentTimeMillis() / 1000L + response.optLong("expires_in", 3600L)
    )

    return SupabaseSession(
      userId = userId,
      email = user.optString("email").takeIf { it.isNotBlank() },
      accessToken = accessToken,
      refreshToken = response.optString("refresh_token").takeIf { it.isNotBlank() },
      expiresAtEpochSeconds = expiresAt
    )
  }
}
