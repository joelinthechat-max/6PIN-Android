package org.thoughtcrime.securesms.supabase

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Registers the current FCM token against the signed-in 6PIN Supabase user.
 * No token is logged. Registration is retried briefly for transient network errors.
 */
object SupabasePushRegistration {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @JvmStatic
  fun registerToken(context: Context, token: String) {
    if (token.isBlank()) return
    val appContext = context.applicationContext
    scope.launch {
      val clients = runCatching { SupabaseClientFactory.create(appContext) }.getOrNull() ?: return@launch
      repeat(3) { attempt ->
        try {
          val session = clients.authApi.refreshSessionIfNeeded() ?: return@launch
          clients.chatRepository.registerPushDevice(token)
          return@launch
        } catch (_: Exception) {
          if (attempt < 2) delay(1_000L * (attempt + 1))
        }
      }
    }
  }

  suspend fun unregisterCurrentToken(context: Context) {
    val appContext = context.applicationContext
    val clients = SupabaseClientFactory.create(appContext) ?: return
    val session = clients.authApi.refreshSessionIfNeeded() ?: return
    FirebaseApp.initializeApp(appContext)
    val token = FirebaseMessaging.getInstance().token.await()
    clients.chatRepository.unregisterPushDevice(token)
  }

  fun registerCurrentToken(context: Context) {
    val appContext = context.applicationContext
    scope.launch {
      try {
        FirebaseApp.initializeApp(appContext)
        val token = FirebaseMessaging.getInstance().token.await()
        registerToken(appContext, token)
      } catch (_: Exception) {
        // FCM will call onNewToken when a fresh token becomes available.
      }
    }
  }
}
