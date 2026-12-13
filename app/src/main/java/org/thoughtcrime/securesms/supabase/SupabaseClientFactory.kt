package org.thoughtcrime.securesms.supabase

import android.content.Context

data class SupabaseClientBundle(
  val sessionStore: AndroidKeystoreSupabaseSessionStore,
  val restClient: SupabaseRestClient,
  val authApi: SupabaseAuthApi,
  val chatRepository: SupabaseChatRepository,
  val realtimeClient: SupabaseRealtimeClient
)

/**
 * Creates one consistent set of 6PIN Supabase clients for an application process.
 * Returns null when the publishable key has not been supplied at build time.
 */
object SupabaseClientFactory {
  fun create(context: Context): SupabaseClientBundle? {
    val configuration = SupabaseConfiguration.fromBuildConfig() ?: return null
    val sessionStore = AndroidKeystoreSupabaseSessionStore(context.applicationContext)
    var authApiRef: SupabaseAuthApi? = null
    val restClient = SupabaseRestClient(
      configuration = configuration,
      sessionProvider = sessionStore,
      sessionRefresher = { authApiRef?.refreshSessionIfNeeded() }
    )
    val authApi = SupabaseAuthApi(restClient, sessionStore)
    authApiRef = authApi

    return SupabaseClientBundle(
      sessionStore = sessionStore,
      restClient = restClient,
      authApi = authApi,
      chatRepository = SupabaseChatRepository(restClient, sessionStore),
      realtimeClient = SupabaseRealtimeClient(configuration, sessionStore)
    )
  }
}
