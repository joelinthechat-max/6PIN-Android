package org.thoughtcrime.securesms.auth

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.thoughtcrime.securesms.MainActivity
import org.thoughtcrime.securesms.supabase.SupabaseApiException
import org.thoughtcrime.securesms.supabase.SupabaseClientBundle
import org.thoughtcrime.securesms.supabase.SupabaseClientFactory
import org.thoughtcrime.securesms.supabase.SupabasePushRegistration

/**
 * 6PIN's Supabase email/password entry point.
 *
 * The Supabase session is persisted only by AndroidKeystoreSupabaseSessionStore.
 * This activity intentionally does not create or replace Signal Protocol keys.
 */
class SupabaseAuthActivity : AppCompatActivity() {
  private var clients: SupabaseClientBundle? = null
  private lateinit var emailInput: EditText
  private lateinit var passwordInput: EditText
  private lateinit var confirmPasswordInput: EditText
  private lateinit var statusText: TextView
  private lateinit var primaryButton: Button
  private lateinit var modeButton: Button
  private lateinit var resendButton: Button
  private lateinit var resetButton: Button
  private var recoveryMode = false
  private var createAccountMode = false
  private var busy = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    clients = runCatching { SupabaseClientFactory.create(this) }.getOrNull()
    buildScreen()

    if (clients == null) {
      showStatus("6PIN authentication is not configured. Check the Supabase project URL and publishable key in the app build configuration.")
      primaryButton.isEnabled = false
      modeButton.isEnabled = false
      resendButton.isEnabled = false
      return
    }

    val callbackUri = intent?.data
    if (callbackUri != null && callbackUri.scheme == "sixpin" && callbackUri.host == "auth") {
      handleAuthCallback(callbackUri)
    } else {
      restorePersistentSession()
    }
  }

  override fun onNewIntent(intent: android.content.Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    val callbackUri = intent.data
    if (callbackUri != null && callbackUri.scheme == "sixpin" && callbackUri.host == "auth") {
      handleAuthCallback(callbackUri)
    }
  }

  private fun buildScreen() {
    val scroll = ScrollView(this).apply {
      setBackgroundColor(Color.rgb(248, 249, 252))
      isFillViewport = true
    }
    val content = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER_HORIZONTAL
      setPadding(dp(28), dp(48), dp(28), dp(32))
    }

    val logo = TextView(this).apply {
      text = "6PIN"
      textSize = 36f
      setTextColor(Color.rgb(24, 38, 65))
      gravity = Gravity.CENTER
      letterSpacing = 0.12f
    }
    content.addView(logo, matchWrap())

    val subtitle = TextView(this).apply {
      text = "Private messaging starts here"
      textSize = 15f
      setTextColor(Color.rgb(92, 102, 120))
      gravity = Gravity.CENTER
      setPadding(0, dp(8), 0, dp(32))
    }
    content.addView(subtitle, matchWrap())

    val heading = TextView(this).apply {
      text = "Welcome to 6PIN"
      textSize = 23f
      setTextColor(Color.rgb(24, 38, 65))
      gravity = Gravity.CENTER
    }
    content.addView(heading, matchWrap())

    emailInput = field("Email address", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    passwordInput = field("Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    confirmPasswordInput = field("Confirm password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
      visibility = View.GONE
    }
    content.addView(emailInput, matchWrap(dp(24)))
    content.addView(passwordInput, matchWrap(dp(12)))
    content.addView(confirmPasswordInput, matchWrap(dp(12)))

    primaryButton = Button(this).apply {
      text = "Sign in"
      setOnClickListener { submitCredentials() }
    }
    content.addView(primaryButton, matchWrap(dp(22)))

    modeButton = Button(this).apply {
      text = "Create a new account"
      setOnClickListener { setCreateAccountMode(!createAccountMode) }
    }
    content.addView(modeButton, matchWrap(dp(8)))

    resetButton = Button(this).apply {
      text = "Forgot password?"
      setOnClickListener { requestPasswordReset() }
    }
    content.addView(resetButton, matchWrap(dp(4)))

    resendButton = Button(this).apply {
      text = "Resend verification email"
      setOnClickListener { resendVerification() }
    }
    content.addView(resendButton, matchWrap(dp(4)))

    statusText = TextView(this).apply {
      textSize = 14f
      setTextColor(Color.rgb(66, 76, 94))
      gravity = Gravity.CENTER
      setPadding(0, dp(18), 0, 0)
      text = "Sign in with your email and password."
    }
    content.addView(statusText, matchWrap())

    scroll.addView(content)
    setContentView(scroll)
  }

  private fun field(hintText: String, inputTypeValue: Int): EditText {
    return EditText(this).apply {
      hint = hintText
      inputType = inputTypeValue
      singleLine = true
      textSize = 16f
      setPadding(dp(14), dp(12), dp(14), dp(12))
      setTextColor(Color.rgb(24, 38, 65))
      setHintTextColor(Color.rgb(125, 133, 148))
      background = getDrawable(android.R.drawable.edit_text)
    }
  }

  private fun setCreateAccountMode(enabled: Boolean) {
    if (recoveryMode) return
    createAccountMode = enabled
    primaryButton.setOnClickListener { submitCredentials() }
    confirmPasswordInput.visibility = if (enabled) View.VISIBLE else View.GONE
    primaryButton.text = if (enabled) "Create account" else "Sign in"
    modeButton.text = if (enabled) "I already have an account" else "Create a new account"
    showStatus(if (enabled) "Use an email address you can access. 6PIN will send a verification email." else "Sign in with your email and password.")
  }

  private fun submitCredentials() {
    if (recoveryMode) {
      submitPasswordRecovery()
      return
    }
    if (busy) return
    val api = clients?.authApi ?: return
    val email = emailInput.text.toString().trim()
    val password = passwordInput.text.toString()
    if (email.isBlank() || password.isBlank()) {
      showStatus("Enter your email address and password.")
      return
    }
    if (createAccountMode && password != confirmPasswordInput.text.toString()) {
      showStatus("The passwords do not match.")
      return
    }
    if (createAccountMode && password.length < 8) {
      showStatus("Choose a password with at least 8 characters.")
      return
    }

    setBusy(true)
    lifecycleScope.launch {
      try {
        if (createAccountMode) {
          val result = api.signUp(email, password, redirectTo = AUTH_REDIRECT_URI)
          val session = result.session
          if (session == null) {
            showStatus("Account created. Check your email and follow the verification link, then return here to sign in.")
          } else {
            val user = api.getCurrentUser(session)
            if (isEmailConfirmed(user)) {
              openMainApp()
            } else {
              runCatching { api.signOut(session) }
              showStatus("Account created. Verify your email before signing in. Use Resend verification email if needed.")
            }
          }
        } else {
          val session = api.signInWithPassword(email, password)
          val user = api.getCurrentUser(session)
          if (!isEmailConfirmed(user)) {
            runCatching { api.signOut(session) }
            showStatus("Please verify your email before using 6PIN. You can request another verification email below.")
          } else {
            openMainApp()
          }
        }
      } catch (error: Exception) {
        showStatus(safeError(error))
      } finally {
        setBusy(false)
      }
    }
  }

  private fun restorePersistentSession() {
    val bundle = clients ?: return
    setBusy(true)
    lifecycleScope.launch {
      try {
        val session = bundle.authApi.refreshSessionIfNeeded()
        if (session != null) {
          val user = bundle.authApi.getCurrentUser(session)
          if (isEmailConfirmed(user)) {
            openMainApp()
            return@launch
          }
          bundle.authApi.signOutLocally()
        }
      } catch (error: SupabaseApiException) {
        if (error.statusCode == 400 || error.statusCode == 401) {
          bundle.authApi.signOutLocally()
        }
        showStatus("Could not verify the saved session. Check your connection and try again.")
      } catch (_: Exception) {
        showStatus("Could not verify the saved session. Check your connection and try again.")
      } finally {
        setBusy(false)
      }
    }
  }

  private fun handleAuthCallback(uri: Uri) {
    val parameters = uri.fragment.orEmpty()
      .split("&")
      .mapNotNull { part ->
        val pair = part.split("=", limit = 2)
        if (pair.size == 2) Uri.decode(pair[0]) to Uri.decode(pair[1]) else null
      }
      .toMap()
    val accessToken = parameters["access_token"].orEmpty()
    val refreshToken = parameters["refresh_token"].orEmpty()
    val type = parameters["type"].orEmpty()
    val expiresIn = parameters["expires_in"]?.toLongOrNull() ?: 3600L

    if (accessToken.isBlank() || refreshToken.isBlank() || type !in setOf("signup", "email", "recovery")) {
      showStatus("This email link is invalid or has expired. Request a new link and try again.")
      return
    }

    setBusy(true)
    lifecycleScope.launch {
      try {
        val session = clients?.authApi?.adoptRedirectSession(accessToken, refreshToken, expiresIn)
          ?: throw IllegalStateException("6PIN authentication is not configured.")
        if (type == "recovery") {
          recoveryMode = true
          emailInput.visibility = View.GONE
          passwordInput.hint = "New password"
          confirmPasswordInput.visibility = View.VISIBLE
          primaryButton.text = "Update password"
          primaryButton.setOnClickListener { submitPasswordRecovery() }
          modeButton.visibility = View.GONE
          resendButton.visibility = View.GONE
          resetButton.visibility = View.GONE
          showStatus("Choose a new password for your 6PIN account.")
        } else {
          val user = clients?.authApi?.getCurrentUser(session)
            ?: throw IllegalStateException("Could not verify the email link.")
          if (isEmailConfirmed(user)) {
            openMainApp()
          } else {
            showStatus("Email link accepted. Sign in to continue.")
          }
        }
      } catch (error: Exception) {
        showStatus(safeError(error))
      } finally {
        setBusy(false)
      }
    }
  }

  private fun submitPasswordRecovery() {
    if (busy) return
    val newPassword = passwordInput.text.toString()
    val confirmation = confirmPasswordInput.text.toString()
    if (newPassword.length < 8) {
      showStatus("Choose a password with at least 8 characters.")
      return
    }
    if (newPassword != confirmation) {
      showStatus("The passwords do not match.")
      return
    }

    val api = clients?.authApi ?: return
    setBusy(true)
    lifecycleScope.launch {
      try {
        api.updatePassword(newPassword)
        api.signOutLocally()
        recoveryMode = false
        emailInput.visibility = View.VISIBLE
        passwordInput.text.clear()
        passwordInput.hint = "Password"
        confirmPasswordInput.text.clear()
        confirmPasswordInput.visibility = View.GONE
        primaryButton.text = "Sign in"
        primaryButton.setOnClickListener { submitCredentials() }
        modeButton.visibility = View.VISIBLE
        resetButton.visibility = View.VISIBLE
        resendButton.visibility = View.VISIBLE
        setCreateAccountMode(false)
        showStatus("Password updated. Sign in with your new password.")
      } catch (error: Exception) {
        showStatus(safeError(error))
      } finally {
        setBusy(false)
      }
    }
  }

  private fun requestPasswordReset() {
    val email = emailInput.text.toString().trim()
    if (email.isBlank()) {
      showStatus("Enter your email address first.")
      return
    }
    performAuthRequest("Requesting password reset…") {
      clients?.authApi?.requestPasswordReset(email, redirectTo = AUTH_REDIRECT_URI)
      "If the account exists, Supabase will send password-recovery instructions to your email."
    }
  }

  private fun resendVerification() {
    val email = emailInput.text.toString().trim()
    if (email.isBlank()) {
      showStatus("Enter your email address first.")
      return
    }
    performAuthRequest("Sending verification email…") {
      clients?.authApi?.resendSignupConfirmation(email, redirectTo = AUTH_REDIRECT_URI)
      "If the account is awaiting verification, a new confirmation email has been requested."
    }
  }

  private fun performAuthRequest(loadingText: String, request: suspend () -> String) {
    if (busy) return
    setBusy(true)
    showStatus(loadingText)
    lifecycleScope.launch {
      try {
        showStatus(request())
      } catch (error: Exception) {
        showStatus(safeError(error))
      } finally {
        setBusy(false)
      }
    }
  }

  private fun isEmailConfirmed(user: JSONObject): Boolean {
    return !user.optString("email_confirmed_at").isNullOrBlank() &&
      user.optString("email_confirmed_at") != "null"
  }

  private fun safeError(error: Exception): String {
    return when (error) {
      is SupabaseApiException -> when (error.statusCode) {
        400, 401 -> "The email or password could not be accepted. Check your details and try again."
        403 -> "This account cannot sign in yet. Check your email verification."
        429 -> "Too many attempts. Wait a little and try again."
        else -> "6PIN could not complete the request. Please try again."
      }
      else -> error.message?.takeIf { it.isNotBlank() }?.take(180)
        ?: "6PIN could not complete the request. Please try again."
    }
  }

  private fun openMainApp() {
    SupabasePushRegistration.registerCurrentToken(this)
    startActivity(android.content.Intent(this, MainActivity::class.java).apply {
      flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
    })
    finish()
  }

  private fun setBusy(value: Boolean) {
    busy = value
    primaryButton.isEnabled = !value
    modeButton.isEnabled = !value
    resendButton.isEnabled = !value
    resetButton.isEnabled = !value
  }

  private fun showStatus(message: String) {
    if (::statusText.isInitialized) statusText.text = message
  }

  private companion object {
    const val AUTH_REDIRECT_URI = "sixpin://auth/callback"
  }

  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

  private fun matchWrap(marginTopDp: Int = 0): LinearLayout.LayoutParams {
    return LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT,
      LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply {
      if (marginTopDp > 0) this.topMargin = this@SupabaseAuthActivity.dp(marginTopDp)
    }
  }
}
