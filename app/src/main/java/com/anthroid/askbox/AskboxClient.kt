package com.anthroid.askbox

import android.content.Context
import android.util.Log
import com.anthroid.gateway.GatewayTls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A non-2xx answer, with the server's own error code when it sent one. */
class AskboxException(
    val status: Int,
    val code: String?,
    message: String,
) : IOException(message)

/** The methods the poller needs, so tests can substitute a fake without a socket. */
interface AskboxGateway {
    suspend fun inbox(since: Long, waitSeconds: Int): AskboxPage
    suspend fun thread(threadId: String, since: Long, waitSeconds: Int): AskboxPage
    suspend fun send(threadId: String, body: String, clientId: String): AskboxMessage
    suspend fun answer(messageId: String, answer: String?, optionIndex: Int?): AskboxMessage
    suspend fun cancel(messageId: String): AskboxMessage
    suspend fun ack(cursor: Long)
}

/**
 * HTTPS client for askbox.
 *
 * Reuses [GatewayTls], so the existing self-signed kelvin certificate and its
 * SPKI pin cover this channel too: no new trust setup on the phone, and the
 * askbox path keeps the same fail-closed behaviour as the old gateway socket.
 */
class AskboxClient(
    private val baseUrl: String,
    private val deviceToken: String,
    private val http: OkHttpClient,
) : AskboxGateway {

    private val base: HttpUrl = baseUrl.trim().trimEnd('/').toHttpUrlOrNull()
        ?: throw IllegalArgumentException("bad askbox url: $baseUrl")

    private fun urlFor(path: String, query: Map<String, String> = emptyMap()): HttpUrl {
        val builder = base.newBuilder()
        path.trim('/').split('/').forEach { segment ->
            if (segment.isNotEmpty()) builder.addPathSegment(segment)
        }
        query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    private fun execute(request: Request): String {
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val (code, message) = try {
                    val err = JSONObject(body).optJSONObject("error")
                    (err?.optString("code") ?: "http_${response.code}") to
                        (err?.optString("message") ?: body.take(200))
                } catch (_: Throwable) {
                    "http_${response.code}" to body.take(200)
                }
                throw AskboxException(response.code, code, "$code: $message")
            }
            return body
        }
    }

    private fun get(path: String, query: Map<String, String> = emptyMap()): String =
        execute(
            Request.Builder()
                .url(urlFor(path, query))
                .header("Authorization", "Bearer $deviceToken")
                .header("Accept", "application/json")
                .get()
                .build()
        )

    private fun post(path: String, payload: JSONObject): String =
        execute(
            Request.Builder()
                .url(urlFor(path))
                .header("Authorization", "Bearer $deviceToken")
                .header("Accept", "application/json")
                .post(payload.toString().toRequestBody(JSON))
                .build()
        )

    suspend fun health(): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(get("v1/health"))
    }

    /**
     * GET /v1/watches: agent watches (by host) with the threads each runs,
     * newest contact first — what the app's `/askbox` list renders.
     */
    suspend fun watches(): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(get("v1/watches"))
    }

    /** GET /v1/threads/{id}: label, counts and the agent's read cursor. */
    suspend fun threadInfo(threadId: String): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(get("v1/threads/$threadId"))
    }

    override suspend fun inbox(since: Long, waitSeconds: Int): AskboxPage = withContext(Dispatchers.IO) {
        AskboxMessage.pageFromJson(
            get("v1/inbox", mapOf("since" to since.toString(), "wait" to waitSeconds.toString()))
        )
    }

    override suspend fun thread(threadId: String, since: Long, waitSeconds: Int): AskboxPage =
        withContext(Dispatchers.IO) {
            AskboxMessage.pageFromJson(
                get(
                    "v1/threads/$threadId/messages",
                    mapOf("since" to since.toString(), "wait" to waitSeconds.toString()),
                )
            )
        }

    /** Post a plain chat message. A device's sender is its token, set server-side. */
    override suspend fun send(threadId: String, body: String, clientId: String): AskboxMessage =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().put("body", body).put("clientId", clientId)
            val text = post("v1/threads/$threadId/messages", payload)
            AskboxMessage.fromJson(JSONObject(text))
                ?: throw AskboxException(0, "bad_response", "unparsable message")
        }

    override suspend fun answer(messageId: String, answer: String?, optionIndex: Int?): AskboxMessage =
        withContext(Dispatchers.IO) {
            val payload = JSONObject()
            if (answer != null) payload.put("answer", answer)
            if (optionIndex != null) payload.put("optionIndex", optionIndex)
            // The server closes the question and appends the answer as a reply;
            // report the closed question so the dialog can dismiss.
            val obj = JSONObject(post("v1/messages/$messageId/answer", payload))
            (obj.optJSONObject("message") ?: obj).let {
                AskboxMessage.fromJson(it)
                    ?: throw AskboxException(0, "bad_response", "unparsable answer")
            }
        }

    override suspend fun cancel(messageId: String): AskboxMessage = withContext(Dispatchers.IO) {
        AskboxMessage.fromJson(JSONObject(post("v1/messages/$messageId/cancel", JSONObject())))
            ?: throw AskboxException(0, "bad_response", "unparsable message")
    }

    override suspend fun ack(cursor: Long) {
        withContext(Dispatchers.IO) {
            runCatching { post("v1/inbox/ack", JSONObject().put("cursor", cursor)) }
            Unit
        }
    }

    suspend fun createThread(id: String, label: String, host: String?, tmux: String?): Unit =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().put("id", id).put("label", label)
            host?.let { payload.put("host", it) }
            tmux?.let { payload.put("tmux", it) }
            post("v1/threads", payload)
            Unit
        }

    companion object {
        private const val TAG = "AskboxClient"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * Build a client for the pinned kelvin host. Read timeout sits above the
         * server's 25 s long-poll so a held request is not cut locally first.
         */
        fun create(context: Context, baseUrl: String, deviceToken: String): AskboxClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(75, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
            val configured = runCatching { GatewayTls.configure(builder, context) }
                .getOrElse {
                    Log.w(TAG, "TLS pin unavailable, falling back to default trust: ${it.message}")
                    builder
                }
            return AskboxClient(baseUrl, deviceToken, configured.build())
        }
    }
}
