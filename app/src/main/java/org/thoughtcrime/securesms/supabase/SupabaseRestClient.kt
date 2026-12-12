package org.thoughtcrime.securesms.supabase

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

class SupabaseApiException(
  val statusCode: Int,
  message: String
) : IOException(message)

/**
 * Small REST transport used by the 6PIN repositories.
 *
 * All authenticated requests use the caller's current user access token and the
 * public publishable key. RLS remains the authority for row-level permissions.
 */
class SupabaseRestClient(
  private val configuration: SupabaseConfiguration,
  private val sessionProvider: SupabaseSessionProvider,
  private val httpClient: OkHttpClient = OkHttpClient()
) {
  suspend fun request(
    method: String,
    path: String,
    queryParameters: Map<String, String> = emptyMap(),
    body: String? = null,
    authenticated: Boolean = true,
    bearerToken: String? = null,
    headers: Map<String, String> = emptyMap()
  ): String {
    val sessionToken = if (authenticated) sessionProvider.currentSession()?.accessToken else null
    val token = bearerToken ?: sessionToken

    if (authenticated && token.isNullOrBlank()) {
      throw IllegalStateException("A signed-in 6PIN session is required for this request.")
    }

    val urlBuilder = configuration.baseUrl.newBuilder()
      .addPathSegments(path.trim('/'))

    queryParameters.forEach { (name, value) ->
      urlBuilder.addQueryParameter(name, value)
    }

    val normalizedMethod = method.uppercase()
    val requestBody = body?.toRequestBody(JSON_MEDIA_TYPE)
      ?: if (normalizedMethod in METHODS_REQUIRING_BODY) "{}".toRequestBody(JSON_MEDIA_TYPE) else null

    val requestBuilder = Request.Builder()
      .url(urlBuilder.build())
      .header("apikey", configuration.publishableKey)
      .header("Accept", "application/json")
      .method(normalizedMethod, requestBody)

    if (!token.isNullOrBlank()) {
      requestBuilder.header("Authorization", "Bearer $token")
    }

    if (requestBody != null) {
      requestBuilder.header("Content-Type", "application/json")
    }

    headers.forEach { (name, value) -> requestBuilder.header(name, value) }

    return withContext(Dispatchers.IO) {
      httpClient.newCall(requestBuilder.build()).execute().use { response ->
        val responseText = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
          val detail = runCatching {
            val json = JSONObject(responseText)
            sequenceOf("message", "error_description", "error", "hint")
              .map { json.optString(it) }
              .firstOrNull { it.isNotBlank() }
          }.getOrNull()
          val safeDetail = detail?.take(300)?.let { ": $it" }.orEmpty()
          throw SupabaseApiException(response.code, "Supabase request failed (HTTP \${response.code})$safeDetail")
        }
        responseText
      }
    }
  }

  private companion object {
    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH")
  }
}
