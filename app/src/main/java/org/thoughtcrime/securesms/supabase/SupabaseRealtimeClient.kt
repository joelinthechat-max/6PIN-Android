package org.thoughtcrime.securesms.supabase

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Small Phoenix-protocol WebSocket adapter for Supabase Realtime.
 *
 * This adapter only signals that authorized rows changed. The repository remains
 * responsible for re-reading rows through PostgREST and RLS.
 */
class SupabaseRealtimeClient(
  private val configuration: SupabaseConfiguration,
  private val sessionProvider: SupabaseSessionProvider,
  private val httpClient: OkHttpClient = OkHttpClient()
) {
  fun subscribeToConversation(
    conversationId: String,
    onChange: () -> Unit,
    onError: (String) -> Unit
  ): SupabaseRealtimeSubscription {
    require(conversationId.isNotBlank()) { "Conversation ID is required." }
    val token = sessionProvider.currentSession()?.accessToken
      ?: throw IllegalStateException("A signed-in 6PIN session is required for Realtime.")

    val base = configuration.baseUrl.newBuilder()
      .scheme("https")
      .addPathSegments("realtime/v1/websocket")
      .addQueryParameter("apikey", configuration.publishableKey)
      .addQueryParameter("vsn", "1.0.0")
      .build()

    val socketRef = AtomicInteger(1)
    val closed = AtomicBoolean(false)
    val topic = "realtime:6pin-chat-$conversationId"
    val handler = Handler(Looper.getMainLooper())
    val heartbeatTask = AtomicReference<Runnable?>()

    val request = Request.Builder().url(base).build()
    val socket = httpClient.newWebSocket(
      request,
      object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          val changes = JSONArray()
            .put(
              JSONObject()
                .put("event", "*")
                .put("schema", "public")
                .put("table", "messages")
                .put("filter", "conversation_id=eq.$conversationId")
            )
            .put(
              JSONObject()
                .put("event", "*")
                .put("schema", "public")
                .put("table", "message_receipts")
            )

          val config = JSONObject()
            .put("broadcast", JSONObject().put("ack", false).put("self", false))
            .put("presence", JSONObject().put("key", ""))
            .put("postgres_changes", changes)

          val join = JSONObject()
            .put("topic", topic)
            .put("event", "phx_join")
            .put("payload", JSONObject().put("config", config).put("access_token", token))
            .put("ref", socketRef.getAndIncrement().toString())
            .put("join_ref", "1")

          webSocket.send(join.toString())

          val heartbeat = object : Runnable {
            override fun run() {
              if (closed.get()) return
              val ref = socketRef.getAndIncrement().toString()
              webSocket.send(
                JSONObject()
                  .put("topic", "phoenix")
                  .put("event", "heartbeat")
                  .put("payload", JSONObject())
                  .put("ref", ref)
                  .toString()
              )
              handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
          }
          heartbeatTask.set(heartbeat)
          handler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
          val message = runCatching { JSONObject(text) }.getOrNull() ?: return
          val event = message.optString("event")
          if (event == "phx_reply") {
            val payload = message.optJSONObject("payload")
            if (payload?.optString("status") == "error") {
              onError("Supabase Realtime rejected the chat subscription.")
            }
            return
          }
          if (event != "heartbeat" && event != "phx_reply" && message.optString("topic") == topic) {
            onChange()
          }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          if (!closed.get()) {
            onError("Realtime connection was interrupted. Refresh the conversation to reconnect.")
          }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          heartbeatTask.get()?.let(handler::removeCallbacks)
        }
      }
    )

    return SupabaseRealtimeSubscription(socket, handler, closed) {
      heartbeatTask.get()?.let(handler::removeCallbacks)
    }
  }

  private companion object {
    const val HEARTBEAT_INTERVAL_MS = 25_000L
  }
}

class SupabaseRealtimeSubscription internal constructor(
  private val socket: WebSocket,
  private val handler: Handler,
  private val closed: AtomicBoolean,
  private val cleanup: () -> Unit
) : AutoCloseable {
  override fun close() {
    if (closed.compareAndSet(false, true)) {
      cleanup()
      socket.close(1000, "Conversation closed")
    }
  }
}
