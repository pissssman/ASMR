package com.github.libretube.asmr

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * ASMR fork: the few YouTube Data API v3 calls needed to sync subscriptions with the
 * signed-in Google account. Quota: listing costs 1 unit per 50 channels, subscribing or
 * unsubscribing costs 50 units each, out of 10,000 per day.
 */
class YouTubeAccountApi(private val accessToken: String) {

    /** A channel the account is subscribed to. [subscriptionId] is needed to unsubscribe. */
    @Serializable
    data class RemoteSubscription(
        val channelId: String,
        val title: String,
        val subscriptionId: String = ""
    )

    class ApiException(val code: Int, message: String) : IOException("HTTP $code: $message")

    fun listSubscriptions(): List<RemoteSubscription> {
        val result = mutableListOf<RemoteSubscription>()
        var pageToken: String? = null
        do {
            val url = buildString {
                append("$BASE_URL/subscriptions?part=snippet&mine=true&maxResults=50")
                pageToken?.let { append("&pageToken=").append(URLEncoder.encode(it, "UTF-8")) }
            }
            val page = json.decodeFromString(SubscriptionListResponse.serializer(), request("GET", url))
            page.items.mapTo(result) {
                RemoteSubscription(
                    channelId = it.snippet.resourceId.channelId,
                    title = it.snippet.title,
                    subscriptionId = it.id
                )
            }
            pageToken = page.nextPageToken
        } while (pageToken != null)
        return result
    }

    fun subscribe(channelId: String) {
        val body = buildJsonObject {
            putJsonObject("snippet") {
                putJsonObject("resourceId") {
                    put("kind", "youtube#channel")
                    put("channelId", channelId)
                }
            }
        }.toString()
        try {
            request("POST", "$BASE_URL/subscriptions?part=snippet", body)
        } catch (e: ApiException) {
            // already subscribed: nothing to do
            if (!(e.code == 400 && e.message.orEmpty().contains("subscriptionDuplicate"))) throw e
        }
    }

    fun unsubscribe(subscriptionId: String) {
        request("DELETE", "$BASE_URL/subscriptions?id=${URLEncoder.encode(subscriptionId, "UTF-8")}")
    }

    private fun request(method: String, url: String, body: String? = null): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = TIMEOUT_MILLIS
            connection.readTimeout = TIMEOUT_MILLIS
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val error = connection.errorStream?.bufferedReader()?.use { it.readText() }
                throw ApiException(code, error.orEmpty())
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    @Serializable
    private data class SubscriptionListResponse(
        val items: List<SubscriptionItem> = emptyList(),
        val nextPageToken: String? = null
    )

    @Serializable
    private data class SubscriptionItem(val id: String, val snippet: Snippet)

    @Serializable
    private data class Snippet(val title: String = "", val resourceId: ResourceId)

    @Serializable
    private data class ResourceId(val channelId: String)

    companion object {
        private const val BASE_URL = "https://www.googleapis.com/youtube/v3"
        private const val TIMEOUT_MILLIS = 20_000
        val json = Json { ignoreUnknownKeys = true }
    }
}
