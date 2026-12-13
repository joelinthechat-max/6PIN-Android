package org.thoughtcrime.securesms.supabase

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
  private val refreshMutex = Mutex()
  suspend fun signUp(email: String, password: String, redirectTo: String? = null): SupabaseSignUpResult {
    require(email.isNotBlank()) { "Email is required." }
    require(password.isNotEmpty()) { "Password is required." }

    val response = JSONObject(
      restClient.request(
        method = "POST",
        path = "auth/v1/signup",
        queryParameters = redirectTo?.takeIf { it.isNotBlank() }?.let { mapOf("redirect_to" to it) } ?: emptyMap(),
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

  /**
   * Verifies the six-digit signup code sent by the Supabase confirmation template.
   * The template must include {{ .Token }} in addition to or instead of the confirmation link.
   */
  suspend fun verifySignupOtp(email: String, token: String): SupabaseSession {
    require(email.isNotBlank()) { "Email is required." }
    require(token.matches(Regex("^[0-9]{6}$"))) { "Enter the six-digit code from your email." }
    val response = JSONObject(
      restClient.request(
        method = "POST",
        path = "auth/v1/verify",
        body = JSONObject()
          .put("email", email.trim())
          .put("token", token)
          .put("type", "email")
          .toString(),
        authenticated = false
      )
    )
    val session = parseSession(response)
      ?: throw IllegalStateException("Supabase did not return a session after email verification.")
    sessionStore?.saveSession(session)
    return session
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

  /**
   * Sends Supabase's confirmation email again for an account that has not
   * completed email verification.
   */
  suspend fun resendSignupConfirmation(email: String, redirectTo: String? = null) {
    require(email.isNotBlank()) { "Email is required." }
    restClient.request(
      method = "POST",
      path = "auth/v1/resend",
      queryParameters = redirectTo?.takeIf { it.isNotBlank() }?.let { mapOf("redirect_to" to it) } ?: emptyMap(),
      body = JSONObject()
        .put("type", "signup")
        .put("email", email.trim())
        .toString(),
      authenticated = false
    )
  }

  /**
   * Requests a password-recovery email. The redirect must be allow-listed in
   * the Supabase Auth URL configuration and handled by the Android app.
   */
  suspend fun requestPasswordReset(email: String, redirectTo: String? = null) {
    require(email.isNotBlank()) { "Email is required." }
    val query = redirectTo?.takeIf { it.isNotBlank() }
      ?.let { mapOf("redirect_to" to it) }
      ?: emptyMap()
    restClient.request(
      method = "POST",
      path = "auth/v1/recover",
      queryParameters = query,
      body = JSONObject().put("email", email.trim()).toString(),
      authenticated = false
    )
  }

  /**
   * Exchanges the one-time email link token for a Supabase session.
   * Use type="email" for signup confirmation and type="recovery" for password
   * recovery. A returned session is encrypted in the configured session store.
   */
  suspend fun verifyEmailLink(tokenHash: String, type: String = "signup"): SupabaseSession {
    require(tokenHash.isNotBlank()) { "Verification token is required." }
    require(type == "signup" || type == "email" || type == "recovery") { "Unsupported email verification type." }

    val response = JSONObject(
      restClient.request(
        method = "POST",
        path = "auth/v1/verify",
        body = JSONObject()
          .put("token_hash", tokenHash)
          .put("type", type)
          .toString(),
        authenticated = false
      )
    )
    val session = parseSession(response)
      ?: throw IllegalStateException("Supabase Auth did not return a session after verification.")
    sessionStore?.saveSession(session)
    return session
  }

  /**
   * Completes password recovery after the user has verified the recovery link.
   */
  suspend fun updatePassword(newPassword: String) {
    require(newPassword.length >= 8) { "Password must contain at least 8 characters." }
    val session = refreshSessionIfNeeded()
      ?: throw IllegalStateException("A verified recovery session is required.")
    restClient.request(
      method = "PUT",
      path = "auth/v1/user",
      body = JSONObject().put("password", newPassword).toString(),
      authenticated = false,
      bearerToken = session.accessToken
    )
  }

  /**
   * Persists an access/refresh token pair returned by Supabase's email-link
   * redirect. The access token is validated against /auth/v1/user before use.
   */
  suspend fun adoptRedirectSession(
    accessToken: String,
    refreshToken: String,
    expiresInSeconds: Long
  ): SupabaseSession {
    require(accessToken.isNotBlank()) { "Access token is required." }
    require(refreshToken.isNotBlank()) { "Refresh token is required." }
    require(expiresInSeconds > 0L) { "Session expiry must be positive." }

    val user = JSONObject(
      restClient.request(
        method = "GET",
        path = "auth/v1/user",
        authenticated = false,
        bearerToken = accessToken
      )
    )
    val userId = user.optString("id")
    require(userId.isNotBlank()) { "Supabase did not identify the verified account." }

    return SupabaseSession(
      userId = userId,
      email = user.optString("email").takeIf { it.isNotBlank() },
      accessToken = accessToken,
      refreshToken = refreshToken,
      expiresAtEpochSeconds = System.currentTimeMillis() / 1000L + expiresInSeconds
    ).also { sessionStore?.saveSession(it) }
  }

  /** Clears a locally persisted session when the user chooses sign out. */
  fun signOutLocally() {
    sessionStore?.clearSession()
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
    return refreshMutex.withLock {
      val current = sessionStore?.currentSession() ?: return@withLock null
      val now = System.currentTimeMillis() / 1000L
      if (current.expiresAtEpochSeconds > now + minimumRemainingSeconds) {
        return@withLock current
      }
      val refreshToken = current.refreshToken
      if (refreshToken.isNullOrBlank()) {
        sessionStore.clearSession()
        return@withLock null
      }
      try {
        refreshSession(refreshToken)
      } catch (error: SupabaseApiException) {
        if (error.statusCode == 400 || error.statusCode == 401) sessionStore.clearSession()
        throw error
      }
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
