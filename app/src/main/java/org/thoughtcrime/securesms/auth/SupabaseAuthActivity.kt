package org.thoughtcrime.securesms.auth

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.provider.OpenableColumns
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.thoughtcrime.securesms.supabase.SupabaseApiException
import org.thoughtcrime.securesms.supabase.SupabaseClientBundle
import org.thoughtcrime.securesms.supabase.SupabaseClientFactory
import org.thoughtcrime.securesms.supabase.SupabasePushRegistration
import org.thoughtcrime.securesms.supabase.SupabaseLibsignalManager
import org.thoughtcrime.securesms.supabase.SupabaseEncryptedMessageCache
import org.thoughtcrime.securesms.supabase.SupabaseSignalProtocolStore
import org.thoughtcrime.securesms.supabase.EncryptedAttachmentService
import org.thoughtcrime.securesms.supabase.DecryptedSixPinAttachment
import java.util.UUID

private const val SIXPIN_MAX_ATTACHMENT_BYTES = 20 * 1024 * 1024 - 32

private class WipingByteArrayOutputStream : java.io.ByteArrayOutputStream() {
  fun wipe() {
    buf.fill(0)
    reset()
  }
}

/**
 * 6PIN's Supabase email/password entry point.
 *
 * The Supabase session is persisted only by AndroidKeystoreSupabaseSessionStore.
 * This activity intentionally does not create or replace Signal Protocol keys.
 */
class SupabaseAuthActivity : AppCompatActivity() {
  private var clients: SupabaseClientBundle? = null
  private var libsignalManager: SupabaseLibsignalManager? = null
  private var activeComposer: EditText? = null
  private var activeSendButton: Button? = null
  private var activeAttachButton: Button? = null
  private var deviceSetupMessage: String? = null
  private var pendingPushConversationId: String? = null
  private var encryptedMessageCache: SupabaseEncryptedMessageCache? = null
  private var encryptedMessageCacheUserId: String? = null
  private var pendingDecryptedAttachment: DecryptedSixPinAttachment? = null

  private val attachmentPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    val conversationId = activeConversationId
    if (uri != null && conversationId != null) {
      sendPickedAttachment(uri, conversationId)
    }
  }

  private val notificationPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { granted ->
    if (!granted) {
      chatHomeStatus?.text = "Notifications are turned off. You can enable 6PIN notifications in Android Settings."
    }
  }

  private val attachmentSaver = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
    val attachment = pendingDecryptedAttachment
    pendingDecryptedAttachment = null
    if (uri != null && attachment != null) {
      lifecycleScope.launch {
        try {
          withContext(Dispatchers.IO) {
            contentResolver.openOutputStream(uri)?.use { it.write(attachment.bytes) }
              ?: throw IllegalStateException("Could not create the selected download file.")
          }
          activeConversationStatus?.text = "Attachment saved to your selected location."
        } catch (error: Exception) {
          activeConversationStatus?.text = "Could not save attachment: ${safeError(error)}"
        } finally {
          attachment.bytes.fill(0)
        }
      }
    } else {
      attachment?.bytes?.fill(0)
    }
  }
  private lateinit var emailInput: EditText
  private lateinit var passwordInput: EditText
  private lateinit var confirmPasswordInput: EditText
  private lateinit var verificationCodeInput: EditText
  private lateinit var statusText: TextView
  private lateinit var primaryButton: Button
  private lateinit var modeButton: Button
  private lateinit var resendButton: Button
  private lateinit var verifyCodeButton: Button
  private lateinit var resetButton: Button
  private var recoveryMode = false
  private var createAccountMode = false
  private var busy = false
  private var activeConversationId: String? = null
  private var realtimeSubscription: org.thoughtcrime.securesms.supabase.SupabaseRealtimeSubscription? = null
  private var chatListContainer: LinearLayout? = null
  private var chatHomeStatus: TextView? = null
  private var activeMessageContainer: LinearLayout? = null
  private var activeConversationStatus: TextView? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    clients = runCatching { SupabaseClientFactory.create(this) }.getOrNull()
    pendingPushConversationId = intent?.getStringExtra("sixpin.conversation_id")
      ?.takeIf { it.isNotBlank() }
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

  override fun onDestroy() {
    realtimeSubscription?.close()
    realtimeSubscription = null
    pendingDecryptedAttachment?.bytes?.fill(0)
    pendingDecryptedAttachment = null
    super.onDestroy()
  }

  override fun onNewIntent(intent: android.content.Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    val callbackUri = intent.data
    if (callbackUri != null && callbackUri.scheme == "sixpin" && callbackUri.host == "auth") {
      handleAuthCallback(callbackUri)
      return
    }

    intent.getStringExtra("sixpin.conversation_id")
      ?.takeIf { it.isNotBlank() }
      ?.let {
        pendingPushConversationId = it
        consumePendingPushConversation()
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
    verificationCodeInput = field("6-digit email code", InputType.TYPE_CLASS_NUMBER).apply {
      filters = arrayOf(android.text.InputFilter.LengthFilter(6))
      visibility = View.GONE
    }
    content.addView(emailInput, matchWrap(dp(24)))
    content.addView(passwordInput, matchWrap(dp(12)))
    content.addView(confirmPasswordInput, matchWrap(dp(12)))
    content.addView(verificationCodeInput, matchWrap(dp(12)))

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

    verifyCodeButton = Button(this).apply {
      text = "Verify email code"
      visibility = View.GONE
      setOnClickListener { verifySignupCode() }
    }
    content.addView(verifyCodeButton, matchWrap(dp(4)))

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
      isSingleLine = true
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
    confirmPasswordInput.visibility = View.GONE
    if (!enabled) {
      verificationCodeInput.visibility = View.GONE
      verifyCodeButton.visibility = View.GONE
    }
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
            showSignupVerificationPrompt()
            showStatus("Account created. Enter the six-digit code from your email to confirm your address.")
          } else {
            val user = api.getCurrentUser(session)
            if (isEmailConfirmed(user)) {
              openMainApp()
            } else {
              runCatching { api.signOut(session) }
              showSignupVerificationPrompt()
              showStatus("Account created. Enter the six-digit code from your email, or tap Confirm in the email to open 6PIN.")
            }
          }
        } else {
          val session = api.signInWithPassword(email, password)
          val user = api.getCurrentUser(session)
          if (!isEmailConfirmed(user)) {
            runCatching { api.signOut(session) }
            showSignupVerificationPrompt()
            showStatus("Your email is not verified yet. Enter the six-digit code from your confirmation email or request a new one below.")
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
    val parameters = parseAuthParameters(uri)
    val authError = parameters["error_description"] ?: parameters["error"]
    if (!authError.isNullOrBlank()) {
      showStatus("Email confirmation could not be completed: " + authError.take(160))
      return
    }

    val accessToken = parameters["access_token"].orEmpty()
    val refreshToken = parameters["refresh_token"].orEmpty()
    val tokenHash = parameters["token_hash"].orEmpty()
    val type = parameters["type"].orEmpty()
    val expiresIn = parameters["expires_in"]?.toLongOrNull() ?: 3600L

    val hasSessionTokens = accessToken.isNotBlank() && refreshToken.isNotBlank()
    val hasVerificationHash = tokenHash.isNotBlank() && type in setOf("signup", "email", "recovery")
    if (!hasSessionTokens && !hasVerificationHash) {
      showStatus("This email link is invalid or has expired. Request a new confirmation email and try again.")
      return
    }
    if (type !in setOf("signup", "email", "recovery")) {
      showStatus("This 6PIN email link is not supported. Request a new confirmation email.")
      return
    }

    setBusy(true)
    lifecycleScope.launch {
      try {
        val api = clients?.authApi ?: throw IllegalStateException("6PIN authentication is not configured.")
        val session = if (hasVerificationHash) {
          api.verifyEmailLink(tokenHash, type)
        } else {
          api.adoptRedirectSession(accessToken, refreshToken, expiresIn)
        }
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
          val user = api.getCurrentUser(session)
          if (isEmailConfirmed(user)) {
            openMainApp()
          } else {
            showStatus("Email confirmation was received, but the account is not confirmed yet. Request a new email and try again.")
          }
        }
      } catch (error: Exception) {
        showStatus(safeError(error))
      } finally {
        setBusy(false)
      }
    }
  }

  private fun parseAuthParameters(uri: Uri): Map<String, String> {
    val parameters = linkedMapOf<String, String>()
    uri.queryParameterNames.forEach { name ->
      uri.getQueryParameter(name)?.let { parameters[name] = it }
    }
    uri.fragment.orEmpty().split("&").forEach { part ->
      val pair = part.split("=", limit = 2)
      if (pair.size == 2) {
        parameters[Uri.decode(pair[0])] = Uri.decode(pair[1])
      }
    }
    return parameters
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
      showSignupVerificationPrompt()
      "A new confirmation email was requested. Enter its six-digit code here."
    }
  }

  private fun showSignupVerificationPrompt() {
    verificationCodeInput.visibility = View.VISIBLE
    verifyCodeButton.visibility = View.VISIBLE
  }

  private fun verifySignupCode() {
    if (busy) return
    val email = emailInput.text.toString().trim()
    val code = verificationCodeInput.text.toString().trim()
    if (email.isBlank()) {
      showStatus("Enter the email address used to create your 6PIN account.")
      return
    }
    if (!code.matches(Regex("^[0-9]{6}$"))) {
      showStatus("Enter the six-digit code from your confirmation email.")
      return
    }
    val api = clients?.authApi ?: return
    setBusy(true)
    lifecycleScope.launch {
      try {
        val session = api.verifySignupOtp(email, code)
        val user = api.getCurrentUser(session)
        if (isEmailConfirmed(user)) {
          verificationCodeInput.text.clear()
          openMainApp()
        } else {
          showStatus("The email code was accepted, but the account is not confirmed yet. Try the Confirm link or request a new code.")
        }
      } catch (error: Exception) {
        showStatus(
          if (error is SupabaseApiException && (error.statusCode == 400 || error.statusCode == 401)) {
            "That code is invalid or expired. Request a new confirmation email and try again."
          } else {
            safeError(error)
          }
        )
      } finally {
        setBusy(false)
      }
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


  private fun showChatHome() {
    realtimeSubscription?.close()
    realtimeSubscription = null
    activeConversationId = null

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(28), dp(20), dp(18))
      setBackgroundColor(Color.rgb(248, 249, 252))
    }
    val header = TextView(this).apply {
      text = "6PIN"
      textSize = 30f
      setTextColor(Color.rgb(24, 38, 65))
      gravity = Gravity.CENTER_VERTICAL
      letterSpacing = 0.08f
    }
    root.addView(header, matchWrap())

    val subtitle = TextView(this).apply {
      text = "Private conversations"
      textSize = 14f
      setTextColor(Color.rgb(92, 102, 120))
      setPadding(0, dp(4), 0, dp(12))
    }
    root.addView(subtitle, matchWrap())

    val primaryActions = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val newChat = Button(this).apply {
      text = "New chat"
      setOnClickListener { promptForNewChat() }
    }
    val newGroup = Button(this).apply {
      text = "New group"
      setOnClickListener { promptForNewGroup() }
    }
    primaryActions.addView(newChat, LinearLayout.LayoutParams(0, dp(48), 1f))
    primaryActions.addView(newGroup, LinearLayout.LayoutParams(0, dp(48), 1f))
    root.addView(primaryActions, matchWrap())

    val secondaryActions = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val editProfile = Button(this).apply {
      text = "Edit profile"
      setOnClickListener { promptEditProfile() }
    }
    val refresh = Button(this).apply {
      text = "Refresh"
      setOnClickListener { refreshConversations() }
    }
    val signOut = Button(this).apply {
      text = "Sign out"
      setOnClickListener { signOutSixPin() }
    }
    secondaryActions.addView(editProfile, LinearLayout.LayoutParams(0, dp(48), 1f))
    secondaryActions.addView(refresh, LinearLayout.LayoutParams(0, dp(48), 1f))
    secondaryActions.addView(signOut, LinearLayout.LayoutParams(0, dp(48), 1f))
    root.addView(secondaryActions, matchWrap())

    chatHomeStatus = TextView(this).apply {
      text = "Loading your conversations…"
      textSize = 13f
      setTextColor(Color.rgb(92, 102, 120))
      setPadding(0, dp(12), 0, dp(8))
    }
    root.addView(chatHomeStatus, matchWrap())

    val scroll = ScrollView(this).apply {
      isFillViewport = true
    }
    chatListContainer = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    scroll.addView(chatListContainer)
    root.addView(scroll, LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
    ))

    val securityNote = TextView(this).apply {
      text = "Messages are encrypted on this device with libsignal. Message text and attachment keys are never stored as plaintext in Supabase."
      textSize = 12f
      setTextColor(Color.rgb(100, 85, 52))
      setPadding(dp(10), dp(10), dp(10), dp(10))
      setBackgroundColor(Color.rgb(255, 246, 220))
    }
    root.addView(securityNote, matchWrap(dp(12)))
    setContentView(root)
    refreshConversations()
    consumePendingPushConversation()
  }

  private fun consumePendingPushConversation() {
    val conversationId = pendingPushConversationId ?: return
    val bundle = clients ?: return
    if (libsignalManager == null) return
    pendingPushConversationId = null

    lifecycleScope.launch {
      try {
        bundle.authApi.refreshSessionIfNeeded()
          ?: throw IllegalStateException("Sign in to open this 6PIN conversation.")
        val myUserId = bundle.chatRepository.currentUserId()
        val title = resolveConversationTitle(bundle, conversationId, myUserId)
        showConversation(conversationId, title)
      } catch (error: Exception) {
        pendingPushConversationId = conversationId
        chatHomeStatus?.text = "Could not open the notification conversation: ${safeError(error)}"
      }
    }
  }

  private fun refreshConversations() {
    val bundle = clients ?: return
    val list = chatListContainer ?: return
    val status = chatHomeStatus ?: return
    status.text = "Loading your conversations…"
    list.removeAllViews()

    lifecycleScope.launch {
      try {
        bundle.authApi.refreshSessionIfNeeded()
          ?: throw IllegalStateException("Your 6PIN session has expired. Please sign in again.")
        val conversations = bundle.chatRepository.listMyConversations()
        if (conversations.length() == 0) {
          status.text = deviceSetupMessage ?: "No conversations yet. Start a new chat to connect with another 6PIN user."
          return@launch
        }

        val myUserId = bundle.chatRepository.currentUserId()
        for (index in 0 until conversations.length()) {
          val membership = conversations.optJSONObject(index) ?: continue
          val conversationId = membership.optString("conversation_id")
          if (conversationId.isBlank()) continue
          val conversation = membership.optJSONObject("conversations")
          val storedTitle = conversation?.optString("title")
            ?.takeIf { !it.isNullOrBlank() && it != "null" }
          val title = storedTitle ?: resolveConversationTitle(bundle, conversationId, myUserId)
          val row = Button(this@SupabaseAuthActivity).apply {
            text = title
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { showConversation(conversationId, title) }
          }
          list.addView(row, matchWrap(dp(6)))
        }
        status.text = deviceSetupMessage ?: "${conversations.length()} conversation(s)"
      } catch (error: Exception) {
        status.text = safeError(error)
      }
    }
  }

  private suspend fun resolveConversationTitle(
    bundle: SupabaseClientBundle,
    conversationId: String,
    myUserId: String
  ): String {
    return try {
      val members = bundle.chatRepository.listConversationMembers(conversationId)
      for (index in 0 until members.length()) {
        val member = members.optJSONObject(index) ?: continue
        val memberId = member.optString("user_id")
        if (memberId.isBlank() || memberId == myUserId) continue
        val profile = bundle.chatRepository.loadProfile(memberId)
        val displayName = profile?.optString("display_name")
          ?.takeIf { !it.isNullOrBlank() && it != "null" }
        val username = profile?.optString("username")
          ?.takeIf { !it.isNullOrBlank() && it != "null" }
        if (displayName != null && username != null) return "$displayName (@$username)"
        if (displayName != null) return displayName
        if (username != null) return "@$username"
      }
      "Private conversation ${conversationId.take(8)}"
    } catch (_: Exception) {
      "Private conversation ${conversationId.take(8)}"
    }
  }

  private fun promptEditProfile() {
    val bundle = clients ?: return
    chatHomeStatus?.text = "Loading your profile…"
    lifecycleScope.launch {
      try {
        bundle.authApi.refreshSessionIfNeeded()
          ?: throw IllegalStateException("Sign in again to edit your profile.")
        val profile = bundle.chatRepository.loadMyProfile()
        val form = LinearLayout(this@SupabaseAuthActivity).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val displayNameInput = field(
          "Display name",
          InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        ).apply {
          setText(profile?.optString("display_name").orEmpty())
        }
        val usernameInput = field(
          "Username (3–24 letters, numbers or underscores)",
          InputType.TYPE_CLASS_TEXT
        ).apply {
          setText(profile?.optString("username").orEmpty().takeUnless { it == "null" }.orEmpty())
        }
        val bioInput = EditText(this@SupabaseAuthActivity).apply {
          hint = "Short bio (up to 160 characters)"
          inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
          minLines = 3
          maxLines = 4
          gravity = Gravity.TOP
          setText(profile?.optString("bio").orEmpty())
          setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        form.addView(displayNameInput, matchWrap(dp(8)))
        form.addView(usernameInput, matchWrap(dp(8)))
        form.addView(bioInput, matchWrap(dp(8)))

        MaterialAlertDialogBuilder(this@SupabaseAuthActivity)
          .setTitle("Edit your 6PIN profile")
          .setView(form)
          .setNegativeButton("Cancel", null)
          .setPositiveButton("Save") { _, _ ->
            val displayName = displayNameInput.text.toString().trim()
            val username = usernameInput.text.toString().trim()
            val bio = bioInput.text.toString().trim()
            when {
              displayName.isBlank() || displayName.length > 80 ->
                chatHomeStatus?.text = "Display name must contain 1–80 characters."
              username.isNotEmpty() && !Regex("^[A-Za-z0-9_]{3,24}$").matches(username) ->
                chatHomeStatus?.text = "Username must be 3–24 letters, numbers or underscores."
              bio.length > 160 ->
                chatHomeStatus?.text = "Your bio must be 160 characters or fewer."
              else -> lifecycleScope.launch {
                chatHomeStatus?.text = "Saving your profile…"
                try {
                  bundle.chatRepository.upsertMyProfile(
                    displayName = displayName,
                    username = username.ifBlank { null },
                    bio = bio
                  )
                  chatHomeStatus?.text = "Your 6PIN profile was updated."
                } catch (error: Exception) {
                  chatHomeStatus?.text = "Profile update failed: ${safeError(error)}"
                }
              }
            }
          }
          .show()
      } catch (error: Exception) {
        chatHomeStatus?.text = "Could not load your profile: ${safeError(error)}"
      }
    }
  }

  private fun promptForNewGroup() {
    val titleInput = field("Group name", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
    MaterialAlertDialogBuilder(this)
      .setTitle("Create a group")
      .setMessage("Choose a group name first. You will then select at least two other 6PIN users.")
      .setView(titleInput)
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Choose people") { _, _ ->
        val title = titleInput.text.toString().trim()
        if (title.isBlank() || title.length > 80) {
          chatHomeStatus?.text = "Group name must contain 1–80 characters."
        } else {
          promptForGroupPeople(title)
        }
      }
      .show()
  }

  private fun promptForGroupPeople(groupTitle: String) {
    val queryInput = field(
      "Search by username or display name",
      InputType.TYPE_CLASS_TEXT
    )
    MaterialAlertDialogBuilder(this)
      .setTitle("Find group members")
      .setMessage("Enter at least 3 characters to search discoverable 6PIN profiles.")
      .setView(queryInput)
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Search") { _, _ ->
        val query = queryInput.text.toString().trim()
        if (query.length < 3) {
          chatHomeStatus?.text = "Enter at least 3 characters to search."
        } else {
          searchForGroupMembers(query, groupTitle)
        }
      }
      .show()
  }

  private fun searchForGroupMembers(query: String, groupTitle: String) {
    val bundle = clients ?: return
    chatHomeStatus?.text = "Searching for group members…"
    lifecycleScope.launch {
      try {
        val results = bundle.chatRepository.searchProfiles(query, limit = 50)
        val currentUserId = bundle.chatRepository.currentUserId()
        val choices = ArrayList<JSONObject>()
        for (index in 0 until results.length()) {
          val profile = results.optJSONObject(index) ?: continue
          if (profile.optString("id") != currentUserId) choices.add(profile)
        }
        if (choices.isEmpty()) {
          chatHomeStatus?.text = "No discoverable profiles matched that search."
          return@launch
        }

        val labels = choices.map { profile ->
          val name = profile.optString("display_name").ifBlank { "6PIN user" }
          val username = profile.optString("username").takeUnless { it == "null" }.orEmpty()
          if (username.isBlank()) name else "$name (@$username)"
        }.toTypedArray()
        val selected = BooleanArray(choices.size)

        MaterialAlertDialogBuilder(this@SupabaseAuthActivity)
          .setTitle("Select people for $groupTitle")
          .setMultiChoiceItems(labels, selected) { _, which, isChecked ->
            selected[which] = isChecked
          }
          .setNegativeButton("Cancel", null)
          .setPositiveButton("Create group") { _, _ ->
            val memberIds = choices.indices
              .filter { selected[it] }
              .map { choices[it].optString("id") }
              .filter { it.isNotBlank() }
            if (memberIds.size < 2) {
              chatHomeStatus?.text = "Select at least two other people to create a group."
            } else {
              lifecycleScope.launch {
                chatHomeStatus?.text = "Creating $groupTitle…"
                try {
                  val conversationId = bundle.chatRepository.createConversation(
                    org.thoughtcrime.securesms.supabase.SupabaseConversationKind.GROUP,
                    memberIds,
                    title = groupTitle
                  )
                  showConversation(conversationId, groupTitle)
                } catch (error: Exception) {
                  chatHomeStatus?.text = "Could not create the group: ${safeError(error)}"
                }
              }
            }
          }
          .show()
        chatHomeStatus?.text = "Select at least two people to create a group."
      } catch (error: Exception) {
        chatHomeStatus?.text = "Group member search failed: ${safeError(error)}"
      }
    }
  }

  private fun promptForNewChat() {
    val entry = EditText(this).apply {
      hint = "6PIN username or display name"
      isSingleLine = true
      setPadding(dp(12), dp(8), dp(12), dp(8))
    }
    MaterialAlertDialogBuilder(this)
      .setTitle("Find a 6PIN user")
      .setMessage("Search profiles that have enabled discoverability.")
      .setView(entry)
      .setNegativeButton("Cancel", null)
      .setPositiveButton("Search") { _, _ ->
        val query = entry.text.toString().trim()
        searchForChatPartner(query)
      }
      .show()
  }

  private fun searchForChatPartner(query: String) {
    val bundle = clients ?: return
    if (query.length < 3) {
      chatHomeStatus?.text = "Enter at least 3 characters to search."
      return
    }
    chatHomeStatus?.text = "Searching 6PIN profiles…"
    lifecycleScope.launch {
      try {
        val results = bundle.chatRepository.searchProfiles(query)
        val currentUserId = bundle.chatRepository.currentUserId()
        val choices = ArrayList<JSONObject>()
        for (index in 0 until results.length()) {
          val profile = results.optJSONObject(index) ?: continue
          if (profile.optString("id") != currentUserId) choices.add(profile)
        }
        if (choices.isEmpty()) {
          chatHomeStatus?.text = "No discoverable 6PIN profiles matched that search."
          return@launch
        }
        val labels = choices.map { profile ->
          val name = profile.optString("display_name").ifBlank { "6PIN user" }
          val username = profile.optString("username")
          if (username.isBlank() || username == "null") name else "$name (@$username)"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this@SupabaseAuthActivity)
          .setTitle("Choose a person")
          .setItems(labels) { _, selected ->
            val selectedProfile = choices[selected]
            val userId = selectedProfile.optString("id")
            lifecycleScope.launch {
              try {
                val conversationId = bundle.chatRepository.createConversation(
                  org.thoughtcrime.securesms.supabase.SupabaseConversationKind.DIRECT,
                  listOf(userId)
                )
                showConversation(conversationId, labels[selected])
              } catch (error: Exception) {
                chatHomeStatus?.text = safeError(error)
              }
            }
          }
          .setNegativeButton("Cancel", null)
          .show()
        chatHomeStatus?.text = "Choose a profile to start a conversation."
      } catch (error: Exception) {
        chatHomeStatus?.text = safeError(error)
      }
    }
  }

  private fun showConversation(conversationId: String, title: String) {
    realtimeSubscription?.close()
    realtimeSubscription = null
    activeConversationId = conversationId

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(14), dp(24), dp(14), dp(14))
      setBackgroundColor(Color.rgb(248, 249, 252))
    }
    val header = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val back = Button(this).apply {
      text = "Back"
      setOnClickListener { showChatHome() }
    }
    val titleView = TextView(this).apply {
      text = title
      textSize = 18f
      setTextColor(Color.rgb(24, 38, 65))
      setPadding(dp(8), 0, 0, 0)
    }
    header.addView(back, LinearLayout.LayoutParams(dp(80), dp(48)))
    header.addView(titleView, LinearLayout.LayoutParams(0, dp(48), 1f))
    root.addView(header, matchWrap())

    activeConversationStatus = TextView(this).apply {
      text = "Loading encrypted messages…"
      textSize = 12f
      setTextColor(Color.rgb(92, 102, 120))
      setPadding(dp(4), dp(6), dp(4), dp(6))
    }
    root.addView(activeConversationStatus, matchWrap())

    val scroll = ScrollView(this).apply {
      isFillViewport = true
    }
    activeMessageContainer = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(0, dp(8), 0, dp(8))
    }
    scroll.addView(activeMessageContainer)
    root.addView(scroll, LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
    ))

    val composerRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val composer = EditText(this).apply {
      hint = "Preparing encrypted conversation…"
      isEnabled = false
      setTextSize(13f)
    }
    val send = Button(this).apply {
      text = "Send"
      isEnabled = false
      setOnClickListener { sendCurrentMessage(conversationId) }
    }
    activeComposer = composer
    activeSendButton = send
    val attach = Button(this).apply {
      text = "+"
      contentDescription = "Attach encrypted file"
      isEnabled = false
      setOnClickListener { attachmentPicker.launch(arrayOf("*/*")) }
    }
    composerRow.addView(attach, LinearLayout.LayoutParams(dp(48), dp(52)))
    composerRow.addView(composer, LinearLayout.LayoutParams(0, dp(52), 1f))
    composerRow.addView(send, LinearLayout.LayoutParams(dp(76), dp(52)))
    root.addView(composerRow, matchWrap())
    activeAttachButton = attach
    setContentView(root)

    refreshConversationMessages(conversationId)
    prepareConversationForSending(conversationId)
    val bundle = clients ?: return
    lifecycleScope.launch {
      try {
        bundle.authApi.refreshSessionIfNeeded()
          ?: throw IllegalStateException("Your 6PIN session has expired. Please sign in again.")
        if (activeConversationId != conversationId) return@launch
        realtimeSubscription = bundle.realtimeClient.subscribeToConversation(
          conversationId,
          onChange = {
            runOnUiThread {
              if (activeConversationId == conversationId) refreshConversationMessages(conversationId)
            }
          },
          onError = { message ->
            runOnUiThread {
              if (activeConversationId == conversationId) activeConversationStatus?.text = message
            }
          }
        )
        activeConversationStatus?.text = "Connecting to live conversation updates…"
      } catch (error: Exception) {
        activeConversationStatus?.text = "Live updates unavailable. Refresh the conversation to reconnect."
      }
    }
  }

  private fun prepareConversationForSending(conversationId: String) {
    val manager = libsignalManager
    val composer = activeComposer
    val send = activeSendButton
    val attach = activeAttachButton
    val status = activeConversationStatus
    if (manager == null || composer == null || send == null || attach == null) {
      status?.text = deviceSetupMessage ?: "This device is not registered for secure messaging."
      return
    }

    composer.isEnabled = false
    send.isEnabled = false
    composer.hint = "Preparing end-to-end encryption…"
    lifecycleScope.launch {
      try {
        val count = manager.prepareConversationForSending(conversationId)
        if (activeConversationId != conversationId) return@launch
        if (count == 0) {
          composer.hint = "The other participant needs to register a 6PIN device first"
          status?.text = "No active recipient device keys were found. Ask the other person to open 6PIN and complete device registration."
        } else {
          composer.hint = "Message (end-to-end encrypted)"
          composer.isEnabled = true
          send.isEnabled = true
          attach.isEnabled = true
          status?.text = "Secure session ready for $count recipient device(s). Messages are encrypted separately for each device."
        }
      } catch (error: Exception) {
        if (activeConversationId == conversationId) {
          composer.hint = "Secure sending unavailable"
          status?.text = "Could not establish a trusted libsignal session: ${safeError(error)}"
        }
      }
    }
  }

  private fun sendCurrentMessage(conversationId: String) {
    val bundle = clients ?: return
    val manager = libsignalManager ?: run {
      activeConversationStatus?.text = deviceSetupMessage ?: "This device is not registered for secure messaging."
      return
    }
    val composer = activeComposer ?: return
    val send = activeSendButton ?: return
    val plaintext = composer.text.toString()
    if (plaintext.isBlank()) return

    send.isEnabled = false
    composer.isEnabled = false
    activeConversationStatus?.text = "Encrypting message for recipient devices…"

    lifecycleScope.launch {
      try {
        val encryptedPayload = manager.encryptForConversation(conversationId, plaintext)
        val clientMessageId = UUID.randomUUID().toString()
        val saved = bundle.chatRepository.sendEncryptedTextMessage(
          conversationId = conversationId,
          payload = encryptedPayload,
          clientMessageId = clientMessageId
        )
        val savedId = saved.optString("client_message_id").ifBlank { clientMessageId }
        encryptedMessageCache?.put("out:$savedId", plaintext)
        val notification = runCatching {
          bundle.chatRepository.dispatchChatNotification(conversationId, saved.optString("id"))
        }.getOrNull()
        composer.text.clear()
        activeConversationStatus?.text = when {
          notification == null -> "Message encrypted and saved. Push notification dispatch could not be confirmed."
          notification.optInt("sent", 0) > 0 -> "Message encrypted and saved. Push dispatch accepted for ${notification.optInt("sent")} recipient(s)."
          else -> "Message encrypted and saved. No recipient device was available for push notification."
        }
        refreshConversationMessages(conversationId)
      } catch (error: Exception) {
        activeConversationStatus?.text = "Message was not sent: ${safeError(error)}"
      } finally {
        if (activeConversationId == conversationId) {
          composer.isEnabled = true
          send.isEnabled = true
          activeAttachButton?.isEnabled = true
        }
      }
    }
  }

  private fun sendPickedAttachment(uri: Uri, conversationId: String) {
    val bundle = clients ?: return
    val manager = libsignalManager ?: return
    activeConversationStatus?.text = "Encrypting attachment on this device…"
    activeComposer?.isEnabled = false
    activeSendButton?.isEnabled = false
    activeAttachButton?.isEnabled = false

    lifecycleScope.launch {
      try {
        val bytes = withContext(Dispatchers.IO) { readPickedAttachment(uri) }
        try {
          val name = resolveDisplayName(uri)
          val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
          val sent = EncryptedAttachmentService(bundle.chatRepository, manager).send(
            conversationId = conversationId,
            fileName = name,
            mimeType = mimeType,
            plaintext = bytes
          )
          val clientMessageId = sent.optString("client_message_id")
          if (clientMessageId.isNotBlank()) encryptedMessageCache?.put("out:$clientMessageId", "📎 $name")
          val notification = runCatching {
            bundle.chatRepository.dispatchChatNotification(conversationId, sent.optString("id"))
          }.getOrNull()
          activeConversationStatus?.text = if (notification == null) {
            "Attachment encrypted and saved. Push notification dispatch could not be confirmed."
          } else {
            "Attachment encrypted and saved. Notification dispatch request sent."
          }
          refreshConversationMessages(conversationId)
        } finally {
          bytes.fill(0)
        }
      } catch (error: Exception) {
        activeConversationStatus?.text = "Attachment was not sent: ${safeError(error)}"
      } finally {
        if (activeConversationId == conversationId) {
          activeComposer?.isEnabled = true
          activeSendButton?.isEnabled = true
          activeAttachButton?.isEnabled = true
        }
      }
    }
  }

  /**
   * Reads a user-selected attachment without allowing an unbounded read into memory.
   * Unknown-size cloud document streams are also stopped as soon as the V1 limit is exceeded.
   */
  private fun readPickedAttachment(uri: Uri): ByteArray {
    val output = WipingByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    try {
      val input = contentResolver.openInputStream(uri)
        ?: throw IllegalStateException("Could not read the selected attachment.")
      input.use { stream ->
        var totalBytes = 0
        while (true) {
          val count = stream.read(buffer)
          if (count < 0) break
          if (count == 0) continue
          require(totalBytes <= SIXPIN_MAX_ATTACHMENT_BYTES - count) {
            "Attachments must be smaller than 20 MB."
          }
          output.write(buffer, 0, count)
          totalBytes += count
        }
      }
      return output.toByteArray()
    } finally {
      buffer.fill(0)
      output.wipe()
    }
  }

  private fun resolveDisplayName(uri: Uri): String {
    return runCatching {
      contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        } else {
          null
        }
      }
    }.getOrNull()?.takeIf { it.isNotBlank() }?.take(120) ?: "attachment"
  }

  private fun downloadAndSaveAttachment(
    conversationId: String,
    senderUserId: String,
    messageId: String,
    encryptedEnvelope: String
  ) {
    val bundle = clients ?: return
    val manager = libsignalManager ?: return
    activeConversationStatus?.text = "Decrypting and downloading attachment…"
    lifecycleScope.launch {
      try {
        val attachment = EncryptedAttachmentService(bundle.chatRepository, manager)
          .download(
            conversationId,
            senderUserId,
            encryptedEnvelope,
            encryptedMessageCache?.get("in:$messageId")
          )
          ?: throw IllegalStateException("This attachment was encrypted for another device.")
        pendingDecryptedAttachment?.bytes?.fill(0)
        pendingDecryptedAttachment = attachment
        attachmentSaver.launch(attachment.fileName)
      } catch (error: Exception) {
        activeConversationStatus?.text = "Could not download attachment: ${safeError(error)}"
      }
    }
  }

  private fun refreshConversationMessages(conversationId: String) {
    val bundle = clients ?: return
    val container = activeMessageContainer ?: return
    val status = activeConversationStatus ?: return
    lifecycleScope.launch {
      try {
        val rows = bundle.chatRepository.listMessages(conversationId)
        if (activeConversationId != conversationId) return@launch
        val myUserId = bundle.chatRepository.currentUserId()
        val manager = libsignalManager
        container.removeAllViews()

        for (index in 0 until rows.length()) {
          val message = rows.optJSONObject(index) ?: continue
          val messageId = message.optString("id")
          val senderId = message.optString("sender_id")
          val isOutgoing = senderId == myUserId
          val deleted = !message.isNull("deleted_at") && message.optString("deleted_at") != "null"
          val encodedCiphertext = message.optString("ciphertext")
          val hasCiphertext = encodedCiphertext.isNotBlank() && encodedCiphertext != "null"
          val clientMessageId = message.optString("client_message_id")
          val cachedPlaintext = if (messageId.isNotBlank()) encryptedMessageCache?.get("in:$messageId") else null

          var bodyText: String
          var decryptedSuccessfully = false
          var attachmentMetadata: JSONObject? = null

          when {
            deleted -> bodyText = "Message deleted"
            isOutgoing -> {
              bodyText = encryptedMessageCache?.get("out:$clientMessageId")
                ?: "You sent an end-to-end encrypted message"
            }
            hasCiphertext && (manager != null || cachedPlaintext != null) -> {
              try {
                val decrypted = cachedPlaintext ?: manager?.decryptForThisDevice(senderId, encodedCiphertext)
                if (decrypted == null) {
                  bodyText = "🔒 This message was encrypted for another registered device."
                } else {
                  if (cachedPlaintext == null && messageId.isNotBlank()) {
                    encryptedMessageCache?.put("in:$messageId", decrypted)
                    manager?.let { activeManager ->
                      lifecycleScope.launch {
                        runCatching { activeManager.replenishOneTimePrekeysIfNeeded() }
                      }
                    }
                  }
                  val parsed = runCatching { JSONObject(decrypted) }.getOrNull()
                  if (parsed?.optString("kind") == "6pin_attachment") {
                    attachmentMetadata = parsed
                    val name = parsed.optString("file_name").ifBlank { "attachment" }
                    val size = parsed.optLong("plain_size", 0L)
                    bodyText = "📎 $name (${size} bytes)"
                  } else {
                    bodyText = decrypted
                  }
                  decryptedSuccessfully = true
                }
              } catch (_: Exception) {
                bodyText = "🔒 Unable to decrypt this message on this device. The message remains unread."
              }
              if (messageId.isNotBlank() && !deleted) {
                runCatching { bundle.chatRepository.markMessageDelivered(messageId) }
                if (decryptedSuccessfully) {
                  runCatching { bundle.chatRepository.markMessageRead(messageId) }
                }
              }
            }
            hasCiphertext -> {
              bodyText = "🔒 This device has not registered a libsignal identity key."
              if (messageId.isNotBlank()) {
                runCatching { bundle.chatRepository.markMessageDelivered(messageId) }
              }
            }
            else -> bodyText = "Older message content is unavailable in the secure chat view."
          }

          val bubble = TextView(this@SupabaseAuthActivity).apply {
            text = bodyText
            textSize = 14f
            setTextColor(Color.rgb(35, 45, 62))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(if (isOutgoing) Color.rgb(224, 235, 255) else Color.rgb(235, 238, 243))
          }
          container.addView(bubble, matchWrap(dp(7)))

          if (!isOutgoing && attachmentMetadata != null && hasCiphertext) {
            val download = Button(this@SupabaseAuthActivity).apply {
              text = "Save attachment"
              setOnClickListener {
                downloadAndSaveAttachment(conversationId, senderId, messageId, encodedCiphertext)
              }
            }
            container.addView(download, matchWrap())
          }

          if (isOutgoing && messageId.isNotBlank()) {
            val receiptLabel = runCatching {
              val receipts = bundle.chatRepository.listMessageReceipts(messageId)
              var wasRead = false
              var wasDelivered = false
              for (receiptIndex in 0 until receipts.length()) {
                val receipt = receipts.optJSONObject(receiptIndex) ?: continue
                if (!receipt.isNull("read_at") && receipt.optString("read_at") != "null") wasRead = true
                if (!receipt.isNull("delivered_at") && receipt.optString("delivered_at") != "null") wasDelivered = true
              }
              when {
                wasRead -> "Read"
                wasDelivered -> "Delivered"
                else -> "Sent"
              }
            }.getOrDefault("Sent")
            val receiptView = TextView(this@SupabaseAuthActivity).apply {
              text = receiptLabel
              textSize = 11f
              setTextColor(Color.rgb(92, 102, 120))
              gravity = Gravity.END
            }
            container.addView(receiptView, matchWrap())
          }
        }

        status.text = when {
          rows.length() == 0 -> "No messages yet. Send a secure message when a recipient device is registered."
          else -> "Loaded ${rows.length()} message(s). Supabase stores ciphertext only."
        }
      } catch (error: Exception) {
        status.text = safeError(error)
      }
    }
  }

  private fun signOutSixPin() {
    val bundle = clients
    realtimeSubscription?.close()
    realtimeSubscription = null
    activeConversationId = null
    lifecycleScope.launch {
      try {
        runCatching { SupabasePushRegistration.unregisterCurrentToken(this@SupabaseAuthActivity) }
        val session = bundle?.sessionStore?.currentSession()
        if (session != null) runCatching { bundle.authApi.signOut(session) }
      } finally {
        bundle?.authApi?.signOutLocally()
        libsignalManager = null
        activeComposer = null
        activeSendButton = null
        activeAttachButton = null
        pendingDecryptedAttachment?.bytes?.fill(0)
        pendingDecryptedAttachment = null
        encryptedMessageCache?.clear()
        encryptedMessageCache = null
        encryptedMessageCacheUserId = null
        deviceSetupMessage = null
        buildScreen()
        showStatus("Signed out of 6PIN.")
      }
    }
  }

  private fun openMainApp() {
    SupabasePushRegistration.registerCurrentToken(this)
    lifecycleScope.launch {
      val bundle = clients ?: return@launch
      val accountId = bundle.sessionStore.currentSession()?.userId
      if (!accountId.isNullOrBlank() && encryptedMessageCacheUserId != accountId) {
        encryptedMessageCache = SupabaseEncryptedMessageCache(this@SupabaseAuthActivity, accountId)
        encryptedMessageCacheUserId = accountId
      }
      try {
        val profile = bundle.chatRepository.loadMyProfile()
        if (profile == null) {
          val displayName = bundle.sessionStore.currentSession()?.email
            ?.substringBefore("@")
            ?.replace(Regex("[^A-Za-z0-9 ]"), " ")
            ?.trim()
            ?.take(80)
            ?.ifBlank { "6PIN user" }
            ?: "6PIN user"
          bundle.chatRepository.upsertMyProfile(displayName = displayName)
        }
      } catch (_: Exception) {
        // Profile setup can be retried later without blocking chat access.
      }

      try {
        val session = bundle.authApi.refreshSessionIfNeeded()
          ?: throw IllegalStateException("The signed-in 6PIN session is no longer available.")
        val protocolStore = SupabaseSignalProtocolStore(this@SupabaseAuthActivity, session.userId)
        val manager = SupabaseLibsignalManager(protocolStore, bundle.chatRepository)
        withContext(Dispatchers.IO) {
          manager.registerThisDevice("Android ${android.os.Build.MODEL}".take(80))
        }
        libsignalManager = manager
        deviceSetupMessage = null
      } catch (error: Exception) {
        libsignalManager = null
        deviceSetupMessage = "Secure device registration failed. You can read your chats, but sending remains disabled until device keys are registered. ${safeError(error)}"
      }

      showChatHome()
      requestSixPinNotificationPermission()
    }
  }

  private fun requestSixPinNotificationPermission() {
    if (
      android.os.Build.VERSION.SDK_INT >= 33 &&
      checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED
    ) {
      notificationPermissionLauncher.launch("android.permission.POST_NOTIFICATIONS")
    }
  }

  private fun setBusy(value: Boolean) {
    busy = value
    primaryButton.isEnabled = !value
    modeButton.isEnabled = !value
    resendButton.isEnabled = !value
    verifyCodeButton.isEnabled = !value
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
