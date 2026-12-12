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
    val restClient = SupabaseRestClient(configuration, sessionStore)

    return SupabaseClientBundle(
      sessionStore = sessionStore,
      restClient = restClient,
      authApi = SupabaseAuthApi(restClient, sessionStore),
      chatRepository = SupabaseChatRepository(restClient, sessionStore),
      realtimeClient = SupabaseRealtimeClient(configuration, sessionStore)
    )
  }
}
